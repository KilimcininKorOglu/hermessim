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
}
