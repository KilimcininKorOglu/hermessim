// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.location.LocationManager
import android.os.HandlerThread
import android.os.PowerManager
import android.os.Process
import android.os.UserHandle
import android.provider.Settings
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.util.Log
import android.view.Display
import com.keremgok.hermessim.wire.ChargeState
import org.json.JSONObject

/**
 * Box mode: the host as a silent, screen-off box that takes no user input (16 Oct 2026).
 * Layers, most portable first; every change records the original value and box-off restores it:
 *  1. Screen guard: whenever the display turns on (power key, charger, a notification), hermessimd puts it
 *     back to sleep. Touch needs no switch of its own: Android stops the touch panel while the display is off.
 *  2. No OEM call screen: the host app takes the dialer role (SilentInCallUi has no UI), so the stock
 *     in-call activity never starts and never wakes the display.
 *  3. Settings: AOSP keys (ambient display, wake gestures, background Wi-Fi/BLE scans, location) plus
 *     per-manufacturer keys from profiles/oem/<maker>.json (Samsung: AOD, double tap to wake, motions).
 *     A key this phone doesn't have is left alone.
 *  4. Radio: LTE only while idle (allowed-network reason POWER, so the user's own choice is untouched);
 *     5G comes back while the hotspot is on. Calls are VoLTE either way.
 *  6. Network blocked for Google Play services + Play Store (no background data, no app updates on the box):
 *     hermessimd NETBLOCK, an iptables chain on their uids; re-applied at boot, removed on restore.
 *  5. Wi-Fi client off (16 Oct 2026): no association wake-ups or scans, no Wi-Fi Calling (only VoLTE audio is
 *     measured), and a rooted phone isn't on the home LAN. The hotspot works with the client off; after the
 *     hotspot stops, Android may bring the client back, so we switch it off again.
 * Escape: Volume Up x3 then Volume Down x3 (hermessimd reads the keys) suspends box mode for 10 min; it
 * comes back at the first screen-off after that. The charge limit is separate and always applies.
 */
object Box {
    private const val TAG = "HermesSimHost"
    private const val ESCAPE_MS = 10 * 60_000L
    private const val DIALER_ROLE = "android.app.role.DIALER"
    private const val REASON_POWER = 1 // TelephonyManager.ALLOWED_NETWORK_TYPES_REASON_POWER
    private const val BITMASK_NR = 1L shl 19 // TelephonyManager.NETWORK_TYPE_BITMASK_NR
    private const val BITMASK_LTE = (1L shl 12) or (1L shl 18) // NETWORK_TYPE_BITMASK_LTE | _LTE_CA

    /** The mask without 5G, or [mask] itself when that would leave no LTE (a "5G only" choice would become "no
     *  radio": no calls, no texts; audit, 19 Oct). */
    private fun withoutNr(mask: Long): Long = (mask and BITMASK_NR.inv()).let { if (it and BITMASK_LTE == 0L) mask else it }

    /** Target percent; the daemon derives the charge/resume/drain band (60 -> 57..62). 100 = off. */
    const val DEFAULT_CHARGE_LIMIT = 80
    private val NET_BLOCK = listOf("com.google.android.gms", "com.android.vending")

    private lateinit var app: Context
    private var onChange: () -> Unit = {}

    @Volatile var chargeSupported = false
        private set

    @Volatile private var hotspotOn = false

    private val prefs get() = app.getSharedPreferences("box", Context.MODE_PRIVATE)

    /** [start] ran: the readers below are safe before it (the setup screen and Retire can come first; audit, 20 Oct 2026). */
    val ready get() = ::app.isInitialized
    val on get() = ready && prefs.getBoolean("on", false)
    val suspendedUntil get() = if (ready) prefs.getLong("suspended_until", 0) else 0L
    val suspended get() = System.currentTimeMillis() < suspendedUntil
    val chargeLimit get() = if (ready) prefs.getInt("charge_limit", DEFAULT_CHARGE_LIMIT) else DEFAULT_CHARGE_LIMIT

