package com.keremgok.hermessim.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Box mode's record of a display that turns on after a call ends (the flash the owner sees on the host). */
class ScreenWakeCoreTest {
    @Test fun aDisplayOnWithinTenSecondsOfACallEndCountsAsWokenByIt() {
        // Measured on the host: the call ended 408 ms before the display turned on
        assertEquals(408L, ScreenWakeCore.sinceCallEnd(nowMs = 100_408, endedAtMs = 100_000))
        assertEquals(10_000L, ScreenWakeCore.sinceCallEnd(nowMs = 110_000, endedAtMs = 100_000))
    }

    @Test fun anOldOrMissingCallEndDoesNotCount() {
        assertNull(ScreenWakeCore.sinceCallEnd(nowMs = 110_001, endedAtMs = 100_000))
        // No call ended since the host started
        assertNull(ScreenWakeCore.sinceCallEnd(nowMs = 5_000, endedAtMs = 0))
        // An end stamped after "now" (another clock) is not a cause
        assertNull(ScreenWakeCore.sinceCallEnd(nowMs = 99_000, endedAtMs = 100_000))
    }

    // Lines in the form the host's "dumpsys power" Wake Lock Log prints them (read from the device)
    private val dump =
        """
        Wake Lock Log
          12-19 18:58:17.100 - 1000 - ACQ OldScreenLock (screen-bright)
          12-19 18:58:17.540 - 1000 - ACQ wireless_charge (screen-bright)
          12-19 18:58:20.230 - 1001 - ACQ *telephony-radio* (partial)
          12-19 18:58:20.231 - 1000 - ACQ InCallWakeLock (full,acq-causes-wakeup)
          12-19 18:58:20.233 - 1000 - REL InCallWakeLock
          12-19 18:58:20.300 - 10194 - ACQ wake:com.example/.Service - 913 (partial)
          12-19 18:58:20.512 - 1000 - ACQ WindowManager (screen-bright,on-after-release)
        """.trimIndent()

    @Test fun theScreenWakeLocksSinceTheWindowStartAreListedWithTheirOwner() {
        assertEquals(
            listOf(
                // An entry at the window's first millisecond is inside it
                "uid 1000 wireless_charge (screen-bright)",
                "uid 1000 InCallWakeLock (full,acq-causes-wakeup)",
                "uid 1000 WindowManager (screen-bright,on-after-release)",
            ),
            ScreenWakeCore.wakeLocks(dump, since = "12-19 18:58:17.540"),
        )
    }

    @Test fun partialLocksReleasesAndEntriesBeforeTheWindowAreLeftOut() {
        // A partial lock keeps the CPU awake, not the screen; a release names no level
        val cpuOnly =
            """
              12-19 18:58:20.230 - 1001 - ACQ *telephony-radio* (partial)
              12-19 18:58:20.233 - 1000 - REL InCallWakeLock
            """.trimIndent()
        assertEquals(emptyList<String>(), ScreenWakeCore.wakeLocks(cpuOnly, since = "12-19 18:58:20.000"))
        // Every screen lock before the window
        assertEquals(emptyList<String>(), ScreenWakeCore.wakeLocks(dump, since = "12-19 18:58:20.513"))
        assertEquals(emptyList<String>(), ScreenWakeCore.wakeLocks("garbage\n - 1000 - ACQ\n", since = "01-01 00:00:00.000"))
    }

    // The call end of 19 Dec 2026 as the host measured it (ms): the display turned on at 23.275 of 21:30, and the
    // ordered SCREEN_ON broadcast reached the host at 24.364
    @Test fun theFirstOfTheDisplayListenerAndTheLateBroadcastPutsTheDisplayToSleep() {
        val p = ScreenWakeCore.Period()
        assertTrue(p.on(nowMs = 23_275, awake = true))
        // The broadcast while the display is still on its way off: no second sleep
        assertFalse(p.on(nowMs = 24_364, awake = true))
    }

    @Test fun aBroadcastThatComesAfterTheDisplayWentOffAgainDoesNothing() {
        val p = ScreenWakeCore.Period()
        assertTrue(p.on(nowMs = 23_275, awake = true))
        assertEquals(255L, p.off(nowMs = 23_530))
        // The phone is asleep again when the late broadcast arrives
        assertFalse(p.on(nowMs = 24_364, awake = false))
    }

    @Test fun eachTimeTheDisplayTurnsOnIsHandledOnce() {
        val p = ScreenWakeCore.Period()
        // Off with nothing handled (box mode was paused when it turned on)
        assertNull(p.off(nowMs = 1_000))
        assertTrue(p.on(nowMs = 2_000, awake = true))
        assertEquals(500L, p.off(nowMs = 2_500))
        // The SCREEN_OFF broadcast after the listener's off
        assertNull(p.off(nowMs = 2_600))
        // The next time it turns on
        assertTrue(p.on(nowMs = 9_000, awake = true))
    }
}
