// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * End-of-call audio check: a relayed call that lost part of its audio either way says so in the host log
 * ("call audio poor"), with the numbers that tell where the audio went: the daemon's txdrop, the bridge's backlog drops
 * and slow writes. The daemon counts its side (AUDIO?), the bridge its own here; [judge] decides. Nothing is sent to a
 * server by itself: the line stays in the log.
 *
 * Every relayed call leaves its numbers in the log and in [last], judged poor or not: a diagnostics request from the
 * client carries them (Relay.sendDiagnostics), so the host's side of "the call was choppy" no longer depends on which
 * lines the log excerpt happened to hold (a Galaxy A13's excerpt was the call's last half second, 10 Nov 2026).
 */
object CallAudioCheck {
    /** One call's bridge numbers (AudioBridge, any thread). */
    data class Bridge(
        val sessions: Long,
        val framesIn: Long,
        val framesOut: Long,
        val writes: Long,
        val dropped: Long,
        val slowestMs: Long,
        val stalls: Long,
        val bytesOut: Long = 0,
        val blockedMs: Long = 0,
        val leanFromIn: Long = -1,
        val leanFromDropped: Long = 0,
    ) {
        /**
         * What lean ([LeanAudio]) did, for a call's numbers: "no"; "from the start: 14 of 5598 dropped" (lean within the
         * channel's first [LEAN_AT_START] frames); or, when the host learned its link during the call, the frames
         * dropped before and after ("after 412 frames: 96 dropped before, 14 of 2600 after"). Pure (LeanAudioTest).
         */
        fun lean(): String {
            val after = "${dropped - leanFromDropped} of ${framesIn - leanFromIn}"
            return when {
                leanFromIn < 0 -> "no"
                leanFromIn <= LEAN_AT_START -> "from the start: $after dropped"
                else -> "after $leanFromIn frames: $leanFromDropped dropped before, $after after"
            }
        }
    }

    private val sessions = AtomicLong()
    private val framesIn = AtomicLong()
    private val framesOut = AtomicLong()
    private val writes = AtomicLong()
    private val dropped = AtomicLong()
    private val slowest = AtomicLong()
    private val stalls = AtomicLong()
    private val bytesOut = AtomicLong()
    private val blockedMs = AtomicLong()
    private val leanFromIn = AtomicLong(-1)
    private val leanFromDropped = AtomicLong()

    @Volatile private var internet = false

    @Volatile private var held = false

    @Volatile private var hotspotAtStart = "off"

    /** What the chip did with the call's last Bluetooth seconds, read as its audio left for the internet ([internetUsed]). */
    @Volatile private var fadeHci = ""
    private val fadeAsked = AtomicBoolean()

    /** The last relayed call's numbers ("what": "ok" or [judge]'s verdict) and when it ended (elapsedRealtime). */
    @Volatile var last: JSONObject? = null
        private set

    @Volatile private var lastAt = 0L

    /** What the radios were doing, for a stall's log line and a call's numbers (Daemon.start sets it; any thread). */
    @Volatile var radio: () -> String = { "" }

    /** [last] for a diagnostics report, with how long ago the call ended; null before the first call. */
    fun lastForReport(): JSONObject? =
        last?.let { JSONObject(it.toString()).put("ended_s_ago", (android.os.SystemClock.elapsedRealtime() - lastAt) / 1000) }

    /** A write at least this slow is a stall: the link stopped taking audio. */
    const val STALL_MS = 1000L

    /** A write this slow waited for the link (a frame comes every 10 ms): its time counts as blocked. */
    const val BLOCKED_MS = 40L

    /** Lean within this many frames of a call's Bluetooth audio (half a second) is lean from the start. */
    const val LEAN_AT_START = 50L

    /** A stretch of the call this long ([Windows]). */
    const val WINDOW_MS = 30_000L

    /** Concealed or starved frames this share of a stretch's live ones make the phone's audio poor. */
    const val WINDOW_PCT = 20L

    /** A stretch is judged from this many live frames (15 s of the 30). */
    const val WINDOW_LIVE_MIN = 1500L

