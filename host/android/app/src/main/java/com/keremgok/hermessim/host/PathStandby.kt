// HermesSIM host. Copyright (C) 2026 Kerem Gök. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import com.keremgok.hermessim.wire.Candidate
import com.keremgok.hermessim.wire.CandidateKind
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The standby of one internet audio path on the host's mobile data (protocol/README.md "Standby", [StandbyCore]).
 * It asks Android for the mobile network beside the Wi-Fi (the phone's default network and its Wi-Fi are left as they
 * are), opens a socket bound to it, learns its public addresses, takes a relay over it when [relay], and hands the
 * candidates to [announce]. Datagrams that come on it go to [onDatagram]; [heard] notes the phone's route on it.
 * With mobile data off no network comes and nothing happens. [close] gives everything back, at any step.
 */
class PathStandby(
    private val ctx: Context,
    private val login: TurnLogin,
    private val relay: Boolean,
    private val phone: List<InetAddress>,
    private val onDatagram: (ByteArray, Int, Int, PathSocket.Route) -> Unit,
) {
    /** The TURN server and this path's REST credentials. */
    class TurnLogin(
        val host: String,
        val port: Int,
        val user: String,
        val pass: String,
    )

    private val closed = AtomicBoolean()
    private val claimed = AtomicBoolean()
    private val binding = AtomicBoolean()
    private val cm = ctx.getSystemService(ConnectivityManager::class.java)
    private var callback: ConnectivityManager.NetworkCallback? = null

    @Volatile private var socket: PathSocket? = null

    @Volatile private var turn: Turn? = null

    /** The route the phone's latest datagram came on over the standby, and when (epoch ms; 0: never). */
    @Volatile var route: PathSocket.Route? = null
        private set

    @Volatile var heardAt = 0L
        private set

    /** Asks for the mobile network; [announce] gets the standby's candidates off the main thread once it is there. */
    fun start(announce: (List<Candidate>) -> Unit) {
        val cb =
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(n: Network) {
                    if (closed.get() || !claimed.compareAndSet(false, true)) return
                    Thread({ build(n, announce) }, "audio-standby").start()
                }
            }
        callback = cb
        cm.requestNetwork(
            NetworkRequest
                .Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build(),
            cb,
        )
        Log.i(TAG, "audio standby: the call is on Wi-Fi, asking for mobile data beside it")
    }

    private fun build(
        n: Network,
        announce: (List<Candidate>) -> Unit,
    ) {
        try {
            val t0 = System.currentTimeMillis()
            val s = PathSocket(n) { b, off, len, r -> received(b, off, len, r) }
            socket = s
            val servers = n.getAllByName(login.host).map { InetSocketAddress(it, login.port) }
            val v4 = servers.firstOrNull { it.address is Inet4Address }
            val v6 = servers.firstOrNull { it.address is Inet6Address }
            val found =
                StandbyCore.candidates(
                    v4?.let(s::reflexive)?.let { candidate(CandidateKind.CANDIDATE_KIND_DIRECT, it) },
                    (v4 ?: v6)?.takeIf { relay }?.let { allocate(s, it) },
                    v6?.let(s::reflexive)?.let { candidate(CandidateKind.CANDIDATE_KIND_DIRECT, it) },
                )
            check(found.isNotEmpty()) { "no address on mobile data" }
            check(!closed.get()) { "the path closed meanwhile" }
            Log.i(TAG, "audio standby: ${found.size} candidates on mobile data in ${System.currentTimeMillis() - t0} ms")
            announce(found)
        } catch (e: Exception) {
            Log.w(TAG, "audio standby: none on mobile data: ${e.message ?: e}")
            close()
        }
    }

    /** A relay over [s] for the phone's addresses; null when the server gave none. */
    private fun allocate(
        s: PathSocket,
        server: InetSocketAddress,
    ): Candidate? {
        val ipv6 = phone.isNotEmpty() && phone.all { it is Inet6Address }
        val t = Turn(server, login.user, login.pass, s)
        s.turn = t
        val relayed = t.allocate(ipv6) ?: return null
        turn = t
        t.permit(phone.filter { (it is Inet6Address) == ipv6 }.distinct())
        return candidate(CandidateKind.CANDIDATE_KIND_RELAY, relayed)
    }

    private fun received(
        b: ByteArray,
        off: Int,
        len: Int,
        r: PathSocket.Route,
    ) {
        if (r.viaOurRelay) bindLater(r)
        onDatagram(b, off, len, r)
    }

    /** A datagram of the phone's opened on the standby: its route is where the standby's datagrams go. */
    fun heard(r: PathSocket.Route) {
        route = r
        heardAt = System.currentTimeMillis()
    }

    /** One datagram to the phone on the standby; false without a route or when the socket refused it. */
    fun send(d: ByteArray): Boolean {
        val r = route ?: return false
        val s = socket ?: return false
        val t = turn
        return if (r.viaOurRelay && t != null) t.send(r.to, d, d.size) else s.send(d, d.size, r.to)
    }

    /** The phone's address came through the standby's relay: bind it to a channel, one bind at a time. */
    private fun bindLater(r: PathSocket.Route) {
        val t = turn ?: return
        if (t.boundTo(r.to) || !binding.compareAndSet(false, true)) return
        Thread({
            try {
                if (!t.bind(r.to)) Log.w(TAG, "audio standby: channel bind failed")
            } finally {
                binding.set(false)
            }
        }, "audio-standby-bind").start()
    }

    /** Renews the standby's relay; false when it is gone. */
    fun refresh(): Boolean = turn?.refresh() ?: true

    /** Gives the mobile network, the relay and the socket back; again after a step that was still running. */
    fun close() {
        if (closed.compareAndSet(false, true)) {
            callback?.let { cb ->
                runCatching { cm.unregisterNetworkCallback(cb) }.onFailure { Log.w(TAG, "audio standby: release: $it") }
            }
        }
        val t = turn.also { turn = null }
        val s = socket.also { socket = null }
        if (t == null && s == null) return
        Thread {
            t?.release()
            s?.close()
        }.start()
    }

    private fun candidate(
        kind: CandidateKind,
        a: InetSocketAddress,
    ) = AudioPathCore.candidate(kind, a.address.address, a.port)

    private companion object {
        const val TAG = "HermesSimHost"
    }
}
