// HermesSIM host. Copyright (C) 2026 Kerem Gök. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.util.Log
import com.google.protobuf.ByteString
import com.keremgok.hermessim.host.AudioPathCore.Via
import com.keremgok.hermessim.host.wire.AudioKeys
import com.keremgok.hermessim.host.wire.AudioPacket
import com.keremgok.hermessim.host.wire.AudioSeal
import com.keremgok.hermessim.host.wire.X25519
import com.keremgok.hermessim.wire.AudioPath
import com.keremgok.hermessim.wire.Candidate
import com.keremgok.hermessim.wire.CandidateKind
import com.keremgok.hermessim.wire.Code
import com.keremgok.hermessim.wire.OpenAudioPath
import org.json.JSONObject
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The call's internet audio path (protocol/README.md "Call audio"): the host's candidates (its public address from
 * the TURN server's STUN, and a relay of its own when the phone brought none), the path keys, probes to the phone's
 * candidates, and sealed datagrams both ways. The phone may open it while Bluetooth still carries the call; the
 * path then waits ready and [AudioRouter] switches to it when the phone's audio comes this way.
 *
 * One path at a time: setups run on one thread and carry a generation, so a close (or a newer open) during setup wins.
 */
object InternetPath {
    private const val TAG = "HermesSimHost"
    private const val PROBE_MS = 50L
    private const val PROBES = 20
    private const val IDLE_MS = 5_000L
    private const val REFRESH_S = 240L
    private const val STUCK_LOG_MS = 5_000L
    private const val KEY = 32
    private val setup = Bg.single("audio-path")
    private val timers = Executors.newSingleThreadScheduledExecutor()
    private val gen = AtomicInteger()
    private val rng = SecureRandom()

    @Volatile private var path: Path? = null

    /**
     * Keeps the host's Wi-Fi out of power save while a path is open on Wi-Fi (guarded by this). Asleep, it let the
     * phone's audio in about once a second, and a third of the first 40 s played empty (16 Dec 2026).
     */
    private var wifiLock: WifiManager.WifiLock? = null

    private class Path(
        val socket: PathSocket,
        val seal: AudioSeal,
        val phone: List<InetSocketAddress>,
        val phoneRelay: InetSocketAddress?,
        val phoneLan: Set<InetSocketAddress>,
        val audioId: ByteArray,
        /** The phone follows the audio to a standby (its Hello has FEATURE_AUDIO_STANDBY). */
        val follows: Boolean,
    ) {
        @Volatile var turn: Turn? = null

        /** The TURN server and credentials of the path's internet candidates; null on a local network only path. */
        @Volatile var login: PathStandby.TurnLogin? = null

        @Volatile var standby: PathStandby? = null

        /** Why the audio moved to the standby; empty while it has not. */
        @Volatile var moved = ""
        val failover = FailOver()
        val asks = StandbyCore.Asks()
        val openedAt = System.currentTimeMillis()

        @Volatile var stuckLogAt = 0L

        /** The way the phone's latest audio came, and the best way a probe came (direct over relayed). */
        @Volatile var audioRoute: PathSocket.Route? = null

        @Volatile var probeRoute: PathSocket.Route? = null

        @Volatile var lastSent = 0L

        @Volatile var rx = 0

        @Volatile var tx = 0

        @Volatile var bad = 0
        val tasks = ArrayList<ScheduledFuture<*>>()
        val binding = AtomicBoolean()

        fun relayed(r: PathSocket.Route) = r.viaOurRelay || r.to == phoneRelay

        fun rank(r: PathSocket.Route) = AudioPathCore.rank(r.to in phoneLan, relayed(r))

        fun close() {
            synchronized(tasks) { tasks.forEach { it.cancel(false) } }
            standby?.close()
            val t = turn
            Thread {
                runCatching { t?.release() }
                socket.close()
            }.start()
        }
    }

    private var creds: JSONObject? = null
    private var credsUntil = 0L

    @Volatile private var app: Context? = null

    /** TURN REST credentials, reused until an hour before they expire (saves an HTTPS round trip per call). */
    private fun credentials(ctx: Context): JSONObject {
        creds?.let { if (System.currentTimeMillis() < credsUntil) return it }
        val body = JSONObject().put("install_id", Api.installId(ctx))
        RemoteLink.crypto?.let { body.put("room_token", RemoteCrypto.hex(it.roomToken)) }
        val c = Api.postJson("/turn", body) ?: error("no TURN credentials")
        creds = c
        credsUntil = System.currentTimeMillis() + (c.optLong("ttl", 3600) - 3600).coerceAtLeast(60) * 1000
        return c
    }

    /**
     * The phone's OpenAudioPath (already checked by [AudioPathCore.refusal]): set up the host's side and answer with
     * its key and candidates ([opened], off main), or with why not. [closed] (off main) runs when the path later ends
     * by itself (its allocation was lost). [standby]: the phone follows the audio to a standby on mobile data.
     */
    fun open(
        ctx: Context,
        o: OpenAudioPath,
        standby: Boolean,
        opened: (Code, AudioPath?) -> Unit,
        closed: () -> Unit,
    ) {
        close("a new path")
        app = ctx.applicationContext
        val my = gen.incrementAndGet()
        setup.execute {
            val holder = arrayOfNulls<Path>(1)
            try {
                val t0 = System.currentTimeMillis()
                val secret = ByteArray(KEY).also { rng.nextBytes(it) }
                val keys = AudioKeys.derive(o.audioId.toByteArray(), X25519.shared(secret, o.key.toByteArray()))
                val phone = o.candidatesList.map(::address)
                val phoneRelay = o.candidatesList.firstOrNull { it.kind == CandidateKind.CANDIDATE_KIND_RELAY }?.let(::address)
                val socket = PathSocket { b, off, len, route -> holder[0]?.let { received(it, b, off, len, route) } }
                val phoneLan =
                    o.candidatesList
                        .filter { it.kind == CandidateKind.CANDIDATE_KIND_LAN }
                        .map(::address)
                        .toSet()
                val p = Path(socket, AudioSeal(keys.h2p, keys.p2h), phone, phoneRelay, phoneLan, o.audioId.toByteArray(), standby)
                holder[0] = p
                val ours = candidates(ctx, p, o.candidatesList)
                synchronized(this) {
                    check(gen.get() == my) { "superseded during setup" }
                    path = p
                    if (onWifi(ctx)) holdWifi(ctx)
                }
                startTimers(p, closed)
                AudioRouter.attach(Via.INTERNET) { b, n -> send(p, b, n) }
                Log.i(TAG, "audio path ready in ${System.currentTimeMillis() - t0} ms: ${ours.size} candidates, phone ${phone.size}")
                opened(
                    Code.CODE_OK,
                    AudioPath
                        .newBuilder()
                        .setKey(ByteString.copyFrom(X25519.publicKey(secret)))
                        .addAllCandidates(ours)
                        .build(),
                )
            } catch (e: Exception) {
                Log.e(TAG, "audio path failed: ${e.message ?: e}")
                holder[0]?.close()
                opened(Code.CODE_FAILED, null) // every request is answered, a superseded one too
            }
        }
    }

    /**
     * The host's candidates: its local network addresses first, then (unless the phone brought only local network
     * ones, as with internet mode off) its public addresses and its relay when the phone brought none.
     */
    private fun candidates(
        ctx: Context,
        p: Path,
        phone: List<Candidate>,
    ): List<Candidate> {
        val lan = if (phone.any { it.kind == CandidateKind.CANDIDATE_KIND_LAN }) lanCandidates(p) else emptyList()
        if (AudioPathCore.lanOnly(phone)) {
            check(lan.isNotEmpty()) { "no candidate: the host has no local network address" }
            return AudioPathCore.answer(phone, lan, emptyList())
        }
        // Without the TURN server the local network still carries the call; with neither the path fails.
        val net =
            runCatching { internetCandidates(ctx, p, phone) }.getOrElse { e ->
                if (lan.isEmpty()) throw e
                Log.w(TAG, "audio path: local network only: ${e.message}")
                emptyList()
            }
        return AudioPathCore.answer(phone, lan, net)
    }

    /** The host's private IPv4 addresses on its up interfaces (Wi-Fi and its own hotspot), on the path's port. */
    private fun lanCandidates(p: Path): List<Candidate> {
        val all =
            runCatching {
                java.net.NetworkInterface
                    .getNetworkInterfaces()
                    .toList()
                    .filter { it.isUp && !it.isLoopback }
                    .flatMap { it.inetAddresses.toList() }
                    .map { it.address }
            }.getOrDefault(emptyList())
        return AudioPathCore.lanAddresses(all).map { AudioPathCore.candidate(CandidateKind.CANDIDATE_KIND_LAN, it, p.socket.port) }
    }

    private fun internetCandidates(
        ctx: Context,
        p: Path,
        phone: List<Candidate>,
    ): List<Candidate> {
        val c = credentials(ctx)
        val server = turnServer(c)
        p.login = PathStandby.TurnLogin(server.hostString, server.port, c.getString("username"), c.getString("credential"))
        val addresses = InetAddress.getAllByName(server.hostString)
        val ours = ArrayList<Candidate>()
        listOfNotNull(addresses.firstOrNull { it is Inet4Address }, addresses.firstOrNull { it is Inet6Address }).forEach { a ->
            p.socket.reflexive(InetSocketAddress(a, server.port))?.let { ours += candidate(CandidateKind.CANDIDATE_KIND_DIRECT, it) }
        }
        if (AudioPathCore.hostRelays(phone)) {
            val ipv6 = AudioPathCore.wantsIpv6(phone)
            val to = addresses.firstOrNull { it is Inet4Address } ?: addresses.first()
            val turn = Turn(InetSocketAddress(to, server.port), c.getString("username"), c.getString("credential"), p.socket)
            p.socket.turn = turn
            turn.allocate(ipv6)?.let { relay ->
                p.turn = turn
                turn.permit(
                    p.phone
                        .map { it.address }
                        .filter { (it is Inet6Address) == ipv6 }
                        .distinct(),
                )
                ours += candidate(CandidateKind.CANDIDATE_KIND_RELAY, relay)
            }
        }
        check(ours.isNotEmpty()) { "no candidate: the TURN server did not answer" }
        return ours
    }

    /** The first `turn:` URL over UDP of the server's list, as host and port. */
    private fun turnServer(c: JSONObject): InetSocketAddress {
        val urls = c.getJSONArray("urls").let { a -> List(a.length(), a::getString) }
        val url = urls.first { it.startsWith("turn:") && (!it.contains("transport=") || it.contains("transport=udp")) }
        val uri = URI(url.substringBefore('?').replaceFirst("turn:", "turn://"))
        return InetSocketAddress.createUnresolved(uri.host, if (uri.port > 0) uri.port else 3478)
    }

    private fun startTimers(
        p: Path,
        closed: () -> Unit,
    ) {
        val sent = AtomicInteger()
        val probes =
            timers.scheduleWithFixedDelay({
                if (sent.incrementAndGet() <= PROBES) p.phone.forEach { probe(p, PathSocket.Route(it, false)) }
            }, 0, PROBE_MS, TimeUnit.MILLISECONDS)
        // An unused path keeps its NAT bindings and permissions alive with a probe every 5 s.
        val idle =
            timers.scheduleWithFixedDelay({
                if (System.currentTimeMillis() - p.lastSent < IDLE_MS) return@scheduleWithFixedDelay
                val r = p.audioRoute ?: p.probeRoute
                if (r != null) probe(p, r) else p.phone.forEach { probe(p, PathSocket.Route(it, false)) }
            }, IDLE_MS, IDLE_MS, TimeUnit.MILLISECONDS)
        val refresh =
            timers.scheduleWithFixedDelay({
                val turn = p.turn ?: return@scheduleWithFixedDelay
                if (path === p && !turn.refresh()) {
                    close("its allocation was lost")
                    closed()
                }
            }, REFRESH_S, REFRESH_S, TimeUnit.SECONDS)
        synchronized(p.tasks) { p.tasks += listOf(probes, idle, refresh) }
    }

    private fun probe(
        p: Path,
        route: PathSocket.Route,
    ) {
        val d = p.seal.seal(AudioPacket.PROBE, AudioPacket.probe(AudioPacket.PROBE_ASK, rng.nextInt())) ?: return
        transmit(p, d, route)
    }

    /** One caller packet of the daemon's to the phone, on the way its latest audio came (or the best probe's). */
    private fun send(
        p: Path,
        b: ByteArray,
        n: Int,
    ) {
        val route = p.audioRoute ?: p.probeRoute ?: return
        val d = p.seal.seal(AudioPacket.AUDIO, b, n) ?: return
        if (transmit(p, d, route)) p.tx++ else AudioRouter.sendErrors.incrementAndGet()
    }

    private fun transmit(
        p: Path,
        d: ByteArray,
        route: PathSocket.Route,
    ): Boolean {
        p.lastSent = System.currentTimeMillis()
        val standby = p.standby
        if (p.moved.isNotEmpty() && standby != null) return standby.send(d)
        val turn = p.turn
        return if (route.viaOurRelay && turn != null) turn.send(route.to, d, d.size) else p.socket.send(d, d.size, route.to)
    }

    /** A datagram from the phone, directly or through the host's relay. Reader thread. */
    private fun received(
        p: Path,
        b: ByteArray,
        off: Int,
        len: Int,
        route: PathSocket.Route,
    ) {
        val o =
            p.seal.open(b, off, len) ?: run {
                p.bad++
                return
            }
        if (route.viaOurRelay) bindLater(p, route)
        if (o.type == AudioPacket.AUDIO) {
            p.rx++
            p.audioRoute = route
            AudioRouter.fromPhone(Via.INTERNET, o.plain, 0, o.plain.size)
            if (p.rx == 1) startStandby(p)
            return
        }
        probe(p, o.plain, route)
    }

    /** A probe: the local network wins over another direct way, which wins over a relay; an ask is answered on the way it came. */
    private fun probe(
        p: Path,
        plain: ByteArray,
        route: PathSocket.Route,
    ) {
        val best = p.probeRoute
        if (best == null || p.rank(route) < p.rank(best)) p.probeRoute = route
        probeKind(plain, AudioPacket.PROBE_ANSWER)?.let(p.asks::answer)
        answer(p, plain)?.let { transmit(p, it, route) }
    }

    /** The id of a probe of [kind], or null for anything else. */
    private fun probeKind(
        plain: ByteArray,
        kind: Int,
    ): Int? {
        if (plain.size != AudioPacket.PROBE_SIZE || plain[0].toInt() != kind) return null
        return java.nio.ByteBuffer
            .wrap(plain, 1, 4)
            .int
    }

    /** The sealed answer to a probe ask, or null when [plain] is not one. */
    private fun answer(
        p: Path,
        plain: ByteArray,
    ): ByteArray? {
        probeKind(plain, AudioPacket.PROBE_ASK) ?: return null
        return p.seal.seal(AudioPacket.PROBE, plain.copyOf().also { it[0] = AudioPacket.PROBE_ANSWER.toByte() })
    }

    // ------------------------------------------------------------------ the standby on mobile data

    /** The phone's first audio came over the path: a standby on mobile data when the rule wants one. */
    private fun startStandby(p: Path) {
        val ctx = app ?: return
        val login = p.login
        if (login == null || !StandbyCore.wanted(p.follows, lanOnly = false, onWifi = onWifi(ctx))) return
        val relay = p.turn != null
        val s = PathStandby(ctx, login, relay, p.phone.map { it.address }) { b, off, len, r -> standbyReceived(p, b, off, len, r) }
        p.standby = s
        if (path !== p) return s.close()
        s.start { found -> announced(p, found) }
    }

    /** The standby is ready: the phone hears of it, and the route in use is watched from now on. */
    private fun announced(
        p: Path,
        found: List<Candidate>,
    ) {
        if (path !== p) return
        Relay.audioPathStandby(p.audioId, found)
        val watch =
            timers.scheduleWithFixedDelay({
                runCatching { watch(p) }.onFailure { Log.w(TAG, "audio standby: watch failed: $it") }
            }, StandbyCore.WATCH_MS, StandbyCore.WATCH_MS, TimeUnit.MILLISECONDS)
        val refresh =
            timers.scheduleWithFixedDelay({
                if (p.standby?.refresh() == false) Log.w(TAG, "audio standby: its relay was lost")
            }, REFRESH_S, REFRESH_S, TimeUnit.SECONDS)
        synchronized(p.tasks) { p.tasks += listOf(watch, refresh) }
    }

    /** Twice a second until the audio moved: a probe ask on the route in use, and the move when the route is dead. */
    private fun watch(p: Path) {
        val s = p.standby ?: return
        val route = p.audioRoute ?: p.probeRoute ?: return
        if (p.moved.isNotEmpty()) return
        val id = rng.nextInt()
        val before = p.asks.ask(id)
        p.seal.seal(AudioPacket.PROBE, AudioPacket.probe(AudioPacket.PROBE_ASK, id))?.let { transmit(p, it, route) }
        val lost = before?.let(p.failover::answered)
        val wifiGone = !onWifi(app)
        val why = StandbyCore.move(lost, wifiGone, s.heardAt, System.currentTimeMillis())
        if (why != null) return moveTo(p, why)
        if (lost != null || wifiGone) stuck(p, lost ?: StandbyCore.WIFI_GONE)
    }

    /** The route in use is dead and the standby has not been heard from lately: said every 5 s at most. */
    private fun stuck(
        p: Path,
        why: String,
    ) {
        val now = System.currentTimeMillis()
        if (now - p.stuckLogAt < STUCK_LOG_MS) return
        p.stuckLogAt = now
        Log.w(TAG, "audio standby: $why, but the phone has not been heard on mobile data lately")
    }

    /** A datagram of the phone's on the standby: probes are answered there; its audio there moves ours too. */
    private fun standbyReceived(
        p: Path,
        b: ByteArray,
        off: Int,
        len: Int,
        route: PathSocket.Route,
    ) {
        val s = p.standby ?: return
        val o =
            p.seal.open(b, off, len) ?: run {
                p.bad++
                return
            }
        s.heard(route)
        if (o.type != AudioPacket.AUDIO) {
            answer(p, o.plain)?.let(s::send)
            return
        }
        p.rx++
        AudioRouter.fromPhone(Via.INTERNET, o.plain, 0, o.plain.size)
        moveTo(p, StandbyCore.PHONE_MOVED)
    }

    /** From now on every datagram of the path goes on the standby; once, and never back. */
    private fun moveTo(
        p: Path,
        why: String,
    ) {
        synchronized(p) {
            if (p.moved.isNotEmpty()) return
            p.moved = why
        }
        val secs = (System.currentTimeMillis() - p.openedAt) / 1000
        Log.w(TAG, "call audio moved to mobile data after $secs s ($why): sent=${p.tx} recv=${p.rx}")
        Diag.event(
            "audio_moved",
            JSONObject()
                .put("what", "to mobile data")
                .put("why", why)
                .put("after_s", secs)
                .put("sent", p.tx)
                .put("recv", p.rx),
            withLog = false,
        )
    }

    /** The host's default network is its Wi-Fi. */
    private fun onWifi(ctx: Context?): Boolean {
        val cm = ctx?.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = cm.activeNetwork?.let(cm::getNetworkCapabilities) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    /** The peer's real address is known: bind it to a channel (off the reader thread, one bind at a time). */
    private fun bindLater(
        p: Path,
        route: PathSocket.Route,
    ) {
        val turn = p.turn ?: return
        if (turn.boundTo(route.to) || !p.binding.compareAndSet(false, true)) return
        timers.execute {
            try {
                turn.bind(route.to)
            } finally {
                p.binding.set(false)
            }
        }
    }

    private fun address(c: Candidate) = InetSocketAddress(InetAddress.getByAddress(c.address.toByteArray()), c.port)

    private fun candidate(
        kind: CandidateKind,
        a: InetSocketAddress,
    ) = AudioPathCore.candidate(kind, a.address.address, a.port)

    /** Wi-Fi power save off for the open path (under this; the lock is not counted, so one release ends it). */
    @Suppress("DEPRECATION") // HIGH_PERF works with the screen off up to Android 13; later ones map it to LOW_LATENCY
    private fun holdWifi(ctx: Context) {
        val lock =
            wifiLock ?: ctx
                .getSystemService(WifiManager::class.java)
                ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "hermessim:call-audio")
                ?.apply { setReferenceCounted(false) }
                .also { wifiLock = it } ?: return
        lock.acquire()
        Log.i(TAG, "audio path: Wi-Fi power save off while the path is open")
    }

    /** Ends the path, and any setup still running. */
    fun close(why: String) {
        gen.incrementAndGet()
        val p =
            synchronized(this) {
                wifiLock?.takeIf { it.isHeld }?.release()
                path.also { path = null }
            } ?: return
        AudioRouter.detach(Via.INTERNET)
        p.close()
        val standby =
            when {
                p.moved.isNotEmpty() -> ", on mobile data since: ${p.moved}"
                p.standby != null -> ", standby unused"
                else -> ""
            }
        Log.i(TAG, "audio path closed ($why): sent=${p.tx} recv=${p.rx} bad=${p.bad}$standby")
    }
}