    /**
     * The worst 30 s of the phone's audio in a call, from the daemon's AUDIO? totals the phone's reports bring (every
     * 5 s). The whole call's share hid a bad start: 30% of the first 40 s missing was 2.9% of an 8-minute call
     * (16 Dec 2026). Each sample is compared with the latest one at least [WINDOW_MS] older; samples closer than 1 s are
     * skipped, so the phone's report rate can't grow the list. Pure (CallAudioCheckTest).
     */
    class Windows {
        private val samples = ArrayDeque<LongArray>()

        /** The worst stretch's share in percent; -1 before one could be judged. */
        @Volatile var worstPct = -1L
            private set

        /** The totals at [atMs]: [bad] concealed plus starved frames, [live] live frames. */
        @Synchronized
        fun add(
            atMs: Long,
            bad: Long,
            live: Long,
        ) {
            val prev = samples.lastOrNull()
            if (prev != null && atMs - prev[0] < MIN_GAP_MS) return
            if (prev != null && live < prev[2]) samples.clear() // the daemon's totals started again
            samples.addLast(longArrayOf(atMs, bad, live))
            while (samples.size > 2 && atMs - samples[1][0] >= WINDOW_MS) samples.removeFirst()
            val base = samples.first()
            val dLive = live - base[2]
            if (atMs - base[0] < WINDOW_MS || dLive < WINDOW_LIVE_MIN) return
            worstPct = maxOf(worstPct, (bad - base[1]) * 100 / dLive)
        }

        @Synchronized
        fun reset() {
            samples.clear()
            worstPct = -1
        }

        private companion object {
            const val MIN_GAP_MS = 1000L
        }
    }

    private val windows = Windows()

    /** The call's worst 30 s so far ([Windows]); -1 before one could be judged. */
    val worstPct get() = windows.worstPct

    /**
     * The daemon's totals as a phone's report brought them ([Windows]); [atMs]: elapsedRealtime. Totals taken after
     * CALL_END (call=0) are left out: the daemon keeps the call's last ones until the next call, and the phone's report
     * after the end can reach here before the end-of-call check reads the windows ([CallEndLook]).
     */
    fun sample(
        totals: Map<String, Long>,
        atMs: Long,
    ) {
        if (totals["call"] == 0L) return
        val live = totals["live"] ?: return
        windows.add(atMs, (totals["plc"] ?: 0) + (totals["starved"] ?: 0), live)
    }

    /** A call's audio starts (CALL_START: the daemon's totals restart too). */
    fun begin(hotspot: String) {
        listOf(sessions, framesIn, framesOut, writes, dropped, slowest, stalls, bytesOut, blockedMs).forEach { it.set(0) }
        leanFromIn.set(-1)
        leanFromDropped.set(0)
        internet = false
        held = false
        hotspotAtStart = hotspot
        fadeHci = ""
        fadeAsked.set(false)
        windows.reset()
        LinkSignal.begin()
    }

    /** The call's Bluetooth audio went lean now ([LeanAudio]); the first time counts. */
    fun leanOn() {
        if (leanFromIn.compareAndSet(-1, framesIn.get())) leanFromDropped.set(dropped.get())
    }

    fun bridgeUp() {
        sessions.incrementAndGet()
    }

    fun frameIn() {
        framesIn.incrementAndGet()
    }

    fun dropped() {
        dropped.incrementAndGet()
    }

    /** One write: its frames, its bytes (each frame with its 2-byte length), how long the socket took it. */
    fun wrote(
        frames: Int,
        bytes: Int,
        ms: Long,
    ) {
        framesOut.addAndGet(frames.toLong())
        writes.incrementAndGet()
        bytesOut.addAndGet(bytes.toLong())
        if (ms >= BLOCKED_MS) blockedMs.addAndGet(ms)
        slowest.accumulateAndGet(ms, ::maxOf)
        if (ms >= STALL_MS) stalls.incrementAndGet()
    }

