// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import android.telecom.Call
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** When the host's outputs stay silent after a call, and what the daemon's CALL_END reply is taken to say. */
class NoCallLeftTest {
    @Test fun onlyCallsThatAreOverOrBeingHungUpLeaveTheOutputsToTheTone() {
        assertTrue(CallCore.noCallLeft(emptyList()))
        assertTrue(CallCore.noCallLeft(listOf(Call.STATE_DISCONNECTED, Call.STATE_DISCONNECTING)))
    }

    @Test fun anyOtherCallNeedsThePhonesOutputsAsTheyAre() {
        for (state in listOf(Call.STATE_RINGING, Call.STATE_DIALING, Call.STATE_ACTIVE, Call.STATE_HOLDING, Call.STATE_NEW)) {
            assertFalse("state $state", CallCore.noCallLeft(listOf(Call.STATE_DISCONNECTED, state)))
        }
    }

    @Test fun theDaemonsCountOfHeldControlsIsReadFromAnOkReplyOnly() {
        assertEquals(5, QuietAfterCall.kept("OK quiet=5"))
        assertEquals(0, QuietAfterCall.kept("OK quiet=0"))
        assertEquals(0, QuietAfterCall.kept("OK"))
        assertEquals(0, QuietAfterCall.kept(null))
        assertEquals(0, QuietAfterCall.kept("ERR quiet=5"))
        assertEquals(0, QuietAfterCall.kept("OK quiet=abc"))
        assertEquals(0, QuietAfterCall.kept("OK quiet=-3"))
        assertEquals(0, QuietAfterCall.kept("OK quiet=99999999999999999999"))
        assertEquals(0, QuietAfterCall.kept("OK quiet=5x"))
    }
}
