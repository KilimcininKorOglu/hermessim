package com.keremgok.hermessim.host

/**
 * What box mode logs when the display turns on: how long after the end of a call it did, and what woke it: the power
 * manager's own line about the wake, the apps that turned the screen on (appops) and the screen wake locks taken just
 * before. The display turns on when a call ends and when charging stops or starts, and box mode then puts it back to
 * sleep; these lines measure that flash. A display that turns on right after a call's end also goes to the server, so
 * what turns the screen on is known for phones no one here has. The rules are here so they are tested on the JVM.
 */
object ScreenWakeCore {
    /** A display that turns on this long after a call ended counts as woken by that end. */
    const val AFTER_CALL_MS = 10_000L

    /** How far before the display turned on the wake records (power manager log, appops, wake lock log) are read. */
    const val WINDOW_MS = 3_000L

    /** At most this many lines of one source go into a report, each cut at [LINE_MAX] characters. */
    const val LINES_MAX = 5
    const val LINE_MAX = 200

    /**
     * What one source shows for a display-on: [found] its parsed entries; [other] its lines in the window when none
     * parsed, raw and cut, so a format this code does not know still reaches the server.
     */
    data class Reading(
        val found: List<String>,
        val other: List<String> = emptyList(),
    )

    // A logcat line's time: "12-19 23:53:33.167  1318  4018 I PowerManagerService: ..."
    private val STAMP = Regex("""^(\d\d-\d\d \d\d:\d\d:\d\d\.\d{3})\s""")

    // "Waking up from Asleep (uid=1000, reason=WAKE_REASON_UNKNOWN, details=wakeUp)..."
    private val WAKE = Regex("""Waking up from \S+ \((.+)\)""")

    // An appops dump: "    Package com.android.server.telecom:", then "      Access: [pers-s] 2026-12-19 21:30:23.203 (...)"
    private val PACKAGE = Regex("""^\s*Package (\S+):\s*$""")
    private val ACCESS = Regex("""Access: \[[^\]]*] (\d{4}-\d\d-\d\d \d\d:\d\d:\d\d\.\d{3})""")

    // The ids in a wake that differ from phone to phone (an app's uid; Android 12+ also names the display group)
    private val IDS = Regex("""(groupId|uid)=\d+, """)

    private fun cut(lines: List<String>) = lines.map { it.take(LINE_MAX) }

    /**
     * The power manager's wakes at or after [since] ("MM-dd HH:mm:ss.SSS"), oldest first, from its log
     * ("logcat -b system -s PowerManagerService:I"): what is inside the brackets of "Waking up from Asleep (...)".
     */
    fun wakeUps(
        log: String,
        since: String,
    ): Reading {
        val window = log.lines().filter { line -> STAMP.find(line)?.groupValues?.get(1)?.let { it >= since } == true }
        val found = window.mapNotNull { WAKE.find(it)?.groupValues?.get(1) }
        return if (found.isEmpty()) Reading(emptyList(), cut(window.take(LINES_MAX))) else Reading(cut(found.takeLast(LINES_MAX)))
    }

    /**
     * The apps whose screen-on ("dumpsys appops --op TURN_ON_SCREEN") is at or after [since]
     * ("yyyy-MM-dd HH:mm:ss.SSS"), the latest first. A dump that names no app at all arrives raw.
     */
    fun screenOnApps(
        dump: String,
        since: String,
    ): Reading {
        var pkg: String? = null
        val accesses = mutableListOf<Pair<String, String>>()
        for (line in dump.lines()) {
            PACKAGE.find(line)?.let { pkg = it.groupValues[1] }
            val at = ACCESS.find(line)?.groupValues?.get(1) ?: continue
            pkg?.let { accesses += it to at }
        }
        if (accesses.isEmpty()) return Reading(emptyList(), cut(dump.lines().map { it.trim() }.filter { it.isNotEmpty() }.take(LINES_MAX)))
        val found = accesses.filter { it.second >= since }.sortedByDescending { it.second }.map { it.first }.distinct()
        return Reading(cut(found.take(LINES_MAX)))
    }