    /** Box settings are currently applied (on and not suspended by the escape gesture). */
    private val applied get() = prefs.getBoolean("applied", false)

    /** On but not applied right now: the escape window, or after it until the screen goes off. What the iPhone is told
     *  (the window's end alone said "active" while the screen, power key and AOD were still the phone's own). */
    val pausedNow get() = on && !applied

    /** The power button is blocked while box settings are applied (the daemon re-grabs it after a restart). */
    val blocksPowerKey get() = ::app.isInitialized && applied

    fun start(
        ctx: Context,
        changed: () -> Unit,
    ) {
        app = ctx.applicationContext
        onChange = changed
        app.registerReceiver(
            screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            },
        )
        // The display's own state, on a thread of its own: the SCREEN_ON broadcast is ordered, and after a call it reached
        // the host 1.1 s after the display turned on (a system receiver before ours took 835 ms, 19 Dec 2026)
        val display = HandlerThread("box-display").apply { start() }
        app.getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, Bg.handler("box-display", display.looper))
        setChargeLimit(chargeLimit)
        if (on && !suspended) {
            apply()
        } else if (on) {
            scheduleResume(suspendedUntil - System.currentTimeMillis())
        }
        Log.i(TAG, "box mode ${if (on) "on" else "off"}${if (suspended) " (suspended)" else ""}, charge limit $chargeLimit%")
    }

    fun set(enable: Boolean) {
        prefs
            .edit()
            .putBoolean("on", enable)
            .putLong("suspended_until", 0)
            .apply()
        WakeAlarm.cancel(app, RESUME_ALARM)
        if (enable) apply() else restore()
        onChange()
    }

    fun setChargeLimit(percent: Int) {
        val p = percent.coerceIn(50, 100)
        prefs.edit().putInt("charge_limit", p).apply()
        Daemon.charge(p)
        askChargeState() // a new limit changes the state now, not at the next ask
    }

    /** What the charge limit does now (Power.charge_state), from the daemon's CHARGE? and the battery. */
    @Volatile var chargeState = ChargeState.CHARGE_STATE_UNSPECIFIED
        private set
    private const val CHARGE_ASK_MS = 30_000L
    private var chargeAskedAt = 0L
    private var batteryLevel = -1
    private var batteryPlugged = false

    /** Main: a battery broadcast. Asks the daemon at most every 30 s; the answer comes back on main. */
    fun batteryChanged(
        level: Int,
        plugged: Boolean,
    ) {
        batteryLevel = level
        batteryPlugged = plugged
        if (android.os.SystemClock.elapsedRealtime() - chargeAskedAt >= CHARGE_ASK_MS) askChargeState()
    }

    private fun askChargeState() {
        if (!ready || batteryLevel < 0) return
        chargeAskedAt = android.os.SystemClock.elapsedRealtime()
        Daemon.query("CHARGE?") { reply ->
            val s = ChargeStateCore.state(reply, chargeLimit, chargeSupported, batteryPlugged, batteryLevel)
            if (s != chargeState) {
                chargeState = s
                onChange()
            }
        }
    }

    /** Main: hermessimd answered a CHARGE (now or after it came back). */
    fun chargeAnswered(ok: Boolean) {
        if (!ready) return
        val changed = ok != chargeSupported
        chargeSupported = ok
        if (!ok) reportChargeNodes()
        if (changed) {
            onChange()
            askChargeState()
        }
    }

    /**
     * No charge node hermessimd knows on this phone: the names of the battery nodes it has (no values), once per
     * firmware, so the next ones are added from real phones rather than guessed (31 Oct 2026; box.c CAP/CUT_NODES).
     */
    private fun reportChargeNodes() {
        val key = "charge_nodes_${android.os.Build.FINGERPRINT}"
        if (prefs.getBoolean(key, false) || !Diag.enabled) return
        prefs.edit().putBoolean(key, true).apply()
        Bg.single("charge-nodes").execute {
            val r =
                Root.sh(
                    "for d in /sys/class/power_supply/* /sys/class/qcom-battery; do [ -d \"\$d\" ] && echo \"\${d##*/}: \$(ls \"\$d\" | tr '\\n' ' ')\"; done",
                    10_000,
                )
            if (r.ok) Diag.event("charge_unsupported", org.json.JSONObject().put("nodes", r.out.take(3000)), withLog = false)
        }
    }

    /** Escape gesture (from hermessimd): screen usable for 10 minutes. */
    fun escape() {
        if (!on) return
        Log.i(TAG, "box mode suspended for ${ESCAPE_MS / 60000} min (escape gesture)")
        prefs.edit().putLong("suspended_until", System.currentTimeMillis() + ESCAPE_MS).apply()
        restore()
        scheduleResume(ESCAPE_MS)
        onChange()
        // Whoever used the gesture wants to look at the host: show the setup checklist.
        runCatching {
            app.startActivity(Intent(app, SetupActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { Log.w(TAG, "box: could not open the setup screen: $it") }
    }

    /** Hotspot on: allow 5G for its data; off: LTE only while idle. */
    fun hotspotChanged(isOn: Boolean) {
        if (hotspotOn == isOn) return
        hotspotOn = isOn
        if (applied) {
            setLteOnly(!isOn)
        }
    }

    fun callScreenHidden(): Boolean = app.getSystemService(TelecomManager::class.java).defaultDialerPackage == app.packageName

    // Back on at the first screen-off after the escape window (or at once if the screen is already off). On a WakeAlarm:
    // a main-thread timer stopped in deep sleep, and box mode stayed off for hours past the window (audit, 1 Nov 2026).
    private const val RESUME_ALARM = "box-resume"

    private fun scheduleResume(ms: Long) = WakeAlarm.set(app, RESUME_ALARM, ms.coerceAtLeast(0)) { resume.run() }

    private val resume =
        Runnable {
            if (!on || suspended || Retire.running) return@Runnable
            if (app.getSystemService(PowerManager::class.java).isInteractive) return@Runnable // wait for SCREEN_OFF
            Log.i(TAG, "box mode back on after escape")
            apply()
            onChange()
        }

    private val screenReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(
                c: Context,
                i: Intent,
            ) {
                when (i.action) {
                    Intent.ACTION_SCREEN_ON -> displayOn("broadcast")

                    Intent.ACTION_SCREEN_OFF -> {
                        displayOff()
                        if (on && !suspended && !applied) resume.run()
                    }
                }
            }
        }

    private val displayListener =
        object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit

            override fun onDisplayRemoved(displayId: Int) = Unit

            override fun onDisplayChanged(displayId: Int) {
                if (displayId != Display.DEFAULT_DISPLAY) return
                val state = app.getSystemService(DisplayManager::class.java).getDisplay(displayId)?.state ?: return
                if (state == Display.STATE_ON) displayOn("display listener") else displayOff()
            }
        }

    // The time the display is on, handled once by the display listener or the SCREEN_ON broadcast, whichever is first
    private val period = ScreenWakeCore.Period()

    /**
     * The display turned on ([source] heard it): box mode puts it back to sleep, and logs how soon after a call's end it
     * turned on (when a call just ended), then what turned it on.
     */
    private fun displayOn(source: String) {
        if (!on || suspended || Retire.running) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (!period.on(now, app.getSystemService(PowerManager::class.java).isInteractive)) return
        val sinceEnd = ScreenWakeCore.sinceCallEnd(now, CallRegistry.endedAt)
        val after = if (sinceEnd == null) "" else " $sinceEnd ms after a call ended"
        Log.i(TAG, "box mode: display turned on$after ($source), putting it back to sleep")
        Daemon.screenOff()
        logWaker(sinceEnd)
    }

    private fun displayOff() {
        val ms = period.off(android.os.SystemClock.elapsedRealtime()) ?: return
        Log.i(TAG, "box mode: display off again after $ms ms")
    }

    /**
     * What turned the display on, from the last [ScreenWakeCore.WINDOW_MS]: the power manager's wake lines, the apps
     * that turned the screen on and the screen wake locks. Each display-on goes to the host log. One that came
     * [sinceEnd] ms after a call's end also goes to the server, once per cause on this firmware: which part of which
     * phone turns the screen on when a call ends is then known for phones no one here has.
     */
    private fun logWaker(sinceEnd: Long?) {
        val from = System.currentTimeMillis() - ScreenWakeCore.WINDOW_MS
        val logSince = stamp("MM-dd HH:mm:ss.SSS", from)
        val opsSince = stamp("yyyy-MM-dd HH:mm:ss.SSS", from)
        Thread {
            val w =
                ScreenWakeCore.Waker(
                    wakeUps = readRoot("logcat -d -b system -s PowerManagerService:I -T '$logSince'") { ScreenWakeCore.wakeUps(it, logSince) },
                    apps = readRoot("dumpsys appops --op TURN_ON_SCREEN") { ScreenWakeCore.screenOnApps(it, opsSince) },
                    locks = readRoot("dumpsys power | sed -n '/Wake Lock Log/,/^\$/p'") { ScreenWakeCore.Reading(ScreenWakeCore.wakeLocks(it, logSince)) },
                    guard = Compat.prop("sys.hermessim.guard") == "1",
                )
            Log.i(TAG, "box mode: what turned the display on: ${w.line()}")
            if (sinceEnd == null) return@Thread
            val detail =
                JSONObject()
                    .put("what", Scrub.text(w.cause()))
                    .put("ms_after_call_end", sinceEnd)
                    .put("sources", Scrub.text(w.line()))
            Diag.event("call_end_wake", detail, withLog = false, onceFor = android.os.Build.FINGERPRINT)
        }.apply { isDaemon = true }.start()
    }

    private fun stamp(
        pattern: String,
        ms: Long,
    ): String = java.text.SimpleDateFormat(pattern, java.util.Locale.US).format(java.util.Date(ms))

    /** [cmd]'s output through [parse], or null (logged) when the root shell could not run it. */
    private fun readRoot(
        cmd: String,
        parse: (String) -> ScreenWakeCore.Reading,
    ): ScreenWakeCore.Reading? {
        val r = Root.sh(cmd, 10_000)
        if (r.ok) return parse(r.out)
        Log.w(TAG, "box mode: ${cmd.substringBefore(' ')} unreadable: ${r.last}")
        return null
    }

    // ------------------------------------------------------------------ apply / restore

    private fun apply() {
        val orig = JSONObject(prefs.getString("orig", "{}")!!)
        writePlan(orig)
        // The phone app to give back at Retire, before the role is taken; never ourselves (the host already holds it
        // from its first start, and "us" was recorded as the phone's own; audit, 20 Oct 2026)
        val dialer = app.getSystemService(TelecomManager::class.java).defaultDialerPackage
        Retire.rememberDialer(app, dialer)
        if (!orig.has("dialer") && dialer != app.packageName) orig.put("dialer", dialer ?: "")
        // uids whose network box mode blocks (recorded so restore unblocks exactly these)
        val uids = NET_BLOCK.mapNotNull { runCatching { app.packageManager.getPackageUid(it, 0) }.getOrNull() }.distinct()
        orig.put("netblock", org.json.JSONArray(uids))
        uids.forEach { Daemon.netblock(it, true) }
        prefs
            .edit()
            .putString("orig", orig.toString())
            .putBoolean("applied", true)
            .apply()
        Daemon.role(DIALER_ROLE, app.packageName)
        // The host's Wi-Fi follows HostWifi's rule (box mode or not), not box mode.
        setLocation(false)
        setLteOnly(!hotspotOn)
        Daemon.powerKey(true) // no wake-and-flash on a power press (19 Oct)
        if (app.getSystemService(PowerManager::class.java).isInteractive) Daemon.screenOff()
        Log.i(TAG, "box mode applied (${orig.length()} originals saved)")
    }

    /** Writes box mode's settings, each one's value before it kept in [orig] (the first time only). */
    private fun writePlan(orig: JSONObject) {
        for ((ns, key, value) in plan()) {
            val id = "$ns/$key"
            val cur = original(id, read(ns, key)) ?: continue // not on this phone: leave it alone
            if (!orig.has(id)) orig.put(id, cur)
            if (cur != value) write(ns, key, value)
        }
    }

    private fun restore() {
        val orig = JSONObject(prefs.getString("orig", "{}")!!)
        for (id in orig.keys()) {
            if (id == "dialer" || id == "location" || id == "wifi" || id == "netblock") continue
            val (ns, key) = id.split("/", limit = 2)
            write(ns, key, orig.getString(id))
        }
        // The phone app role stays: a host is the phone app whether or not box mode is on (Relay.guardDialerRole)
        if (orig.optBoolean("location", false)) setLocation(true)
        orig.optJSONArray("netblock")?.let { a -> for (i in 0 until a.length()) Daemon.netblock(a.getInt(i), false) }
        setLteOnly(false)
        Daemon.powerKey(false)
        prefs
            .edit()
            .remove("orig")
            .putBoolean("applied", false)
            .apply()
        Log.i(TAG, "box mode restored ${orig.length()} settings")
    }

    /** Box values every phone gets (namespace, key, value). */
    internal val AOSP_KEYS =
        listOf(
            Triple("secure", "doze_always_on", "0"), // always-on / ambient display
            Triple("secure", "doze_enabled", "0"), // ambient display for notifications
            Triple("secure", "doze_pulse_on_pick_up", "0"),
            Triple("secure", "doze_pulse_on_double_tap", "0"),
            Triple("secure", "doze_tap_gesture", "0"),
            Triple("secure", "doze_wake_screen_gesture", "0"),
            Triple("secure", "wake_gesture_enabled", "0"),
            Triple("secure", "camera_double_tap_power_gesture_disabled", "1"),
            Triple("global", "wifi_scan_always_enabled", "0"), // background Wi-Fi scans for location
            Triple("global", "ble_scan_always_enabled", "0"), // background BLE scans (our BLE link is unaffected)
            Triple("global", "stay_on_while_plugged_in", "0"),
            // Theater mode: Android no longer wakes the display on charger plug or unplug, so box mode does not have
            // to put it back to sleep (a flash). The escape gesture still works: escape() restores this before the
            // setup screen turns the display on.
            Triple("global", "theater_mode_on", "1"),
        )

    /** Keys Android leaves unset until first written, with the value an unset key means (theater mode: off). */
    private val UNSET_MEANS = mapOf("global/theater_mode_on" to "0")

    /** The value to restore for [id]: its current one, or what an unset key means; null leaves the key alone. */
    internal fun original(
        id: String,
        current: String?,
    ): String? = current ?: UNSET_MEANS[id]

    /** (namespace, key, box value): AOSP keys for every phone + the maker's keys from its OEM profile. */
    private fun plan(): List<Triple<String, String, String>> {
        val l = AOSP_KEYS.toMutableList()
        Profiles.forManufacturer(app)?.optJSONObject("box")?.let { box ->
            for (ns in listOf("system", "secure", "global")) {
                val o = box.optJSONObject(ns) ?: continue
                for (k in o.keys()) l += Triple(ns, k, o.get(k).toString())
            }
        }
        return l
    }

    private fun read(
        ns: String,
        key: String,
    ): String? =
        runCatching {
            val r = app.contentResolver
            when (ns) {
                "system" -> Settings.System.getString(r, key)
                "secure" -> Settings.Secure.getString(r, key)
                else -> Settings.Global.getString(r, key)
            }
        }.getOrNull()

    private fun write(
        ns: String,
        key: String,
        value: String,
    ) {
        val r = app.contentResolver
        runCatching {
            when (ns) {
                "system" -> Settings.System.putString(r, key, value)
                "secure" -> Settings.Secure.putString(r, key, value)
                else -> Settings.Global.putString(r, key, value)
            }
        }.onFailure { Log.w(TAG, "box: $ns/$key=$value failed: $it") }
    }

    /** Location off in box mode (@SystemApi setLocationEnabledForUser, WRITE_SECURE_SETTINGS). */
    @SuppressLint("MissingPermission")
    private fun setLocation(enabled: Boolean) =
        runCatching {
            val lm = app.getSystemService(LocationManager::class.java)
            if (!enabled && lm.isLocationEnabled) {
                val orig = JSONObject(prefs.getString("orig", "{}")!!).put("location", true)
                prefs.edit().putString("orig", orig.toString()).apply()
            }
            LocationManager::class.java
                .getMethod("setLocationEnabledForUser", Boolean::class.java, UserHandle::class.java)
                .invoke(lm, enabled, Process.myUserHandle())
        }.onFailure { Log.w(TAG, "box: location ${if (enabled) "on" else "off"} failed: ${it.cause ?: it}") }

    /** LTE-only (no NR) through the POWER reason on every active SIM; false lifts the restriction. */
    private fun setLteOnly(lteOnly: Boolean) {
        val base = app.getSystemService(TelephonyManager::class.java)
        for (info in Sims.active(app)) {
            runCatching {
                val tm = base.createForSubscriptionId(info.subscriptionId)
                if (android.os.Build.VERSION.SDK_INT <
                    31
                ) {
                    return@runCatching setLteOnlyR(tm, info.subscriptionId, info.simSlotIndex, lteOnly)
                }
                val set = TelephonyManager::class.java.getMethod("setAllowedNetworkTypesForReason", Int::class.java, Long::class.java)
                // Every type the modem has, not the user's choice: the modem intersects the reasons, and a POWER mask copied
                // from the user's choice kept an old choice in force after the client changed the network mode.
                val all = NetworkModes.supported(tm)
                if (all == 0L) return@runCatching Log.w(TAG, "box: slot ${info.simSlotIndex} network types unknown: left alone")
                set.invoke(tm, REASON_POWER, if (lteOnly) withoutNr(all) else all)
                Log.i(TAG, "box: slot ${info.simSlotIndex} ${if (lteOnly) "LTE only (idle)" else "5G allowed"}")
            }.onFailure { Log.w(TAG, "box: network types failed: ${it.cause ?: it}") }
        }
    }

    /** Android 11 has no per-reason network types (Redmi Note 8 Pro, 19 Oct): no 5G radio -> nothing to do; else
     *  setAllowedNetworkTypes (@SystemApi, R) with the original remembered per SIM and put back after. */
    private fun setLteOnlyR(
        tm: TelephonyManager,
        sub: Int,
        slot: Int,
        lteOnly: Boolean,
    ) {
        val c = TelephonyManager::class.java
        val supported = c.getMethod("getSupportedRadioAccessFamily").invoke(tm) as Long
        if (supported and BITMASK_NR == 0L) {
            if (lteOnly) Log.i(TAG, "box: slot $slot has no 5G radio: LTE only not needed")
            return
        }
        val key = "allowed_$sub"
        val cur = c.getMethod("getAllowedNetworkTypes").invoke(tm) as Long
        val target =
            if (lteOnly) {
                if (!prefs.contains(key)) prefs.edit().putLong(key, cur).apply()
                withoutNr(cur)
            } else {
                prefs.getLong(key, cur or BITMASK_NR).also { prefs.edit().remove(key).apply() }
            }
        c.getMethod("setAllowedNetworkTypes", Long::class.java).invoke(tm, target)
        Log.i(TAG, "box: slot $slot ${if (lteOnly) "LTE only (idle)" else "5G allowed"} (Android 11)")
    }
}

/** hermessimd events: the box-mode escape gesture, and "I (re)started" so the app reconnects at once. */
class DaemonEventReceiver : BroadcastReceiver() {
    override fun onReceive(
        ctx: Context,
        intent: Intent,
    ) {
        when (intent.action) {
            "com.keremgok.hermessim.host.BOX_ESCAPE" -> {
                runCatching { Box.escape() }
            }

            "com.keremgok.hermessim.host.DAEMON_UP" -> {
                HostService.ensure(ctx)
                Daemon.reconnect()
            }
        }
    }
}
