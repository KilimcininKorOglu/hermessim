package com.keremgok.hermessim.host

import com.keremgok.hermessim.host.HotspotWatchCore.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The hotspot check: which step a failed check or a device's report takes, by whether the data SIM has service and
 * whether the host itself reaches the internet; what waits for a call; and when the next check comes.
 */
class HotspotWatchCoreTest {
    private var clock = 1_000_000L
    private val core = HotspotWatchCore { clock }

    private fun failed(
        inService: Boolean = true,
        inCall: Boolean = false,
        startedAt: Long = clock,
    ) = core.checked(ok = false, inService = inService, limit = 3, inCall = inCall, startedAt = startedAt)

    private fun answered() = core.checked(ok = true, inService = true, limit = 3, inCall = false, startedAt = clock)

    @Test fun `with service three failed checks in a row turn mobile data off and on, two do not`() {
        assertEquals(listOf(Step.NONE, Step.NONE, Step.TOGGLE_DATA), List(3) { failed() })
    }

    // 16 and 17 Dec 2026: the data SIM lost service, and restarting the hotspot or mobile data did nothing.
    @Test fun `without service no step runs however long it lasts, and the log hears it once`() {
        assertEquals(listOf(Step.NO_SERVICE, Step.NONE, Step.NONE, Step.NONE, Step.NONE), List(5) { failed(inService = false) })
    }

    @Test fun `once service is back the failures count from zero`() {
        repeat(2) { failed() }
        failed(inService = false)
        assertEquals(listOf(Step.NONE, Step.NONE, Step.TOGGLE_DATA), List(3) { failed() })
    }

    @Test fun `an answered check clears the count`() {
        repeat(2) { failed() }
        assertEquals(Step.NONE, answered())
        assertEquals(listOf(Step.NONE, Step.NONE, Step.TOGGLE_DATA), List(3) { failed() })
    }

    @Test fun `a device's report restarts the hotspot when the host itself reaches the internet`() {
        assertEquals(Step.RESTART_HOTSPOT, core.reported(hostOk = true, inService = true, inCall = false, startedAt = clock))
    }

    @Test fun `a device's report turns mobile data off and on when the host fails too`() {
        assertEquals(Step.TOGGLE_DATA, core.reported(hostOk = false, inService = true, inCall = false, startedAt = clock))
    }

    @Test fun `a device's report changes nothing while the data SIM has no service`() {
        assertEquals(Step.NO_SERVICE, core.reported(hostOk = false, inService = false, inCall = false, startedAt = clock))
        assertEquals(Step.NONE, core.reported(hostOk = false, inService = false, inCall = false, startedAt = clock))
    }

    @Test fun `a second step within two minutes of the last is dropped`() {
        assertEquals(Step.RESTART_HOTSPOT, core.reported(hostOk = true, inService = true, inCall = false, startedAt = clock))
        clock += HotspotWatchCore.QUIET_MS - 1
        assertEquals(Step.NONE, core.reported(hostOk = false, inService = true, inCall = false, startedAt = clock))
        clock += 1
        assertEquals(Step.TOGGLE_DATA, core.reported(hostOk = false, inService = true, inCall = false, startedAt = clock))
    }

    @Test fun `a ping that started before the last step neither steps nor counts`() {
        val before = clock
        clock += 5_000
        assertEquals(Step.TOGGLE_DATA, core.reported(hostOk = false, inService = true, inCall = false, startedAt = clock))
        clock += HotspotWatchCore.QUIET_MS
        assertEquals(Step.NONE, failed(startedAt = before))
        assertEquals(0, core.misses)
    }

    @Test fun `during a call the step waits, and a fresh check after it decides`() {
        repeat(2) { failed() }
        assertEquals(Step.WAIT, failed(inCall = true))
        assertEquals(Step.TOGGLE_DATA, core.afterCall(ok = false, inService = true, startedAt = clock))
        assertEquals(Step.NONE, core.afterCall(ok = false, inService = true, startedAt = clock))
    }

    @Test fun `a step that waited for a call is dropped when the internet came back meanwhile`() {
        repeat(2) { failed() }
        failed(inCall = true)
        assertEquals(Step.NONE, core.afterCall(ok = true, inService = true, startedAt = clock))
        assertEquals(0, core.misses)
    }

    @Test fun `a step that waited for a call is dropped when the data SIM lost service meanwhile`() {
        repeat(2) { failed() }
        failed(inCall = true)
        assertEquals(Step.NO_SERVICE, core.afterCall(ok = false, inService = false, startedAt = clock))
    }

    @Test fun `a hotspot restart that waited for a call runs while the host still reaches the internet`() {
        assertEquals(Step.WAIT, core.reported(hostOk = true, inService = true, inCall = true, startedAt = clock))
        assertEquals(Step.RESTART_HOTSPOT, core.afterCall(ok = true, inService = true, startedAt = clock))
    }

    @Test fun `a hotspot restart that waited for a call turns into a data toggle when the host fails too`() {
        assertEquals(Step.WAIT, core.reported(hostOk = true, inService = true, inCall = true, startedAt = clock))
        assertEquals(Step.TOGGLE_DATA, core.afterCall(ok = false, inService = true, startedAt = clock))
    }

    @Test fun `after a failed check the next one comes within a minute, otherwise at the set interval`() {
        assertEquals(300_000L, core.nextCheckMs(300))
        failed()
        assertEquals(60_000L, core.nextCheckMs(300))
        failed(inService = false)
        assertEquals(60_000L, core.nextCheckMs(300))
        answered()
        assertEquals(300_000L, core.nextCheckMs(300))
        failed()
        assertEquals(60_000L, core.nextCheckMs(60))
    }

    @Test fun `the default check is on and pings every 5 minutes, 3 misses in a row`() {
        with(WatchSettings.DEFAULT) { assertEquals(listOf(true, 300, "1.1.1.1", 3), listOf(on, everyS, address, misses)) }
        assertTrue(WatchSettings.valid(WatchSettings.DEFAULT))
    }

    @Test fun `the settings are taken only within their ranges`() {
        val d = WatchSettings.DEFAULT
        val taken =
            listOf(
                d
                    .toBuilder()
                    .setEveryS(60)
                    .setMisses(1)
                    .setAddress("dns.google"),
                d.toBuilder().setEveryS(3600).setMisses(10),
            )
        val refused =
            listOf(
                d.toBuilder().setEveryS(59),
                d.toBuilder().setEveryS(3601),
                d.toBuilder().setMisses(0),
                d.toBuilder().setMisses(11),
                d.toBuilder().setAddress(""),
                d.toBuilder().setAddress("a b"),
                d.toBuilder().setAddress(" 1.1.1.1"),
                d.toBuilder().setAddress("x".repeat(254)),
                d.toBuilder().setAddress("-bad.example"),
            )
        assertEquals(listOf(true, true), taken.map { WatchSettings.valid(it.build()) })
        assertTrue(refused.none { WatchSettings.valid(it.build()) })
    }
}
