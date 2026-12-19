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

    // The power manager's log on the host after a restart (19 Dec 2026), as "logcat -b system -s PowerManagerService:I"
    // printed it: a charge wake at 23:53:33.167
    private val pms =
        """
        --------- beginning of system
        12-19 23:53:32.224  1318  1366 I PowerManagerService: Going to sleep due to timeout (uid 1000)...
        12-19 23:53:32.726  1318  1366 I PowerManagerService: Sleeping (uid 1000)...
        12-19 23:53:33.167  1318  4018 I PowerManagerService: Waking up from Asleep (uid=1000, reason=WAKE_REASON_UNKNOWN, details=com.android.systemui:RAPID_CHARGE)...
        12-19 23:53:33.426  1318  1366 W PowerManagerService: Screen on took 261 ms
        12-19 23:53:38.653  1318  1453 I PowerManagerService: Going to sleep due to sleep_button (uid 1000)...
        """.trimIndent()

    @Test fun thePowerManagersWakeInTheWindowIsFoundWithWhatWokeIt() {
        // A display-on at 23:53:33.300 reads from 3 s before it
        assertEquals(
            ScreenWakeCore.Reading(listOf("uid=1000, reason=WAKE_REASON_UNKNOWN, details=com.android.systemui:RAPID_CHARGE")),
            ScreenWakeCore.wakeUps(pms, since = "12-19 23:53:30.300"),
        )
    }

    @Test fun withNoWakeInTheWindowItsOtherLinesArriveRaw() {
        // The charge wake is older than this window; the lines after it are what the server gets to read
        val r = ScreenWakeCore.wakeUps(pms, since = "12-19 23:53:33.200")
        assertEquals(emptyList<String>(), r.found)
        assertEquals(
            listOf(
                "12-19 23:53:33.426  1318  1366 W PowerManagerService: Screen on took 261 ms",
                "12-19 23:53:38.653  1318  1453 I PowerManagerService: Going to sleep due to sleep_button (uid 1000)...",
            ),
            r.other,
        )
    }

    @Test fun aWakeWordedUnlikeThisPhonesArrivesRaw() {
        // Another Android version or maker may word its wake differently: it still reaches the server
        val log = "12-20 10:00:05.200  1318  4018 I PowerManagerService: Woke up (reason=SOMETHING_NEW)"
        assertEquals(ScreenWakeCore.Reading(emptyList(), listOf(log)), ScreenWakeCore.wakeUps(log, since = "12-20 10:00:05.000"))
    }

    @Test fun rawLinesAreCappedInNumberAndLength() {
        val flood = (1..9).joinToString("\n") { "12-20 10:00:0$it.000  1  2 I PowerManagerService: " + "y".repeat(300) }
        val r = ScreenWakeCore.wakeUps(flood, since = "12-20 10:00:00.000")
        assertEquals(ScreenWakeCore.LINES_MAX, r.other.size)
        assertTrue(r.other.all { it.length == ScreenWakeCore.LINE_MAX })
    }

    // "dumpsys appops --op TURN_ON_SCREEN" on the host (19 Dec 2026)
    private val appops =
        """
        Current AppOps Service state:
          Settings:
            top_state_settle_time=+5s0ms

          Uid 1000:
            state=pers
            Package android:
              TURN_ON_SCREEN (allow):
                null=[
                  Access: [pers-s] 2026-12-19 22:59:53.713 (-1h6m11s776ms)
                ]
            Package com.android.server.telecom:
              TURN_ON_SCREEN (allow):
                null=[
                  Access: [pers-s] 2026-12-19 21:30:23.203 (-2h35m42s286ms)
                ]
            Package com.android.systemui:
              TURN_ON_SCREEN (allow):
                null=[
                  Access: [pers-s] 2026-12-19 23:53:33.169 (-12m32s320ms)
                ]
          Uid 1001:
            state=pers
            Package com.android.stk:
              TURN_ON_SCREEN (allow):
                null=[
                  Access: [pers-s] 2026-11-26 16:40:28.719 (-23d7h25m36s770ms)
                ]
        """.trimIndent()

    @Test fun theAppsThatTurnedTheScreenOnInTheWindowComeLatestFirst() {
        assertEquals(
            ScreenWakeCore.Reading(listOf("com.android.systemui", "android", "com.android.server.telecom")),
            ScreenWakeCore.screenOnApps(appops, since = "2026-12-19 21:30:00.000"),
        )
        // The charge wake's display-on: only the app that woke it is in its window
        assertEquals(
            ScreenWakeCore.Reading(listOf("com.android.systemui")),
            ScreenWakeCore.screenOnApps(appops, since = "2026-12-19 23:53:30.300"),
        )
        // Every app before the window: none, and no raw lines either, because the dump named its apps
        assertEquals(ScreenWakeCore.Reading(emptyList()), ScreenWakeCore.screenOnApps(appops, since = "2026-12-20 00:00:00.000"))
    }

    @Test fun anAppopsDumpThatNamesNoAppArrivesRaw() {
        // A layout this code does not know: an access with no app before it is no app either
        val dump = "Current AppOps Service state:\n  Settings:\n\n  Access: [top-s] 2026-12-20 10:00:00.000\n"
        assertEquals(
            ScreenWakeCore.Reading(
                emptyList(),
                listOf("Current AppOps Service state:", "Settings:", "Access: [top-s] 2026-12-20 10:00:00.000"),
            ),
            ScreenWakeCore.screenOnApps(dump, since = "2026-12-20 09:59:57.000"),
        )
    }

    private fun reading(vararg found: String) = ScreenWakeCore.Reading(found.toList())

    @Test fun theCauseNamesTheGuardTheLatestAppAndTheLatestWakeWithoutItsUid() {
        // The end of the 21:30 call of 19 Dec 2026, before the guard: Telecom woke the screen
        val telecom =
            ScreenWakeCore.Waker(
                wakeUps = reading("uid=1000, reason=WAKE_REASON_UNKNOWN, details=wakeUp"),
                apps = reading("com.android.server.telecom", "android"),
                locks = reading(),
                guard = false,
            )
        assertEquals("guard off; app com.android.server.telecom; wake reason=WAKE_REASON_UNKNOWN, details=wakeUp", telecom.cause())
        // An app's uid differs from phone to phone; two wakes in the window: the latest is the cause
        val two =
            ScreenWakeCore.Waker(
                wakeUps = reading("uid=1000, reason=A, details=first", "uid=10234, reason=B, details=second"),
                apps = reading("com.example.dialer"),
                locks = reading(),
                guard = true,
            )
        assertEquals("guard on; app com.example.dialer; wake reason=B, details=second", two.cause())
    }

    @Test fun aSourceThatShowedNothingOrCouldNotBeReadIsNamedInTheCause() {
        val unread = ScreenWakeCore.Waker(ScreenWakeCore.Reading(emptyList(), listOf("raw")), apps = null, locks = reading(), guard = true)
        assertEquals("guard on; app unreadable; wake unparsed", unread.cause())
        assertEquals("guard on; app none; wake none", ScreenWakeCore.Waker(reading(), reading(), reading(), guard = true).cause())
    }

    @Test fun aChargeWakeRightAfterACallEndHasACauseOfItsOwn() {
        // Charging that starts within 10 s of a call's end is reported once too, apart from a call-end cause
        val charge =
            ScreenWakeCore.Waker(
                wakeUps = reading("uid=1000, reason=WAKE_REASON_UNKNOWN, details=com.android.systemui:RAPID_CHARGE"),
                apps = reading("com.android.systemui"),
                locks = reading("uid 1000 wireless_charge (screen-bright)"),
                guard = true,
            )
        assertEquals(
            "guard on; app com.android.systemui; wake reason=WAKE_REASON_UNKNOWN, details=com.android.systemui:RAPID_CHARGE",
            charge.cause(),
        )
    }

    @Test fun anOversizedCauseIsCut() {
        val w = ScreenWakeCore.Waker(reading("uid=1, details=" + "x".repeat(500)), reading("a"), reading(), guard = false)
        assertEquals(ScreenWakeCore.LINE_MAX, w.cause().length)
    }
}
