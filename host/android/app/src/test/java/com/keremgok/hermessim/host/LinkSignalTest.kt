// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** What a call's signal looks put in the log and in its numbers (LinkSignal). */
class LinkSignalTest {
    @Test fun aSteadyCallCostsOneLine() {
        LinkSignal.begin()
        assertEquals("link signal: -62 dBm", LinkSignal.seen(-62))
        for (v in listOf(-60, -65, -58, -69)) assertNull(LinkSignal.seen(v)) // within 8 dB of the line said
        assertEquals("typical -62 dBm, weakest -69 dBm, 5 looks", LinkSignal.summary())
    }

    @Test fun aMoveIsSaidWithWhereItCameFrom() {
        LinkSignal.begin()
        LinkSignal.seen(-60)
        assertEquals("link signal: -88 dBm (was -60)", LinkSignal.seen(-88)) // the host went into a pocket
        assertNull(LinkSignal.seen(-91))
        assertEquals("link signal: -70 dBm (was -88)", LinkSignal.seen(-70))
    }

    // 23 Dec 2026: the link dropped 20 times in one night and no line said how strong it had been, because the signal
    // was read during calls only. The log must show the signal of a link without a call, and the last one at its end.
    @Test fun aLinkWithoutACallSaysItsSignalAndEachMove() {
        IdleSignal.begin()
        assertEquals("link signal, no call: -61 dBm", IdleSignal.seen(-61, nowMs = 1_000, inCall = false))
        assertNull(IdleSignal.seen(-66, nowMs = 61_000, inCall = false))
        assertEquals("link signal, no call: -90 dBm (was -61)", IdleSignal.seen(-90, nowMs = 121_000, inCall = false))
    }

    @Test fun theLinksEndSaysTheLastSignalAndItsAge() {
        IdleSignal.begin()
        IdleSignal.seen(-61, nowMs = 1_000, inCall = false)
        IdleSignal.seen(-89, nowMs = 61_000, inCall = false)
        assertEquals("last signal -89 dBm, 42 s before", IdleSignal.atEnd(nowMs = 103_000))
        assertEquals("", IdleSignal.atEnd(nowMs = 104_000)) // the next link starts from nothing
    }

    @Test fun aCallsLooksCountForTheEndButAddNoLine() {
        IdleSignal.begin()
        assertNull(IdleSignal.seen(-85, nowMs = 5_000, inCall = true)) // the call has its own lines
        assertEquals("last signal -85 dBm, 2 s before", IdleSignal.atEnd(nowMs = 7_000))
    }

    @Test fun aLinkWithoutALookSaysNothingAtItsEnd() {
        IdleSignal.begin()
        assertNull(IdleSignal.seen(127, nowMs = 1_000, inCall = false))
        assertEquals("", IdleSignal.atEnd(nowMs = 2_000))
    }

    @Test fun aChipWithoutAnAnswerIsNoLook() {
        LinkSignal.begin()
        assertNull(LinkSignal.seen(0))
        assertNull(LinkSignal.seen(127))
        assertNull(LinkSignal.seen(-128))
        assertEquals("", LinkSignal.summary())
        // and a new call starts from nothing
        LinkSignal.seen(-70)
        LinkSignal.begin()
        assertEquals("", LinkSignal.summary())
        assertEquals("link signal: -71 dBm", LinkSignal.seen(-71))
    }
}
