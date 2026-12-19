package com.keremgok.hermessim.host

/**
 * What box mode logs when the display turns on: how long after the end of a call it did, and which screen wake locks
 * the power manager took just before. The display turns on when a call ends and when charging stops or starts, and box
 * mode then puts it back to sleep; these lines measure that flash. A wake that takes no lock lists none. The rules are
 * here so they are tested on the JVM.
 */
object ScreenWakeCore {
    /** A display that turns on this long after a call ended counts as woken by that end. */
    const val AFTER_CALL_MS = 10_000L

    /** How far before the display turned on the wake lock log is read. */
    const val LOCK_WINDOW_MS = 3_000L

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