    /**
     * The call's audio runs over the internet from here. When it ran over Bluetooth until now, the phone has just given
     * that path up, and the chip's record still holds those seconds: by the call's end the record has rolled past them
     * (it keeps about half a minute), so a faded call never showed what its last Bluetooth seconds were. Read once per
     * call, off this thread: the look is a root command, and the Bluetooth dump behind it no longer has the call's audio.
     */
    fun internetUsed() {
        internet = true
        if (sessions.get() == 0L || !VoiceGate.fullVoice || !fadeAsked.compareAndSet(false, true)) return
        Thread({
            val hci = runCatching { RadioLook.look().hci }.getOrDefault("")
            fadeHci = hci
            android.util.Log.i("HermesSimHost", "call audio left Bluetooth for the internet; the chip's last seconds: ${hci.ifEmpty { "-" }}")
        }, "fade-look").start()
    }

    /** A call was put on hold: the client sends nothing then, so its side isn't judged. */
    fun held() {
        held = true
    }

    fun bridge() =
        Bridge(
            sessions.get(),
            framesIn.get(),
            framesOut.get(),
            writes.get(),
            dropped.get(),
            slowest.get(),
            stalls.get(),
            bytesOut.get(),
            blockedMs.get(),
            leanFromIn.get(),
            leanFromDropped.get(),
        )

    /**
     * What went wrong, or null: "both", "to_phone" (caller audio lost on its way to the phone), "from_phone" (the
     * phone's audio missing in the call, over it all or in its worst 30 s [worstPct]) or "stall". Pure
     * (CallAudioCheckTest). [d]: the daemon's AUDIO? totals.
     */
    fun judge(
        seconds: Long,
        d: Map<String, Long>,
        b: Bridge,
        held: Boolean,
        worstPct: Long = -1,
    ): String? {
        if (seconds < 10) return null
        val down = lostToPhone(d, b, held)
        val up = missingFromPhone(d, held) || (!held && worstPct >= WINDOW_PCT)
        return when {
            down && up -> "both"
            down -> "to_phone"
            up -> "from_phone"
            b.stalls > 0 -> "stall"
            else -> null
        }
    }

    /** Caller audio lost on its way to the phone: 3% of what was sent (from 500 frames), or a short capture. */
    private fun lostToPhone(
        d: Map<String, Long>,
        b: Bridge,
        held: Boolean,
    ): Boolean {
        val toClient = (d["sent"] ?: 0) - (d["noclient"] ?: 0)
        val lostDown = (d["txdrop"] ?: 0) + b.dropped
        return (toClient >= 500 && lostDown * 100 >= toClient * 3) || shortCapture(d, held)
    }

    /** The phone's audio missing in the call: concealed or starved frames are 5% of the live ones (from 500), no hold. */
    private fun missingFromPhone(
        d: Map<String, Long>,
        held: Boolean,
    ): Boolean {
        val live = d["live"] ?: 0
        return !held && live >= 500 && ((d["plc"] ?: 0) + (d["starved"] ?: 0)) * 100 >= live * 5
    }

    /**
     * The capture handed over less than real time: under 97% of the time its reads took, or read errors for 3% of the
     * frames. That caller audio is gone before the daemon or the bridge could drop it (a Galaxy A13 host's phone got 85
     * of 100 frames a second, 10 Nov 2026). Not judged with a hold in the call (the voice path stops then), nor with
     * under 5 s of capture or a daemon from before these totals.
     */
    private fun shortCapture(
        d: Map<String, Long>,
        held: Boolean,
    ): Boolean {
        val cap = d["cap"] ?: 0
        val capMs = d["capms"] ?: 0
        if (held || capMs < 5000) return false
        return cap * 1000 <= capMs * 97 || (d["caperr"] ?: 0) * 100 >= cap * 3
    }

    /** The daemon's AUDIO? reply as numbers ("OK call=1 session=1 ... live=2420"). */
    fun totals(reply: String): Map<String, Long> =
        Regex("""\b(\w+)=(-?\d+)""").findAll(reply).associate { it.groupValues[1] to (it.groupValues[2].toLongOrNull() ?: 0) }

