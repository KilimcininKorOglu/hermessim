package com.keremgok.hermessim.host

import java.util.concurrent.Executor
import java.util.concurrent.FutureTask

/**
 * The end-of-call check's look at the Bluetooth stack ([RadioLook.look], a root command of up to three seconds) on a
 * thread of its own ([looks]). It ran on the daemon executor, and every request queued behind it waited: box mode's
 * SCREEN_OFF went out 1.24 s after a call ended, with the display on all that time (19 Dec 2026). The check itself
 * still runs on the daemon executor ([back]) once the look is in. A call that starts before then runs the waiting check
 * first ([finish]), so the check reads the ended call's numbers before the new call resets them, and the look still
 * never runs into a call. Daemon executor only, apart from the look. Pure (CallEndLookTest).
 */
class CallEndLook<L>(
    private val looks: Executor,
    private val back: Executor,
) {
    private var waiting: Pair<FutureTask<L>, (L?) -> Unit>? = null

    /** A call ended: [look] runs on [looks], then [check] gets its answer on [back]. */
    fun ended(
        look: () -> L,
        check: (L?) -> Unit,
    ) {
        val task = FutureTask(look)
        val entry = task to check
        waiting = entry
        looks.execute(task)
        looks.execute { back.execute { if (waiting === entry) finish() } }
    }

    /** Runs the waiting check now, after its look (waiting for it); nothing when no check waits. */
    fun finish() {
        val (task, check) = waiting ?: return
        waiting = null
        check(runCatching { task.get() }.getOrNull())
    }
}
