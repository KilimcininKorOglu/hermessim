// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * A pairing the host accepted that brought no Hello reports itself, with both sides of what Bluetooth did.
 *
 * A Poco X3 NFC on MIUI 14 accepted an S25 Ultra's pairing again and again, the phone subscribed, and its Hello never
 * arrived; the owner reinstalled the ROM, the host and the client several times over two days (27-28 Nov 2026). Nothing
 * was reported by itself (the silent-link watch is for a phone that is already paired), and the reports sent by hand
 * held neither what Android said about the bond nor what the Bluetooth stack did with the phone's requests.
 *
 * So the host keeps the steps of a pairing as Android tells them (links, pairing requests and their kind, bond states
 * with the reason one ended, the other radio joining in), and [WAIT_MS] after a pairing request it accepted without a
 * Hello following, sends them with the chip's record of those seconds ([HciPairing]) and its log (pairing_no_hello).
 * A report sent by hand from the pairing screen carries the same ([forReport]).
 *
 * Phones are "phone A", "phone B" by address in order of appearance: an address never leaves the host, and whether
 * the same phone came back under another address is what the steps must be able to say.
 */
object PairWatch {
    private const val TAG = "HermesSimHost"
    const val WAIT_MS = 30_000L
    private const val KEEP_MS = 10 * 60_000L
    private const val MAX_STEPS = 80

    private lateinit var app: Context
    private val steps = ArrayDeque<Pair<Long, String>>()
    private val letters = LinkedHashMap<String, Int>()

    @Volatile private var acceptedAt = 0L

        // the last pairing request this host accepted (elapsed ms), 0 = none open
    @Volatile private var subscribedAt = 0L

    @Volatile private var helloAt = 0L

        // the last Hello over Bluetooth, and whose
    @Volatile private var helloMac: String? = null
    private const val HELLO_FIRST_MS = 5_000L

    @Volatile private var lastMac: String? = null
    private var waits = 0
    private var lastSent = 0L // when the last failed pairing was reported (elapsed ms), 0 = none yet

    /** For the event and a report: whether Bluetooth serves a client now, and where our service sits in the table. */
    @Volatile var place: () -> Int = { 0 }

    private fun who(mac: String?): String =
        synchronized(letters) {
            if (mac == null) return "a phone"
            "phone ${'A' + letters.getOrPut(mac) { letters.size } % 26}"
        }

    /** One step, as words. Any thread. */
    fun note(
        mac: String?,
        what: String,
    ) {
        val line = "${who(mac)}: $what"
        synchronized(steps) {
            steps.addLast(SystemClock.elapsedRealtime() to line)
            while (steps.size > MAX_STEPS) steps.removeFirst()
        }
    }

    fun bondName(s: Int) =
        when (s) {
            BluetoothDevice.BOND_NONE -> "none"
            BluetoothDevice.BOND_BONDING -> "pairing"
            BluetoothDevice.BOND_BONDED -> "paired"
            else -> "$s"
        }

    // BluetoothDevice.UNBOND_REASON_* (hidden constants; the values are the platform's since Android 4)
    private val UNBOND_REASON =
        mapOf(
            1 to "authentication failed",
            2 to "authentication rejected",
            3 to "authentication cancelled",
            4 to "the phone was gone",
            5 to "discovery in progress",
            6 to "authentication timed out",
            7 to "repeated attempts",
            8 to "the phone cancelled",
            9 to "removed",
        )

    private fun reasonName(r: Int) = if (r == 0) "" else UNBOND_REASON[r] ?: "reason $r"

    private val VARIANTS =
        listOf("PIN", "passkey", "confirm a number", "consent", "show a passkey", "show a PIN", "out of band", "16-digit PIN")

    private fun variantName(v: Int) = VARIANTS.getOrNull(v) ?: "kind $v"

