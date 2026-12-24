// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import android.telephony.ServiceState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source: a line without mobile service showed full signal bars on the phones, and the system's "No service" text in
 * place of the carrier's name (host log, 24 Dec 2026: "No service", signal 4). Emergency calls only counts as no service.
 */
class LineServiceCoreTest {
    @Test fun `a line registered for calls or for data has service`() {
        assertTrue(LineServiceCore.inService(ServiceState.STATE_IN_SERVICE, false))
        assertTrue(LineServiceCore.inService(ServiceState.STATE_OUT_OF_SERVICE, true))
    }

    @Test fun `a line registered for neither has no service`() {
        assertFalse(LineServiceCore.inService(ServiceState.STATE_OUT_OF_SERVICE, false))
        assertFalse(LineServiceCore.inService(ServiceState.STATE_POWER_OFF, false))
    }

    @Test fun `emergency calls only is no service`() {
        assertFalse(LineServiceCore.inService(ServiceState.STATE_EMERGENCY_ONLY, false))
    }

    @Test fun `a state that cannot be read counts as service`() {
        assertTrue(LineServiceCore.inService(null, null))
    }

    @Test fun `a line without service shows no bars and no name`() {
        val line = SimLine(slot = 0, carrier = "No service", enabled = true, signal = 4, inService = false)
        val shown = LineServiceCore.shown(line)
        assertEquals(0 to "", shown.signal to shown.carrier)
        assertEquals(listOf(0), StateCore.bars(listOf(shown)))
    }

    @Test fun `a line with service keeps its bars and its name`() {
        val line = SimLine(slot = 0, carrier = "Turkcell", enabled = true, signal = 3)
        assertEquals(line, LineServiceCore.shown(line))
    }

    @Test fun `the state says whether a switched-on line has service`() {
        val served = StateCore.line(SimLine(slot = 0, enabled = true))
        assertTrue(served.hasInService() && served.inService)
        val lost = StateCore.line(SimLine(slot = 0, enabled = true, inService = false))
        assertTrue(lost.hasInService() && !lost.inService)
    }

    @Test fun `the state says nothing about the service of a line that is off`() {
        assertFalse(StateCore.line(SimLine(slot = 0, enabled = false)).hasInService())
    }
}