    /** What woke the display: each source's [Reading], null when it could not be read, and whether the guard is on. */
    class Waker(
        val wakeUps: Reading?,
        val apps: Reading?,
        val locks: Reading?,
        val guard: Boolean,
    ) {
        /** One report per cause: the guard's state, the latest app and the latest wake without its ids. */
        fun cause(): String {
            val app = apps?.found?.firstOrNull() ?: shown(apps)
            val wake = wakeUps?.found?.lastOrNull()?.replace(IDS, "") ?: shown(wakeUps)
            return "guard ${onOff()}; app $app; wake $wake".take(LINE_MAX)
        }

        /** The host log's line: every source in full. */
        fun line(): String = "guard ${onOff()}; wake ${all(wakeUps)}; apps ${all(apps)}; screen locks ${all(locks)}"

        private fun onOff() = if (guard) "on" else "off"

        /** A source with nothing parsed: could not be read, showed lines this code does not know, or nothing. */
        private fun shown(r: Reading?) =
            when {
                r == null -> "unreadable"
                r.other.isNotEmpty() -> "unparsed"
                else -> "none"
            }

        private fun all(r: Reading?) =
            when {
                r == null || r.found.isEmpty() && r.other.isEmpty() -> shown(r)
                r.found.isEmpty() -> "unparsed: ${r.other.joinToString(" | ")}"
                else -> r.found.joinToString(" | ")
            }
    }

    /** Milliseconds from the last call's end ([endedAtMs], 0 for none) to [nowMs], or null when the end is not recent. */
    fun sinceCallEnd(
        nowMs: Long,
        endedAtMs: Long,
    ): Long? = (nowMs - endedAtMs).takeIf { endedAtMs > 0 && it in 0..AFTER_CALL_MS }

    // One entry of the power manager's wake lock log ("dumpsys power", Wake Lock Log):
    // "  12-19 20:25:43.058 - 1000 - ACQ WindowManager (screen-bright,on-after-release)"
    private val ENTRY = Regex("""^\s*(\d\d-\d\d \d\d:\d\d:\d\d\.\d{3}) - (\d+) - ACQ (.+?) \(([^)]*)\)\s*$""")

    /**
     * The screen wake locks (every level but partial) taken at or after [since], a time in the log's own
     * "MM-dd HH:mm:ss.SSS" form, as "uid <uid> <tag> (<flags>)".
     */
    fun wakeLocks(
        dump: String,
        since: String,
    ): List<String> =
        dump.lines().mapNotNull { line ->
            val (time, uid, tag, flags) = ENTRY.find(line)?.destructured ?: return@mapNotNull null
            if (time < since || flags.startsWith("partial")) null else "uid $uid $tag ($flags)"
        }

    /**
     * One time the display is on in box mode. The display listener hears it turn on at once; the SCREEN_ON broadcast is
     * ordered and reached the host 1.1 s later after a call (19 Dec 2026), when the display could already be off again.
     * The first of the two puts the display back to sleep, while the phone is awake; the other then does nothing.
     * [off] ends the time and says how long it lasted from the first. Any thread.
     */
    class Period {
        private var onAtMs = 0L

        /** True when the display goes back to sleep now: the phone is [awake] and this time was not handled yet. */
        @Synchronized
        fun on(
            nowMs: Long,
            awake: Boolean,
        ): Boolean {
            if (!awake || onAtMs != 0L) return false
            onAtMs = nowMs
            return true
        }

        /** The display is off: how long it was on since [on] handled it, or null when [on] handled none. */
        @Synchronized
        fun off(nowMs: Long): Long? {
            val at = onAtMs
            onAtMs = 0L
            return if (at == 0L) null else nowMs - at
        }
    }
}
