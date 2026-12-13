package com.keremgok.hermessim.host

import com.keremgok.hermessim.wire.CallVerb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The rules for ending a call the phone dialled before it heard of it (CallControl, call 0, END, 16-byte ref). */
class CancelDialCoreTest {
    private val ref = "a".repeat(32) // 16 bytes in hex

    @Test fun onlyCallZeroEndAndASixteenByteRefIsACancel() {
        assertTrue(CancelDialCore.isCancel(0, CallVerb.CALL_VERB_END, 16))
        // A real call id is an ordinary control, not a cancel
        assertFalse(CancelDialCore.isCancel(7, CallVerb.CALL_VERB_END, 16))
        // Any other verb with no call id is not a cancel
        assertFalse(CancelDialCore.isCancel(0, CallVerb.CALL_VERB_ANSWER, 16))
        assertFalse(CancelDialCore.isCancel(0, CallVerb.CALL_VERB_HOLD, 16))
        // A ref of the wrong length is not a cancel
        assertFalse(CancelDialCore.isCancel(0, CallVerb.CALL_VERB_END, 0))
        assertFalse(CancelDialCore.isCancel(0, CallVerb.CALL_VERB_END, 15))
        assertFalse(CancelDialCore.isCancel(0, CallVerb.CALL_VERB_END, 17))
    }

    @Test fun aLiveRefEndsNowOtherwiseThePendingRefIsRemembered() {
        assertEquals(CancelDialCore.Outcome.END_NOW, CancelDialCore.decide(ref, liveRef = true, pendingRef = ref))
        assertEquals(CancelDialCore.Outcome.REMEMBER, CancelDialCore.decide(ref, liveRef = false, pendingRef = ref))
        // A dial for another ref is in flight: this ref is unknown
        assertEquals(CancelDialCore.Outcome.NO_SUCH_CALL, CancelDialCore.decide(ref, liveRef = false, pendingRef = "bb"))
        assertEquals(CancelDialCore.Outcome.NO_SUCH_CALL, CancelDialCore.decide(ref, liveRef = false, pendingRef = null))
    }

    @Test fun aCancelledRefIsKeptForSixtySecondsThenDropped() {
        val cancelled = mapOf(ref to 1_000L)
        assertEquals(cancelled, CancelDialCore.kept(cancelled, now = 1_000L + CancelDialCore.KEEP_MS))
        assertTrue(CancelDialCore.kept(cancelled, now = 1_001L + CancelDialCore.KEEP_MS).isEmpty())
    }

    @Test fun aCallEndsOnAppearOnlyWhenItsRefWasCancelled() {
        assertTrue(CancelDialCore.endOnAppear(ref, setOf(ref)))
        assertFalse(CancelDialCore.endOnAppear(ref, emptySet()))
        assertFalse(CancelDialCore.endOnAppear(ref, setOf("bb")))
    }
}
