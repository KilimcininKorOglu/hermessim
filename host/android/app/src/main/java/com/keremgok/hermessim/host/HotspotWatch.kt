// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructTimeval
import android.telephony.AccessNetworkConstants
import android.telephony.NetworkRegistrationInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Log
import java.io.IOException
import java.net.Inet4Address
import com.keremgok.hermessim.wire.HotspotWatch as HotspotWatchMsg

/** The hotspot check's settings (Hotspot.watch), kept as the message itself. Pure. */
object WatchSettings {
    val DEFAULT: HotspotWatchMsg =
        HotspotWatchMsg
            .newBuilder()
            .setOn(true)
            .setEveryS(300)
            .setAddress("1.1.1.1")
            .setMisses(3)
            .build()
    private val NAME = Regex("^[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?(\\.[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*$")

    /** True when every value of [m] is in its range (protocol/v2/SPEC.md "The hotspot check"). */
    fun valid(m: HotspotWatchMsg): Boolean =
        m.everyS in 60..3600 && m.misses in 1..10 && m.address.length in 1..253 && NAME.matches(m.address)
}

/**
 * The hotspot check's steps, free of Android (HotspotWatchCoreTest). Each check is the host's own ping over mobile data
 * plus whether the SIM carrying mobile data is registered for data ("in service").
 *
 * - Out of service, no step helps: nothing runs until the SIM is back ([Step.NO_SERVICE] once, for the log). The
 *   16 and 17 Dec 2026 outages were all of this kind, and the hotspot restarts and data toggles then did nothing.
 * - In service, after `misses` failed pings in a row mobile data goes off and on.
 * - A device's report makes the host ping at once: when the host reaches the internet the hotspot itself is stuck and
 *   restarts; when it does not, mobile data goes off and on.
 * - A step within [QUIET_MS] of the last is dropped (two devices on one stuck hotspot step once), and so is a ping
 *   that started before the last step. During a call the step waits ([Step.WAIT]); after it a fresh ping decides
 *   again ([afterCall]).
 * - After a failed ping the next check comes within [RETRY_MS] ([nextCheckMs]).
 */
class HotspotWatchCore(
    private val now: () -> Long,
) {
    enum class Step { NONE, RESTART_HOTSPOT, TOGGLE_DATA, WAIT, NO_SERVICE }

    var misses = 0
        private set
    private var lastFailed = false
    private var waiting: Step? = null
    private var lastStepAt: Long? = null
    private var noService = false

    /** One check of the host's own, its ping started at [startedAt]. */
    fun checked(
        ok: Boolean,
        inService: Boolean,
        limit: Int,
        inCall: Boolean,
        startedAt: Long,
    ): Step {
        if (stale(startedAt)) return Step.NONE
        lastFailed = !ok
        if (ok) return answered()
        if (!inService) return outOfService()
        noService = false
        misses++
        return if (misses >= limit) step(Step.TOGGLE_DATA, inCall) else Step.NONE
    }

    /** A device on the hotspot failed its own checks; the host's own ping for it started at [startedAt]. */
    fun reported(
        hostOk: Boolean,
        inService: Boolean,
        inCall: Boolean,
        startedAt: Long,
    ): Step {
        if (stale(startedAt)) return Step.NONE
        lastFailed = !hostOk
        if (hostOk) return step(Step.RESTART_HOTSPOT, inCall)
        if (!inService) return outOfService()
        return step(Step.TOGGLE_DATA, inCall)
    }

    /** The calls are over: a fresh ping started at [startedAt] decides the step that waited for them, if any. */
    fun afterCall(
        ok: Boolean,
        inService: Boolean,
        startedAt: Long,
    ): Step {
        val wanted = waiting ?: return Step.NONE
        if (stale(startedAt)) return Step.NONE
        lastFailed = !ok
        return when {
            ok -> if (wanted == Step.RESTART_HOTSPOT) step(wanted, inCall = false) else answered()
            !inService -> outOfService()
            else -> step(Step.TOGGLE_DATA, inCall = false)
        }
    }

    /** Milliseconds to the next check, with the setting's [everyS] between answered ones. */
    fun nextCheckMs(everyS: Int): Long = if (lastFailed) minOf(RETRY_MS, everyS * 1000L) else everyS * 1000L

    private fun stale(startedAt: Long): Boolean = lastStepAt?.let { startedAt < it } == true

    private fun answered(): Step {
        misses = 0
        waiting = null
        noService = false
        return Step.NONE
    }

    private fun outOfService(): Step {
        misses = 0
        waiting = null
        if (noService) return Step.NONE
        noService = true
        return Step.NO_SERVICE
    }

    private fun step(
        kind: Step,
        inCall: Boolean,
    ): Step {
        if (inCall) {
            waiting = kind
            return Step.WAIT
        }
        val last = lastStepAt
        if (last != null && now() - last < QUIET_MS) return Step.NONE
        waiting = null
        misses = 0
        lastStepAt = now()
        return kind
    }

    companion object {
        const val QUIET_MS = 120_000L
        const val RETRY_MS = 60_000L
    }
}

