// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import com.keremgok.hermessim.host.CallAudioCheck.Bridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** When a call reports itself as poor (CallAudioCheck.judge), from the daemon's AUDIO? totals and the bridge's numbers. */
class CallAudioCheckTest {
    private fun d(
        sent: Long = 3000,
        noclient: Long = 20,
        txdrop: Long = 0,
        plc: Long = 0,
        starved: Long = 0,
        live: Long = 2950,
    ) = mapOf("sent" to sent, "noclient" to noclient, "txdrop" to txdrop, "plc" to plc, "starved" to starved, "live" to live)

    /** The capture's totals: [cap] frames read in [capms], [caperr] failed reads (10 ms a frame at real time). */
    private fun c(
        cap: Long,
        capms: Long = cap * 10,
        caperr: Long = 0,
    ) = mapOf("cap" to cap, "capms" to capms, "caperr" to caperr)

    private fun b(
        dropped: Long = 0,
        stalls: Long = 0,
        out: Long = 2980,
    ) = Bridge(
        1,
        2980,
        out,
        out,
        dropped,
        if (stalls >
            0
        ) {
            1500
        } else {
            40
        },
        stalls,
    )

    @Test fun writesCountTheirBytesAndTheTimeTheyWaitedForTheLink() {
        CallAudioCheck.begin("off")
        CallAudioCheck.wrote(2, 2 * 102, 3) // a quick write: not blocked
        CallAudioCheck.wrote(1, 102, CallAudioCheck.BLOCKED_MS) // waited for the link
        CallAudioCheck.wrote(3, 3 * 102, 250)
        val br = CallAudioCheck.bridge()
        assertEquals(6, br.framesOut)
        assertEquals(612, br.bytesOut)
        assertEquals(290, br.blockedMs)
        assertEquals(250, br.slowestMs)
        CallAudioCheck.begin("off") // the next call starts from nothing
        assertEquals(0, CallAudioCheck.bridge().bytesOut)
        assertEquals(0, CallAudioCheck.bridge().blockedMs)
    }

    @Test fun aCleanCallSaysNothing() = assertNull(CallAudioCheck.judge(30, d(), b(), held = false))

    @Test fun halfTheCallersFramesLostOnTheWayToThePhone() {
        assertEquals("to_phone", CallAudioCheck.judge(30, d(), b(dropped = 1490, out = 1490), held = false))
        assertEquals("to_phone", CallAudioCheck.judge(30, d(txdrop = 1490), b(out = 1490), held = false))
    }

    @Test fun twelvePercentIsPoorTwoIsNot() {
        assertEquals("to_phone", CallAudioCheck.judge(30, d(txdrop = 360), b(), held = false))
        assertNull(CallAudioCheck.judge(30, d(txdrop = 60), b(), held = false))
    }

    @Test fun thePhonesAudioMissingInTheCall() {
        assertEquals("from_phone", CallAudioCheck.judge(30, d(plc = 100, starved = 100), b(), held = false))
        assertEquals("both", CallAudioCheck.judge(30, d(txdrop = 900, starved = 400), b(), held = false))
    }

    // The first 40 s of a call on 16 Dec 2026 as the phone's reports brought the daemon's totals: (s, plc+starved, live).
    // A third of that stretch was missing; the whole 8 minutes came to 2.9% and the call was called fine.
    private val badStart =
        listOf(0L to (113L to 525L), 6L to (273L to 1127L), 10L to (425L to 1568L), 15L to (628L to 2019L), 20L to (837L to 2556L),
            25L to (943L to 3042L), 29L to (1021L to 3503L), 35L to (1257L to 4095L))

    // The first 35 s of a fine 16-minute call on 18 Dec 2026.
    private val fineStart =
        listOf(0L to (0L to 500L), 5L to (0L to 1001L), 10L to (0L to 1501L), 15L to (5L to 2002L), 20L to (5L to 2502L),
            25L to (20L to 3002L), 30L to (20L to 3503L), 35L to (20L to 4003L))

    private fun worst(samples: List<Pair<Long, Pair<Long, Long>>>): Long {
        val w = CallAudioCheck.Windows()
        samples.forEach { (s, t) -> w.add(s * 1000, t.first, t.second) }
        return w.worstPct
    }

    @Test fun aBadThirtySecondsMakesThePhonesAudioPoorThoughTheWholeCallLooksFine() {
        val worstPct = worst(badStart)
        assertTrue(worstPct >= CallAudioCheck.WINDOW_PCT)
        val wholeCall = d(starved = 3000, live = 103_000) // 2.9%
        assertNull(CallAudioCheck.judge(480, wholeCall, b(), held = false))
        assertEquals("from_phone", CallAudioCheck.judge(480, wholeCall, b(), held = false, worstPct = worstPct))
        assertNull(CallAudioCheck.judge(480, wholeCall, b(), held = true, worstPct = worstPct))
    }