    private fun typeName(d: BluetoothDevice) =
        when (runCatching { d.type }.getOrDefault(0)) {
            1 -> "classic"
            2 -> "LE"
            3 -> "both radios"
            else -> "type unknown"
        }

    private fun transportName(i: Intent) =
        when (i.getIntExtra("android.bluetooth.device.extra.TRANSPORT", 0)) {
            1 -> " (classic radio)"
            2 -> " (LE)"
            else -> ""
        }

    fun start(ctx: Context) {
        app = ctx.applicationContext
        app.registerReceiver(
            object : BroadcastReceiver() {
                override fun onReceive(
                    c: Context,
                    i: Intent,
                ) {
                    val d = i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                    val mac = d?.address
                    when (i.action) {
                        BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                            bondChanged(i, mac)
                        }

                        BluetoothDevice.ACTION_ACL_CONNECTED -> {
                            linkUp(i, d, mac)
                        }

                        BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                            note(mac, "radio link down${transportName(i)}")
                        }

                        "android.bluetooth.device.action.PAIRING_CANCEL" -> {
                            note(mac, "Android cancelled the pairing")
                            Log.i(TAG, "pairing: ${who(mac)} cancelled by Android")
                        }
                    }
                }
            },
            IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
                addAction("android.bluetooth.device.action.PAIRING_CANCEL")
            },
        )
    }

    private fun bondChanged(
        i: Intent,
        mac: String?,
    ) {
        val now = i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)
        val before = i.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, -1)
        val why = reasonName(i.getIntExtra("android.bluetooth.device.extra.REASON", 0))
        val text = "bond ${bondName(before)} -> ${bondName(now)}${if (why.isEmpty()) "" else " ($why)"}"
        note(mac, text)
        Log.i(TAG, "pairing: ${who(mac)} $text")
        if (mac != null && Relay.started() && droppedByAndroid(before, now, mac, Relay.clientMac())) bondLost(mac, why)
    }

    private fun linkUp(
        i: Intent,
        d: BluetoothDevice?,
        mac: String?,
    ) {
        note(mac, "radio link up${transportName(i).ifEmpty { d?.let { " (${typeName(it)})" }.orEmpty() }}")
        val transport = i.getIntExtra("android.bluetooth.device.extra.TRANSPORT", 0)
        if (crossKeyPairing(lastAcceptAt, SystemClock.elapsedRealtime(), mac, lastMac, transport)) {
            restartDropsBond("a cross-key pairing (a classic-radio link as it paired)")
        }
    }

    /** Android asked for a pairing to be confirmed. [ours]: this host answers it (its window is open, or its own phone). */
    fun request(
        i: Intent,
        d: BluetoothDevice,
        ours: Boolean,
    ) {
        val variant = i.getIntExtra(BluetoothDevice.EXTRA_PAIRING_VARIANT, -1)
        note(
            d.address,
            "pairing request (${variantName(variant)}, ${typeName(d)}, bond ${bondName(runCatching { d.bondState }.getOrDefault(-1))})" +
                if (ours) "" else ": left to Android",
        )
    }

    /** The host's answer to a pairing request went to Android ([ok]: taken). Pairing thread. */
    fun confirmed(
        mac: String,
        ok: Boolean,
    ) {
        note(mac, if (ok) "host accepted" else "host's accept REFUSED by Android")
        if (!ok || !::app.isInitialized) return
        if (helloCameFirst(mac, helloMac, helloAt, SystemClock.elapsedRealtime())) {
            note(mac, "its Hello had come already")
            return
        }
        lastMac = mac
        acceptedAt = SystemClock.elapsedRealtime()
        lastAcceptAt = acceptedAt
        waits = 0
        WakeAlarm.set(app, "pair-watch", WAIT_MS) { check() }
    }

    fun subscribed(mac: String) {
        subscribedAt = SystemClock.elapsedRealtime()
        note(mac, "subscribed")
    }

    /**
     * The phone's Hello can come before Android hands the host the request to confirm: that pairing has ended well
     * already, so no wait for a Hello starts (an iPhone's Hello 74 ms before the accept on a MediaTek phone, reported
     * as "no Hello", 5 Dec 2026). [helloAt] and [now]: elapsed ms.
     */
    fun helloCameFirst(
        mac: String,
        helloMac: String?,
        helloAt: Long,
        now: Long,
    ): Boolean = helloMac == mac && now - helloAt < HELLO_FIRST_MS

    /** A Hello over Bluetooth: whatever pairing was open ended well. */
    fun hello(mac: String) {
        helloMac = mac
        helloAt = SystemClock.elapsedRealtime()
        if (acceptedAt != 0L) note(mac, "said Hello")
        acceptedAt = 0
        if (::app.isInitialized) WakeAlarm.cancel(app, "pair-watch")
    }

    private fun check() {
        val at = acceptedAt
        if (at == 0L) return
        val mac = lastMac
        val bond = bondOf(mac)
        // Someone may still be answering a pairing dialog on the phone; and never a Bluetooth dump during a call
        if ((bond == BluetoothDevice.BOND_BONDING || CallRegistry.anyCall()) && waits < 4) {
            waits++
            WakeAlarm.set(app, "pair-watch", WAIT_MS) { check() }
            return
        }
        acceptedAt = 0
        val seconds = (SystemClock.elapsedRealtime() - at) / 1000
        val subscribed = subscribedAt >= at - 60_000
        Log.w(
            TAG,
            "pairing accepted $seconds s ago and no Hello followed (${who(
                mac,
            )}, bond ${bondName(bond)}${if (subscribed) ", subscribed" else ""})",
        )
        Thread { report(subscribed, seconds, bond) }
            .apply {
                isDaemon = true
                name = "pair-watch"
            }.start()
    }

    /** The bond state of [mac] as Android names it, or -1 when there is no phone or the adapter does not answer. */
    private fun bondOf(mac: String?): Int {
        if (mac == null) return -1
        return runCatching {
            app
                .getSystemService(android.bluetooth.BluetoothManager::class.java)
                .adapter
                .getRemoteDevice(mac)
                .bondState
        }.getOrNull()
            ?: -1
    }

    private fun report(
        subscribed: Boolean,
        seconds: Long,
        bond: Int,
    ) {
        if (!reportDue()) return
        val detail =
            JSONObject()
                .put("what", if (subscribed) "subscribed" else "not subscribed")
                .put("seconds", seconds)
                .put("bond", bondName(bond))
                .put("still_pairing", bond == BluetoothDevice.BOND_BONDING)
        fill(detail)
        Diag.event("pairing_no_hello", detail, force = true)
    }

    /**
     * Every failed pairing counts, not one in six hours: the first report from a phone came without the chip's record,
     * and the owner's next tries would have sent nothing (28 Nov 2026). At most one in ten minutes, asked before the
     * Bluetooth dump so that a refused one costs nothing.
     */
    @Synchronized private fun reportDue(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (!gapPassed(lastSent, now)) return false
        lastSent = now
        return true
    }

    /** Whether a report may go at [now] (elapsed ms) when the last one went at [last] (0 = none yet). Pure. */
    internal fun gapPassed(
        last: Long,
        now: Long,
    ): Boolean = last == 0L || now - last >= REPORT_GAP_MS

    private const val REPORT_GAP_MS = 10 * 60_000L

    @Volatile private var lostSent = 0L

        // when the last dropped bond was reported (elapsed ms), 0 = none yet
    @Volatile private var lastAcceptAt = 0L

        // like acceptedAt, and kept when the pairing's Hello has come
    @Volatile private var bluetoothDownAt = 0L // when Bluetooth last began to go off (elapsed ms), 0 = not yet
    private const val RESTART_WINDOW_MS = 30_000L
    private const val TRANSPORT_CLASSIC = 1 // BluetoothDevice.TRANSPORT_BREDR

    /** Bluetooth is going off (BleLink): a bond that goes in the next half minute went with the restart. */
    fun bluetoothWentDown() {
        bluetoothDownAt = SystemClock.elapsedRealtime()
    }

    /**
     * Whether a link that came up at [now] is a classic-radio link ([transport]) to the phone at [mac] that this host
     * accepted a pairing from ([lastMac]) in the last half minute ([acceptAt], 0 = none): the phone's Bluetooth
     * software pairs it "cross-key", which a restart of Bluetooth undoes ([restartDropsBond]). Elapsed ms. Pure
     * (PairWatchRestartTest).
     */
    internal fun crossKeyPairing(
        acceptAt: Long,
        now: Long,
        mac: String?,
        lastMac: String?,
        transport: Int,
    ): Boolean = transport == TRANSPORT_CLASSIC && acceptAt != 0L && now - acceptAt < RESTART_WINDOW_MS && mac != null && mac == lastMac

    /**
     * How long after Bluetooth began to go off ([downAt], 0 = it has not) a bond went at [now], when that is within
     * half a minute: the bond went with the restart. Null otherwise. Elapsed ms. Pure (PairWatchRestartTest).
     */
    internal fun sinceBluetoothOff(
        downAt: Long,
        now: Long,
    ): Long? = if (downAt == 0L) null else (now - downAt).takeIf { it in 0..RESTART_WINDOW_MS }

    /**
     * On this phone a restart of Bluetooth drops the paired phone's bond, so nothing of ours may restart it. Android
     * 13 and 14 remove, as each bonded device is loaded at Bluetooth's start, any other bonded record of the same
     * identity address (AdapterProperties.cleanupPrevBondRecordsFor: "Removing old bond record"). A phone whose
     * Bluetooth software pairs an iPhone "cross-key" keeps two records for it, one of the LE bond and one of the
     * classic key derived from it, and at the next start each is the other's "old record": both go, with their keys.
     * A Doov R70 lost its iPhone's pairing that way 1.5 s after the host's own Bluetooth reset for a link without a
     * Hello; the iPhone then answered "Authentication is insufficient" until its owner paired anew. Known from the
     * pairing itself ([crossKeyPairing]) or from a bond that went with a Bluetooth restart ([sinceBluetoothOff]); kept
     * for good: it is this phone's Bluetooth software, not this pairing.
     */
    fun restartDropsBond(): Boolean = ::app.isInitialized && marks().getBoolean(RESTART_DROPS_BOND, false)

    private fun restartDropsBond(why: String) {
        if (!::app.isInitialized || restartDropsBond()) return
        marks().edit().putBoolean(RESTART_DROPS_BOND, true).apply()
        Log.w(TAG, "pairing: a Bluetooth restart would drop this pairing ($why): the host won't reset Bluetooth for a silent link")
    }

    private fun marks() = app.getSharedPreferences("pairwatch", Context.MODE_PRIVATE)

    private const val RESTART_DROPS_BOND = "restart_drops_bond"

    /**
     * Whether a bond change from [before] to [now] of the phone at [mac] is Android dropping the paired phone's bond
     * by itself. [clientMac]: the paired phone's address, null when none is paired. An Unpair or a retirement clears
     * that address before it removes the bond, so a bond that goes while the address is still ours went by the
     * phone's own Bluetooth software. Pure (PairWatchBondLostTest).
     */
    internal fun droppedByAndroid(
        before: Int,
        now: Int,
        mac: String?,
        clientMac: String?,
    ): Boolean = before == BluetoothDevice.BOND_BONDED && now == BluetoothDevice.BOND_NONE && mac != null && mac == clientMac

    /**
     * Android dropped the paired phone's bond ([droppedByAndroid]): the phone can't use the link again until its owner
     * pairs anew, and nothing told us why. A Doov R70 lost its iPhone's bond at the host's update and again when the
     * iPhone was restarted, and the reports held the host's side only from minutes later. Reported at once, at most one
     * in ten minutes, with the last ten minutes' steps and what the Bluetooth software logged around it.
     */
    private fun bondLost(
        mac: String,
        why: String,
    ) {
        val sinceDown = sinceBluetoothOff(bluetoothDownAt, SystemClock.elapsedRealtime())
        Log.w(
            TAG,
            "pairing: the paired phone's bond was dropped by Android${if (why.isEmpty()) "" else " ($why)"}" +
                if (sinceDown != null) ", $sinceDown ms after Bluetooth went off" else "",
        )
        if (sinceDown != null) restartDropsBond("the bond went with a Bluetooth restart")
        Thread {
            if (!lostDue()) return@Thread
            Thread.sleep(1500) // what follows the drop belongs in the record too
            val detail =
                JSONObject()
                    .put("what", "by android")
                    .put("why", why)
                    .put("after_bluetooth_off_ms", sinceDown ?: -1)
                    .put("reset_was", Relay.silentStepOf(mac))
            fill(detail)
            Diag.event("bond_lost", detail, force = true)
        }.apply {
            isDaemon = true
            name = "bond-lost"
        }.start()
    }

    @Synchronized private fun lostDue(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (!gapPassed(lostSent, now)) return false
        lostSent = now
        return true
    }

    /** The steps and the chip's record into [detail]. Blocks for the Bluetooth dump (a few seconds); not in a call. */
    private fun fill(detail: JSONObject) {
        if (Relay.started()) detail.put("paired", Relay.pairedClient() != null).put("window", Relay.pairingOpen())
        detail
            .put("place", place())
            .put("steps", JSONArray(steps()))
        if (CallRegistry.anyCall()) {
            detail.put("hci_note", "not read: a call is on")
            return
        }
        val r = RadioLook.record()
        detail.put("hci_note", r.how).put("hci", JSONArray(HciPairing.lines(r.recs, endAgo = r.endAgo)))
        detail.put(
            "bt_log",
            JSONArray(
                stackLog(
                    Root
                        .sh(
                            "p=\$(pidof com.android.bluetooth || pidof com.google.android.bluetooth); " +
                                "[ -n \"\$p\" ] && logcat -d -v time --pid=\$p -t 20000 2>/dev/null | grep -v ' V/' | tail -n 6000",
                            10_000,
                        ).out,
                    System.currentTimeMillis() - STACK_LOG_MS,
                ),
            ),
        )
    }

    private const val STACK_LOG_MS = 150_000L
    private const val STACK_HEAD = 140
    private const val STACK_TAIL = 60

    // What says something about a pairing, a bond, the link's security or an answer that could not be sent
    private val STACK_WORDS =
        Regex(
            "(?i)bond|pair|smp|auth|encrypt|\\bkey|consolidat|identity|cross|\\btemp|remov|eatt|sendResponse|send_?rsp|conn_id|GATT_(Dis)?[Cc]onnect|\\bsec_|out of sync|discard",
        )

    // Xiaomi's stack logs every scan filter and every table lookup: thousands of lines a minute that crowd the rest out
    private val STACK_NOISE =
        Regex(
            "ScanManager|onScanFilter|ScanFilter|BluetoothDatabase|getDeviceType|bta_av_co|found p_reg|Ignore unknown conn ID|not used by BTA|bta_gattc_hdl_event",
        )
    private val STACK_LINE = Regex("""^(\d\d-\d\d \d\d:\d\d:\d\d\.\d{3}) ([VDIWEF])/([^(]*)\(\s*\d+\): ?(.*)$""")
    private val HEX_RUN = Regex("""\b(?:0x)?[0-9a-fA-F]{12,}\b""")
    private val MASKED_MAC = Regex("""(?i)\b(?:xx:){2,5}[0-9a-f:]{2,11}\b""")

    /**
     * What Android's Bluetooth process logged since [since] (epoch ms), from [logcat] ("-v time" lines): its warnings
     * and errors, and at lower levels what speaks of pairing, bonds, security or a lost answer; nothing of its most
     * detailed level and none of the scan bookkeeping (a Poco's 150 newest lines were all of that, and the pairing's
     * own second was not among them, 28 Nov 2026). Scrubbed like every log that leaves the host, with long runs of
     * hex (keys, addresses written without colons) and half-hidden addresses out as well, and no line that speaks of
     * a name. The first 140 and the last 60 lines when there are more, 200 characters each. Pure.
     */
    internal fun stackLog(
        logcat: String,
        since: Long,
        now: Long = System.currentTimeMillis(),
    ): List<String> {
        val f = java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.ROOT)
        val from = f.format(java.util.Date(since))
        val to = f.format(java.util.Date(now))
        val kept = logcat.lineSequence().mapNotNull { stackLine(it, from, to) }.toList()
        val most = STACK_HEAD + STACK_TAIL
        return if (kept.size <= most) kept else kept.take(STACK_HEAD) + "... ${kept.size - most} lines left out" + kept.takeLast(STACK_TAIL)
    }

    /** One line of the Bluetooth log as it is reported, or null when it is left out ([stackLog]). */
    private fun stackLine(
        line: String,
        from: String,
        to: String,
    ): String? {
        val m = STACK_LINE.find(line) ?: return null
        val (time, level, tag, msg) = m.destructured
        // The log's dates carry no year: a window across New Year's midnight keeps nothing, which is the safe side
        if (time < from || time > to || level == "V") return null
        if (!worthKeeping(level, tag, msg)) return null
        return "${time.substring(
            6,
        )} $level ${tag.trim()}: ${MASKED_MAC.replace(HEX_RUN.replace(Scrub.text(msg), "<hex>"), "<mac>")}".take(200)
    }

    /** Whether a line of [level], [tag] and [msg] says something about the pairing: no scan noise, no name, and a warning or a pairing word. */
    private fun worthKeeping(
        level: String,
        tag: String,
        msg: String,
    ): Boolean {
        if (STACK_NOISE.containsMatchIn(tag) || STACK_NOISE.containsMatchIn(msg)) return false
        if (msg.contains("name", ignoreCase = true)) return false
        return level in "WEF" || STACK_WORDS.containsMatchIn(tag) || STACK_WORDS.containsMatchIn(msg)
    }

    /** The last ten minutes' steps, oldest first, each with how long ago ("-31.2 s phone A: ..."). */
    fun steps(): List<String> {
        val now = SystemClock.elapsedRealtime()
        return synchronized(steps) { steps.filter { now - it.first <= KEEP_MS } }
            .map { "-${"%.1f".format(java.util.Locale.ROOT, (now - it.first) / 1000.0)} s ${it.second}" }
    }

    /**
     * For a report sent by hand: the same as the event, when a pairing was asked for in the last ten minutes and no
     * phone is being served over Bluetooth now; else null. Blocks like [fill].
     */
    fun forReport(serving: Boolean): JSONObject? {
        if (serving || steps().none { "pairing request" in it }) return null
        return JSONObject().also(::fill)
    }

    /** adb debug (PAIR_LOOK): what the event would carry now, into the log. */
    fun debug() =
        Thread {
            val d = JSONObject().also(::fill)
            Log.i(TAG, "PAIR_LOOK: ${d.optString("hci_note")}; place ${d.optInt("place")}")
            (0 until d.getJSONArray("steps").length()).forEach { Log.i(TAG, "PAIR_LOOK step: ${d.getJSONArray("steps").getString(it)}") }
            d.optJSONArray("hci")?.let { a -> (0 until a.length()).forEach { Log.i(TAG, "PAIR_LOOK hci: ${a.getString(it)}") } }
        }.apply { isDaemon = true }.start()
}