/**
 * The hotspot check (Hotspot.watch): while the hotspot is on and a device uses it, the host pings the set address over
 * its mobile data every few minutes (every minute after a failure), and the devices on the hotspot report their own
 * failed pings (HostAction HOST_VERB_HOTSPOT_NO_INTERNET, from the phone). [HotspotWatchCore] picks the step: none while
 * the data SIM has no service, mobile data off and on while it has service but no internet, a hotspot restart when
 * the host reaches the internet but a device does not. Never in a call: a Wi-Fi change mid-call can cut the call's
 * Bluetooth audio (Hotspot.decideUnused). Main thread, except the ping.
 */
object HotspotWatch {
    private const val TAG = "HermesSimHost"
    private const val CHECK_ALARM = "hotspot-watch"
    private const val CALL_ALARM = "hotspot-watch-call"
    private const val DATA_ALARM = "hotspot-watch-data"
    private const val CALL_RECHECK_MS = 20_000L
    private const val DATA_OFF_MS = 3_000L
    private lateinit var app: Context
    private val exec = Bg.single("hotspot-watch")
    private val core = HotspotWatchCore(SystemClock::elapsedRealtime)
    private var changed: () -> Unit = {}

    private val prefs get() = app.getSharedPreferences("hotspot_watch", Context.MODE_PRIVATE)

    /** Any thread. */
    @Volatile var setting: HotspotWatchMsg = WatchSettings.DEFAULT
        private set

    fun init(
        ctx: Context,
        changed: () -> Unit,
    ) {
        app = ctx.applicationContext
        this.changed = changed
        prefs.getString("setting", null)?.let { saved ->
            setting = HotspotWatchMsg.parseFrom(android.util.Base64.decode(saved, android.util.Base64.NO_WRAP))
        }
        hotspotChanged(Hotspot.isOn(app))
    }

    /** A setting WatchSettings.valid took. */
    fun setSetting(s: HotspotWatchMsg) {
        setting = s
        prefs.edit().putString("setting", android.util.Base64.encodeToString(s.toByteArray(), android.util.Base64.NO_WRAP)).apply()
        Log.i(TAG, "hotspot check ${if (s.on) "on: ${s.address} every ${s.everyS} s, ${s.misses} misses" else "off"}")
        changed()
        hotspotChanged(Hotspot.isOn(app))
    }

    /** The hotspot went on or off (Relay): the checks run while it is on. */
    fun hotspotChanged(on: Boolean) {
        if (!::app.isInitialized) return
        if (on && setting.on) {
            WakeAlarm.set(app, CHECK_ALARM, core.nextCheckMs(setting.everyS), ::check)
        } else {
            WakeAlarm.cancel(app, CHECK_ALARM)
        }
    }