    @Test fun aFineCallsWorstThirtySecondsStayFine() {
        val worstPct = worst(fineStart)
        assertTrue(worstPct in 0 until CallAudioCheck.WINDOW_PCT)
        assertNull(CallAudioCheck.judge(480, d(), b(), held = false, worstPct = worstPct))
    }

    @Test fun aStretchIsJudgedOnlyAfterThirtySecondsAndFifteenOfLiveAudio() {
        assertEquals(-1L, worst(badStart.take(7))) // 29 s
        val w = CallAudioCheck.Windows()
        w.add(0, 0, 0)
        w.add(30_000, 1000, 1400) // 14 s of live audio
        assertEquals(-1L, w.worstPct)
    }

    @Test fun reportsFasterThanOneASecondAndRestartedTotalsDoNotCount() {
        val w = CallAudioCheck.Windows()
        w.add(0, 0, 500)
        (1..200).forEach { w.add(30_000L + it, 3000, 3500) } // a flood: only the first is taken
        assertEquals(100L, w.worstPct)
        w.reset()
        assertEquals(-1L, w.worstPct)
        w.add(0, 0, 1000)
        w.add(10_000, 0, 200) // the daemon started again: the sample before is no base
        w.add(35_000, 2000, 2700) // 25 s since the restart: nothing to judge yet
        assertEquals(-1L, w.worstPct)
    }

    // The phone's reports in a call (s, plc, live), the last one 2 s before the call ended at 27 s
    private val endedCall =
        listOf(0L to (0L to 0L), 5L to (0L to 500L), 10L to (0L to 1000L), 15L to (200L to 1500L), 20L to (400L to 2000L),
            25L to (600L to 2500L))

    private fun sampled(last: Map<String, Long>): Long {
        CallAudioCheck.begin("off")
        endedCall.forEach { (s, t) -> CallAudioCheck.sample(mapOf("call" to 1L, "plc" to t.first, "live" to t.second), s * 1000) }
        CallAudioCheck.sample(last, 31_000)
        return CallAudioCheck.worstPct
    }

    // The daemon keeps a call's totals after CALL_END and answers AUDIO? with call=0. The end-of-call check runs after the
    // Bluetooth look, so the phone's next report can reach the windows first (19 Dec 2026): it is not the call's audio.
    @Test fun aReportAfterTheCallEndedIsNotPartOfTheCallsAudio() {
        assertEquals(-1L, sampled(mapOf("call" to 0L, "plc" to 680L, "live" to 2700L)))
        // The same numbers while the call runs are a 31 s stretch with a quarter missing
        assertEquals(25L, sampled(mapOf("call" to 1L, "plc" to 680L, "live" to 2700L)))
    }

    @Test fun aHoldIsNotTheClientsAudioMissing() = assertNull(CallAudioCheck.judge(30, d(starved = 1500), b(), held = true))

    @Test fun aCaptureSlowerThanRealTimeIsCallerAudioLostTooAndNothingElseShowsIt() {
        // a voice path that hands over 85 frames a second: nothing is dropped anywhere, the audio was never there
        assertEquals("to_phone", CallAudioCheck.judge(30, d(sent = 2550) + c(2550, capms = 30_000), b(), held = false))
        assertNull(CallAudioCheck.judge(30, d(sent = 2950) + c(2950, capms = 30_000), b(), held = false)) // 98%: clocks differ
        assertEquals("to_phone", CallAudioCheck.judge(30, d() + c(3000, caperr = 120), b(), held = false)) // 4% of the reads failed
        assertNull(CallAudioCheck.judge(30, d() + c(3000), b(), held = false)) // real time, no errors
        assertNull(CallAudioCheck.judge(30, d(sent = 2550) + c(2550, capms = 30_000), b(), held = true)) // a hold stops the voice path
        assertNull(CallAudioCheck.judge(30, d() + c(300, capms = 4_000), b(), held = false)) // too little to judge
        assertNull(CallAudioCheck.judge(30, d(sent = 2550), b(), held = false)) // an older daemon
    }

