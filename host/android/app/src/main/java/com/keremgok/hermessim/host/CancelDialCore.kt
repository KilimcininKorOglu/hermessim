package com.keremgok.hermessim.host

import com.keremgok.hermessim.wire.CallVerb

/**
 * The rules for ending a call the phone dialled before it ever heard of it. A phone that taps call and hangs up at
 * once used to have its hang-up reach the host only after dialling had begun, so the other side saw a call from
 * someone already gone. The phone now sends a CallControl with call 0, verb END and the dial's 16-byte client_ref;
 * these rules decide what the host does. The telecom state lives in CallRegistry, the rules here, so they are tested
 * on the JVM.
 */
object CancelDialCore {
    /** A cancelled ref is kept this long, in case the call it names appears a moment later. */
    const val KEEP_MS = 60_000L

    enum class Outcome { END_NOW, REMEMBER, NO_SUCH_CALL }

    /** A CallControl cancels a not-yet-known dial when it carries no call id, verb END, and a 16-byte ref. */
    fun isCancel(call: Long, verb: CallVerb, refBytes: Int): Boolean =
        call == 0L && verb == CallVerb.CALL_VERB_END && refBytes == 16

    /** The refs cancelled no longer ago than [KEEP_MS], at [now]; the rest have expired. */
    fun kept(
        cancelled: Map<String, Long>,
        now: Long,
    ): Map<String, Long> = cancelled.filterValues { now - it <= KEEP_MS }

    /**
     * [liveRef]: a call with this ref exists now. [pendingRef]: the ref of the dial the host is still placing.
     * END_NOW ends the live call; REMEMBER keeps the ref to end the call the moment it appears.
     */
    fun decide(
        ref: String,
        liveRef: Boolean,
        pendingRef: String?,
    ): Outcome =
        when {
            liveRef -> Outcome.END_NOW
            pendingRef == ref -> Outcome.REMEMBER
            else -> Outcome.NO_SUCH_CALL
        }

    /** A call just appeared with [ref]: end it at once when its dial was cancelled. */
    fun endOnAppear(
        ref: String,
        cancelled: Set<String>,
    ): Boolean = ref in cancelled
}