    /** A device on the hotspot failed its checks ([from] names it for the log); the host pings at once. Any thread. */
    fun reported(from: String) =
        Bg.onMain {
            if (!::app.isInitialized || !setting.on) return@onMain
            Log.i(TAG, "hotspot check: $from reaches no internet through the hotspot, the host checks its own")
            probe { ok, inService, startedAt ->
                val why = "$from reported no internet, the host's own check ${if (ok) "passed" else "failed"}"
                run(core.reported(ok, inService, CallRegistry.anyCall(), startedAt), why)
            }
        }

    private fun check() {
        if (!setting.on || !Hotspot.isOn(app)) return
        if (HotspotPause.paused) return hotspotChanged(true)
        Hotspot.freshClientCount { devices ->
            if (devices == null || devices == 0) return@freshClientCount hotspotChanged(true)
            probe { ok, inService, startedAt ->
                if (!ok && inService) Log.w(TAG, "hotspot check: ${setting.address} did not answer over mobile data (miss ${core.misses + 1})")
                run(core.checked(ok, inService, setting.misses, CallRegistry.anyCall(), startedAt), "${setting.address} did not answer")
                hotspotChanged(Hotspot.isOn(app))
            }
        }
    }

    /**
     * The host's own ping over mobile data and whether the data SIM can carry data; [done] runs on main. Mobile data the
     * user switched off (a LAN-only hotspot) counts as no service: a data toggle would switch it back on.
     */
    private fun probe(done: (ok: Boolean, inService: Boolean, startedAt: Long) -> Unit) {
        val startedAt = SystemClock.elapsedRealtime()
        val address = setting.address
        exec.execute {
            val failure = Ping.failure(cellular(), address)
            val ok = failure == null
            val inService = ok || (MobileData.isOn(app) && dataInService())
            // Out of service the ping cannot work: why it failed is no warning then
            if (!failure.isNullOrEmpty()) Log.println(if (inService) Log.WARN else Log.INFO, TAG, "hotspot check: $failure")
            Bg.onMain { done(ok, inService, startedAt) }
        }
    }

    /**
     * Whether the default data SIM is registered for packet data. Voice and data registration differ (a SIM in service
     * for calls was out of service for data on the host, 19 Dec 2026), and only data matters to the hotspot. A state
     * that cannot be read counts as in service, so the check keeps its steps.
     */
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION") // isRegistered: its replacement isNetworkRegistered is API 34
    private fun dataInService(): Boolean {
        val tm = app.getSystemService(TelephonyManager::class.java)
        val sub = SubscriptionManager.getDefaultDataSubscriptionId()
        val state =
            runCatching { (if (sub != SubscriptionManager.INVALID_SUBSCRIPTION_ID) tm.createForSubscriptionId(sub) else tm).serviceState }
                .onFailure { Log.w(TAG, "hotspot check: data registration unreadable: $it") }
                .getOrNull()
        val data =
            state?.networkRegistrationInfoList.orEmpty().filter {
                it.transportType == AccessNetworkConstants.TRANSPORT_TYPE_WWAN && it.domain and NetworkRegistrationInfo.DOMAIN_PS != 0
            }
        if (data.isEmpty()) {
            Log.w(TAG, "hotspot check: no data registration known (sub $sub), counted as in service")
            return true
        }
        return data.any { it.isRegistered }
    }

    private fun run(
        step: HotspotWatchCore.Step,
        why: String,
    ) {
        when (step) {
            HotspotWatchCore.Step.RESTART_HOTSPOT -> {
                restartHotspot(why)
            }

            HotspotWatchCore.Step.TOGGLE_DATA -> {
                toggleData(why)
            }

            HotspotWatchCore.Step.WAIT -> {
                waitForCall()
            }

            HotspotWatchCore.Step.NO_SERVICE -> {
                Log.i(TAG, "hotspot check: mobile data is off or its SIM has no data service, no step until it is back ($why)")
            }

            HotspotWatchCore.Step.NONE -> {}
        }
    }

