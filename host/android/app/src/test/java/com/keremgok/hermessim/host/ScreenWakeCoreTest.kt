package com.keremgok.hermessim.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