    @Test fun aCallsNumbersReadAsWordsSoTheReportScrubberLeavesThem() {
        val detail =
            org.json
                .JSONObject()
                .put("what", "stall")
                .put("seconds", 30)
                .put("radio", "wifi=off voice=lte")
                .put("daemon", "call=1 sent=3000")
                .put("held", false)
        // The test classpath's org.json keeps no key order (Android's does), so the words are compared as a set
        val line = CallAudioCheck.line(detail)
        assertEquals("call audio poor (stall): ", line.substringBefore("seconds").substringBefore("held").substringBefore("radio"))
        assertEquals(
            setOf("seconds=30", "radio=[wifi=off voice=lte]", "held=false"),
            Regex("""\w+=(\[[^]]*]|\S+)""").findAll(line.substringAfter(": ")).map { it.value }.toSet(),
        )
        assertEquals(
            "call audio ok: seconds=30",
            CallAudioCheck.line(
                org.json
                    .JSONObject()
                    .put("what", "ok")
                    .put("seconds", 30),
            ),
        )
    }

    @Test fun aStallAloneIsReported() = assertEquals("stall", CallAudioCheck.judge(30, d(), b(stalls = 1), held = false))

    @Test fun tooShortOrTooLittleAudioToJudge() {
        assertNull(CallAudioCheck.judge(8, d(txdrop = 1500), b(), held = false))
        assertNull(CallAudioCheck.judge(30, d(sent = 400, txdrop = 200), b(), held = false))
        assertNull(CallAudioCheck.judge(30, d(starved = 200, live = 300), b(), held = false))
    }

    @Test fun framesCapturedWithNoClientDontCountAsLost() =
        assertNull(CallAudioCheck.judge(30, d(sent = 3500, noclient = 600), b(), held = false))

    @Test fun theDaemonsReplyReadsAsNumbers() {
        val t =
            CallAudioCheck.totals(
                "OK call=1 session=1 silence=3 cap=2434 voiced=284 sent=2434 played=2437 peak=26680 " +
                    "txdrop=1210 noclient=12 recv=2400 plc=3 starved=10 live=2420",
            )
        assertEquals(2434L, t["sent"])
        assertEquals(1210L, t["txdrop"])
        assertEquals(12L, t["noclient"])
        assertEquals(2420L, t["live"])
        assertEquals("to_phone", CallAudioCheck.judge(25, t, b(out = 1200), held = false))
        assertNull(CallAudioCheck.totals("OK call=0 session=0 silence=0 cap=0 voiced=0 sent=0 played=0 peak=0")["live"])
    }

    @Test fun aCallOnAnotherSessionThanAskedIsReportedWithBothNumbers() {
        val moved = CallAudioCheck.totals("OK call=1 session=1 asked=2 silence=0 cap=10")
        assertEquals(2L to 1L, CallAudioCheck.sessionMoved(moved))
        // Same session, a daemon that sends no asked=, and a call that never started (0) are not a move
        assertNull(CallAudioCheck.sessionMoved(CallAudioCheck.totals("OK call=1 session=2 asked=2")))
        assertNull(CallAudioCheck.sessionMoved(CallAudioCheck.totals("OK call=1 session=1 silence=0")))
        assertNull(CallAudioCheck.sessionMoved(CallAudioCheck.totals("OK call=0 session=0 asked=2")))
        assertNull(CallAudioCheck.sessionMoved(CallAudioCheck.totals("OK call=1 session=1 asked=0")))
    }

    private fun names(r: List<CallAudioCheck.Report>) = r.map { listOfNotNull(it.name, it.what).joinToString(" ") }

    @Test
    fun `a poor call reports itself with the host log, whatever its length`() {
        val r = CallAudioCheck.reports(poor = true, seconds = 3, wentLean = true, late = true)
        assertEquals(listOf("call_audio_poor"), names(r))
        assertEquals(true, r.single().withLog)
    }

    @Test
    fun `a fine call under 10 s reports nothing`() {
        assertEquals(emptyList<String>(), names(CallAudioCheck.reports(poor = false, seconds = 9, wentLean = true, late = true)))
    }

    @Test
    fun `a fine call reports going lean and the chip record, a baseline once per version`() {
        assertEquals(listOf("call_audio_lean", "call_radio late"), names(CallAudioCheck.reports(false, 60, wentLean = true, late = true)))
        val baseline = CallAudioCheck.reports(false, 60, wentLean = false, late = false)
        assertEquals(listOf("call_radio baseline"), names(baseline))
        assertEquals(true, baseline.single().oncePerVersion)
        assertEquals(false, CallAudioCheck.reports(false, 60, wentLean = false, late = true).single().oncePerVersion)
        assertEquals(emptyList<String>(), names(CallAudioCheck.reports(false, 60, wentLean = false, late = null)))
    }
}