    private fun restartHotspot(why: String) {
        if (!Hotspot.isOn(app)) return
        Log.i(TAG, "hotspot check: restarting the hotspot ($why)")
        Diag.event("hotspot_watch", org.json.JSONObject().put("step", "restart"), withLog = false)
        Hotspot.restart(app) { ok, detail -> Log.i(TAG, "hotspot check: hotspot back ${if (ok) "on" else "failed: $detail"}") }
    }

    private fun toggleData(why: String) {
        Log.i(TAG, "hotspot check: mobile data off and on ($why)")
        Diag.event("hotspot_watch", org.json.JSONObject().put("step", "mobile_data"), withLog = false)
        if (!MobileData.set(app, false)) return
        WakeAlarm.set(app, DATA_ALARM, DATA_OFF_MS) { MobileData.set(app, true) }
    }

    /** A call is up: look again every 20 s; once no call is left, a fresh check decides the step. */
    private fun waitForCall() {
        if (!WakeAlarm.pending(CALL_ALARM)) Log.i(TAG, "hotspot check: the step waits for the end of the call")
        WakeAlarm.set(app, CALL_ALARM, CALL_RECHECK_MS) {
            if (CallRegistry.anyCall()) {
                waitForCall()
            } else {
                probe { ok, inService, startedAt -> run(core.afterCall(ok, inService, startedAt), "after the call") }
            }
        }
    }

    @Suppress("DEPRECATION") // allNetworks: the one way to list networks that are not the default
    private fun cellular(): Network? {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        return cm.allNetworks.firstOrNull { n ->
            cm.getNetworkCapabilities(n)?.let {
                it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) && it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            } == true
        }
    }
}

/** ICMP echo over one network (an unprivileged ping socket, as the system ping uses). */
private object Ping {
    private const val TRIES = 3
    private const val WAIT_MS = 3_000L
    private const val ECHO_REPLY = 0

    /** [failure] for an address that was asked and did not answer: the caller counts and logs that itself. */
    private const val NO_ANSWER = ""

    /**
     * Null when [address] answered one of three echoes sent over [net]; else why not, for the log ([NO_ANSWER] when it
     * only did not answer).
     */
    fun failure(
        net: Network?,
        address: String,
    ): String? {
        if (net == null) return "no mobile data network"
        return try {
            val target =
                net.getAllByName(address).firstOrNull { it is Inet4Address }
                    ?: throw IOException("$address has no IPv4 address")
            val fd = Os.socket(OsConstants.AF_INET, OsConstants.SOCK_DGRAM, OsConstants.IPPROTO_ICMP)
            try {
                net.bindSocket(fd)
                Os.setsockoptTimeval(fd, OsConstants.SOL_SOCKET, OsConstants.SO_RCVTIMEO, StructTimeval.fromMillis(WAIT_MS))
                if ((1..TRIES).any { seq -> echo(fd, target, seq) }) null else NO_ANSWER
            } finally {
                Os.close(fd)
            }
        } catch (e: IOException) {
            "ping $address: $e"
        } catch (e: ErrnoException) {
            "ping $address: $e"
        }
    }

    /** One echo request; the kernel fills the identifier and the checksum. */
    private fun echo(
        fd: java.io.FileDescriptor,
        target: java.net.InetAddress,
        seq: Int,
    ): Boolean {
        val request = byteArrayOf(8, 0, 0, 0, 0, 0, (seq shr 8).toByte(), seq.toByte(), 'h'.code.toByte(), 's'.code.toByte())
        Os.sendto(fd, request, 0, request.size, 0, target, 0)
        val reply = ByteArray(64)
        val n =
            try {
                Os.recvfrom(fd, reply, 0, reply.size, 0, null)
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.EAGAIN) return false // no answer within WAIT_MS
                throw e
            }
        return n >= 8 && reply[0].toInt() == ECHO_REPLY
    }
}
