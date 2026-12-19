// HermesSIM host. Copyright (C) 2026 Kerem Gök. GPL-3.0-or-later.
package com.keremgok.hermessim.host

/**
 * How often the host advertises (BleLink). A phone finds its host fastest at the short interval (~100 ms), which
 * matters right after a link drops and while the host waits to be paired. Once no phone has been linked for
 * [SLOW_AFTER_MS], the phone is away and the host advertises at the medium interval (~250 ms) to spend less battery.
 * Pure (AdvertPaceTest).
 */
object AdvertPace {
    const val SLOW_AFTER_MS = 120_000L

    /** [msSincePhoneDown] counts from the last phone link's end, or from the host's start when none came yet. */
    fun slow(
        pairable: Boolean,
        phoneLinked: Boolean,
        msSincePhoneDown: Long,
    ): Boolean = !pairable && !phoneLinked && msSincePhoneDown >= SLOW_AFTER_MS

    /** How long until [slow] can turn true: 0 when it already can. */
    fun waitMs(msSincePhoneDown: Long): Long = (SLOW_AFTER_MS - msSincePhoneDown).coerceAtLeast(0)

    /** The status Android gives a set it can't turn on again right after a link ends. */
    const val STILL_BUSY = 18

    /** The same set is tried this many times at most before a new one takes its place. */
    const val ENABLE_TRIES = 5

    /**
     * After the [tries]th failed turn-on of the running set with [status]: how long until the same set is tried again,
     * or null to replace it (a new address) at once. Status 18 never cleared on the same set (27 of 27 link ends on 16
     * to 18 Dec 2026), and the 4 s of tries left the paired phone without a host to find.
     */
    fun enableAgainMs(
        status: Int,
        tries: Int,
    ): Long? = if (status == STILL_BUSY || tries >= ENABLE_TRIES) null else 400L * tries
}
