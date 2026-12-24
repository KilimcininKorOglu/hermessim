package com.keremgok.hermessim.host

import com.keremgok.hermessim.wire.NoticeKind
import com.keremgok.hermessim.wire.Packet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Required behaviour: protocol/README.md "Alive push" (15 minutes, an unreachable notice, the shared collapse name). */
class AliveCoreTest {
    @Test
    fun `the ready push is an unreachable notice stamped with the request time`() {
        val event = Packet.parseFrom(AliveCore.packet(1_700_000_000_000L)).event
        assertEquals(NoticeKind.NOTICE_KIND_UNREACHABLE, event.notice.kind)
        assertEquals(1_700_000_000_000L, event.notice.atMs)
        assertFalse(event.notice.hasLine())
    }

    @Test
    fun `the host says it is on every 15 minutes`() = assertEquals(15 * 60 * 1000L, AliveCore.EVERY_MS)

    @Test
    fun `the push replaces the phone's own unreachable notification`() = assertEquals("notice-unreachable", AliveCore.COLLAPSE_NAME)
}

/**
 * Required behaviour (the owner, 24 Dec 2026): a host without internet does not try the alive request, and sends it
 * once a network is back. In five days the host tried 16 times with both SIMs out of service; each try only failed.
 */
class AliveGateTest {
    private val minute = 60_000L

    @Test
    fun `a host with internet sends at every alarm`() {
        val gate = AliveGate()
        assertTrue(gate.due(online = true, nowMs = 0))
        assertTrue(gate.due(online = true, nowMs = 15 * minute))
    }

    @Test
    fun `a host without internet does not try, and sends once when a network is back`() {
        val gate = AliveGate()
        assertFalse(gate.due(online = false, nowMs = 0))
        assertTrue(gate.back(nowMs = 4 * minute))
        assertFalse(gate.back(nowMs = 5 * minute)) // sent: nothing is owed until the next alarm
    }

    @Test
    fun `a network that comes back with nothing owed sends nothing`() {
        val gate = AliveGate()
        assertTrue(gate.due(online = true, nowMs = 0))
        assertFalse(gate.back(nowMs = 10 * minute))
    }

    @Test
    fun `a request that got no answer is owed, but is not tried again within a minute`() {
        val gate = AliveGate()
        assertTrue(gate.due(online = true, nowMs = 0))
        gate.failed()
        assertFalse(gate.back(nowMs = 20_000))
        assertTrue(gate.back(nowMs = minute))
        assertFalse(gate.back(nowMs = 3 * minute))
    }

    @Test
    fun `an alarm that sends settles what was owed`() {
        val gate = AliveGate()
        assertFalse(gate.due(online = false, nowMs = 0))
        assertTrue(gate.due(online = true, nowMs = 15 * minute))
        assertFalse(gate.back(nowMs = 17 * minute))
    }
}
