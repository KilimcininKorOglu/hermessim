// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The call volume is raised once per held call and given back exactly as it was. */
class CallVolumeCoreTest {
    @Test fun aProfileThatWantsItRaisesTheVolumeToTheTop() {
        assertEquals(7, CallVolumeCore.raiseTo(wanted = true, held = -1, top = 7))
    }

    @Test fun aProfileThatDoesNotWantItLeavesTheVolumeAlone() {
        assertNull(CallVolumeCore.raiseTo(wanted = false, held = -1, top = 7))
    }

    @Test fun aSecondStartInTheSameCallDoesNotHoldTheRaisedVolumeAsTheOldOne() {
        // The voice session can change inside one call: the volume held from the first start must stay the one given back
        assertNull(CallVolumeCore.raiseTo(wanted = true, held = 3, top = 7))
    }

    @Test fun theHeldVolumeIsGivenBackIncludingTheLowestOne() {
        assertEquals(3, CallVolumeCore.giveBack(3))
        assertEquals(0, CallVolumeCore.giveBack(0))
    }

    @Test fun withNothingHeldNothingIsGivenBack() {
        assertNull(CallVolumeCore.giveBack(-1))
    }
}
