// HermesSIM host. Copyright (C) 2026 Kerem Gök. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import com.keremgok.hermessim.wire.CandidateKind
import com.keremgok.hermessim.wire.Feature
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The standby rules of protocol/README.md "Standby" and protocol/v2/SPEC.md (`FEATURE_AUDIO_STANDBY`). */
class StandbyCoreTest {
    private val bit = 1L shl Feature.FEATURE_AUDIO_STANDBY.number
    private val now = 1_000_000L

    @Test fun `only a phone whose Hello has the standby bit gets one`() {
        assertTrue(StandbyCore.phoneFollows(bit))
        assertTrue(StandbyCore.phoneFollows(bit or 0b1110))
        // an older phone: every other bit, and no bit at all
        assertFalse(StandbyCore.phoneFollows(bit.inv()))
        assertFalse(StandbyCore.phoneFollows(0))
    }

    @Test fun `a standby is made only on Wi-Fi, for a phone that follows, on an internet path`() {
        assertTrue(StandbyCore.wanted(phoneFollows = true, lanOnly = false, onWifi = true))
        assertFalse(StandbyCore.wanted(phoneFollows = false, lanOnly = false, onWifi = true))
        assertFalse(StandbyCore.wanted(phoneFollows = true, lanOnly = true, onWifi = true))
        assertFalse(StandbyCore.wanted(phoneFollows = true, lanOnly = false, onWifi = false))
    }

    @Test fun `a dead route moves to a standby heard from within 6 s`() {
        assertEquals(FailOver.DEAD, StandbyCore.move(FailOver.DEAD, wifiGone = false, heardAt = now - 6_000, now = now))
        assertEquals(StandbyCore.WIFI_GONE, StandbyCore.move(null, wifiGone = true, heardAt = now - 1, now = now))
        // the route's own reason wins when both hold
        assertEquals(FailOver.LOSSY, StandbyCore.move(FailOver.LOSSY, wifiGone = true, heardAt = now, now = now))
    }

    @Test fun `a standby not heard from lately, or never, is nothing to move to`() {
        assertNull(StandbyCore.move(FailOver.DEAD, wifiGone = true, heardAt = now - 6_001, now = now))
        assertNull(StandbyCore.move(FailOver.DEAD, wifiGone = true, heardAt = 0, now = now))
    }

    @Test fun `a live route on Wi-Fi stays where it is`() {
        assertNull(StandbyCore.move(null, wifiGone = false, heardAt = now, now = now))
    }

    @Test fun `the standby announces IPv4 first, then the relay, then IPv6, two at most`() {
        val v4 = AudioPathCore.candidate(CandidateKind.CANDIDATE_KIND_DIRECT, byteArrayOf(203.toByte(), 0, 113, 5), 40000)
        val relay = AudioPathCore.candidate(CandidateKind.CANDIDATE_KIND_RELAY, byteArrayOf(198.toByte(), 51, 100, 7), 49160)
        val v6 = AudioPathCore.candidate(CandidateKind.CANDIDATE_KIND_DIRECT, ByteArray(16).also { it[0] = 0x20 }, 40001)
        assertEquals(listOf(v4, relay), StandbyCore.candidates(v4, relay, v6))
        assertEquals(listOf(v4, v6), StandbyCore.candidates(v4, null, v6))
        assertEquals(listOf(relay), StandbyCore.candidates(null, relay, null))
        assertEquals(emptyList<Any>(), StandbyCore.candidates(null, null, null))
    }

    @Test fun `each ask says whether the one before was answered`() {
        val asks = StandbyCore.Asks()
        assertNull(asks.ask(1))
        asks.answer(1)
        assertEquals(true, asks.ask(2))
        assertEquals(false, asks.ask(3)) // 2 got no answer
    }

    @Test fun `an answer to another ask does not count`() {
        val asks = StandbyCore.Asks()
        assertNull(asks.ask(7))
        asks.answer(6) // an answer to an older ask, or to a path probe
        assertEquals(false, asks.ask(8))
        asks.answer(7) // late: the ask it answers is no longer waiting
        assertEquals(false, asks.ask(9))
    }
}