    /**
     * The voice sessions of a call when the daemon ran it on another one than the SIM's slot stands for: (asked, used)
     * from the AUDIO? numbers [d], or null when the call stayed on the asked session or either number is missing (0).
     */
    fun sessionMoved(d: Map<String, Long>): Pair<Long, Long>? {
        val asked = d["asked"] ?: return null
        val used = d["session"] ?: return null
        return if (asked == 0L || used == 0L || asked == used) null else asked to used
    }

    /**
     * A call's numbers: [what] went wrong ("ok": nothing), from [d] (AUDIO?) and the bridge's [b]; [look] is what the
     * Bluetooth stack said right after the call ([RadioLook.look]; null when not asked: no audio went over Bluetooth).
     */
    fun detail(
        what: String,
        seconds: Long,
        d: Map<String, Long>,
        b: Bridge,
        reply: String,
        look: RadioLook.Look? = null,
    ): JSONObject =
        JSONObject()
            .put("what", what)
            .put("seconds", seconds)
            .put("via", via(b.sessions > 0, internet))
            .lossNumbers(d, b)
            .writeNumbers(b)
            // The rate the call ran on, not the idle one asked back as it ended
            .put(
                "ble_interval_ms",
                LinkPriority.reportedInterval(BleLink.callIntervalMs, BleLink.lastIntervalMs),
            ).put("fast_link", BleLink.fastAsk)
            .radio(look)
            .put("hotspot", hotspotAtStart)
            .put("radio", runCatching { radio() }.getOrDefault(""))
            .put("daemon", reply.removePrefix("OK ").take(340))
            .put("bridge", "in=${b.framesIn} out=${b.framesOut} writes=${b.writes} dropped=${b.dropped}")
            .packetNumbers(b)
            .fade()

    /** The chip's record of the seconds before a call's audio left Bluetooth for the internet ([internetUsed]). */
    private fun JSONObject.fade(): JSONObject = if (fadeHci.isEmpty()) this else put("hci_fade", fadeHci)

    /** Caller audio lost on its way to the phone, the phone's audio missing, and what the voice path handed over. */
    private fun JSONObject.lossNumbers(
        d: Map<String, Long>,
        b: Bridge,
    ): JSONObject {
        val toClient = ((d["sent"] ?: 0) - (d["noclient"] ?: 0)).coerceAtLeast(1)
        val live = (d["live"] ?: 0).coerceAtLeast(1)
        return put("to_phone_lost_pct", ((d["txdrop"] ?: 0) + b.dropped) * 100 / toClient)
            .put("from_phone_missing_pct", if (held) -1 else ((d["plc"] ?: 0) + (d["starved"] ?: 0)) * 100 / live)
            .captureNumbers(d)
    }

    /** The caller's audio the voice path handed over, against the time it took (100 = real time; -1: an older daemon). */
    private fun JSONObject.captureNumbers(d: Map<String, Long>): JSONObject {
        val capMs = d["capms"] ?: 0
        return put("capture_pct", if (capMs >= 1000) (d["cap"] ?: 0) * 1000 / capMs else -1).put("capture_errors", d["caperr"] ?: -1)
    }

    /** What the bridge's writes to the phone took. */
    private fun JSONObject.writeNumbers(b: Bridge): JSONObject =
        put("slowest_write_ms", b.slowestMs)
            .put("stalls", b.stalls)
            .put("frames_per_write", if (b.writes > 0) "%.2f".format(java.util.Locale.ROOT, b.framesOut.toDouble() / b.writes) else "-")
            .put("bridges", b.sessions)
            .put("held", held)

    /** How big a frame went out, how long writes waited for the link, and whether the link is small-packet or lean. */
    private fun JSONObject.packetNumbers(b: Bridge): JSONObject =
        // How big a frame went out on average and how long writes waited for the link in all: a limit in bytes shows
        // in the first (quiet stretches would pass), one in packets doesn't (a Galaxy A13, 11 Nov 2026)
        put("bytes_per_frame", if (b.framesOut > 0) b.bytesOut / b.framesOut else -1)
            .put("blocked_ms", b.blockedMs)
            // Whether the link sends in small radio packets, and what going lean for it did ([LeanAudio])
            .put("link_small", SmallPackets.text())
            .put("lean", b.lean())
            // How strongly this phone heard the other one through the call ([LinkSignal])
            .put("signal", LinkSignal.summary().ifEmpty { "-" })

    /**
     * The link's radio mode (sending/receiving), what was asked and heard about it, the scans sharing the radio, what the
     * chip did with the call's last seconds and what the link agreed on ([HciRing]).
     */
    private fun JSONObject.radio(look: RadioLook.Look?): JSONObject =
        put("phy", LinkRadio.inUse)
            .put("phy_log", LinkRadio.history())
            .put("bt_scans", look?.scans.orEmpty())
            .put("hci", look?.hci.orEmpty())
            .put("hci_link", look?.link.orEmpty())

    /**
     * [detail] as words, not JSON: the report's scrubber blanks quoted strings, and a JSON line then read
     * {"<…>":"<…>", …}. The daemon's totals are a few lines before it ("daemon <- AUDIO? -> OK …"). Pure (CallAudioCheckTest).
     */
    fun line(detail: JSONObject): String {
        val what = detail.optString("what")
        return "call audio ${if (what == "ok") "ok" else "poor ($what)"}: " +
            detail
                .keys()
                .asSequence()
                .filter { it != "what" && it != "daemon" }
                .joinToString(" ") { k -> detail.opt(k).toString().let { v -> if (' ' in v) "$k=[$v]" else "$k=$v" } }
    }

    private fun via(
        bluetooth: Boolean,
        internet: Boolean,
    ): String =
        when {
            bluetooth && internet -> "bluetooth+internet"
            bluetooth -> "bluetooth"
            internet -> "internet"
            else -> "none"
        }

    /** Daemon executor, at the call's end: [reply] is AUDIO?, [seconds] since the call connected, [look] as in [detail]. */
    fun check(
        reply: String,
        seconds: Long,
        look: RadioLook.Look? = null,
    ) {
        if (!VoiceGate.fullVoice) return
        val d = totals(reply)
        if (d["live"] == null) return // a daemon from before these totals
        val b = bridge()
        val worst = worstPct
        val what = judge(seconds, d, b, held, worst)
        val detail = detail(what ?: "ok", seconds, d, b, reply, look).put("worst_30s_missing_pct", worst)
        last = detail
        lastAt = android.os.SystemClock.elapsedRealtime()
        if (what == null) android.util.Log.i("HermesSimHost", line(detail)) else android.util.Log.w("HermesSimHost", line(detail))
        reports(what != null, seconds, b.leanFromIn >= 0, look?.sending?.late).forEach { r ->
            val sent = JSONObject(detail.toString()).apply { r.what?.let { put("what", it) } }
            Diag.event(r.name, sent, withLog = r.withLog, onceFor = if (r.oncePerVersion) Diag.version() else null)
        }
        fadeEvent(detail)
    }

    /** A call whose audio left Bluetooth for the internet: what the chip did in the seconds before, whatever the verdict. */
    private fun fadeEvent(detail: JSONObject) {
        if (fadeHci.isEmpty() || fadeHci.startsWith("no record")) return
        Diag.event("call_radio", JSONObject(detail.toString()).put("what", "fade"), withLog = false)
    }

    /** A report the call's end sends to the server: [what] replaces the detail's own when set. */
    data class Report(
        val name: String,
        val what: String? = null,
        val withLog: Boolean = false,
        val oncePerVersion: Boolean = false,
    )

    /**
     * The reports for a call's end. A poor call: call_audio_poor with the host log. A fine call of 10 s or more:
     * call_audio_lean when it went lean (whether lean works is only known from a fine call), and call_radio when the
     * chip's record was read ([late]): every late one, a baseline once per version.
     */
    fun reports(
        poor: Boolean,
        seconds: Long,
        wentLean: Boolean,
        late: Boolean?,
    ): List<Report> {
        if (poor) return listOf(Report("call_audio_poor", withLog = true))
        if (seconds < 10) return emptyList()
        return listOfNotNull(
            Report("call_audio_lean").takeIf { wentLean },
            late?.let { if (it) Report("call_radio", "late") else Report("call_radio", "baseline", oncePerVersion = true) },
        )
    }
}
