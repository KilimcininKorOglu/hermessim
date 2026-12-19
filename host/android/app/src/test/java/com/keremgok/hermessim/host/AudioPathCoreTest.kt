package com.keremgok.hermessim.host

import com.google.protobuf.ByteString
import com.keremgok.hermessim.host.AudioPathCore.Local
import com.keremgok.hermessim.host.AudioPathCore.Via
import com.keremgok.hermessim.wire.AudioReport
import com.keremgok.hermessim.wire.Candidate
import com.keremgok.hermessim.wire.CandidateKind
import com.keremgok.hermessim.wire.Code
import com.keremgok.hermessim.wire.OpenAudioPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The rules of a call's audio paths: what an OpenAudioPath may carry, where audio goes, the loss and the report. */
class AudioPathCoreTest {
    private val direct4 = candidate(CandidateKind.CANDIDATE_KIND_DIRECT, 4)
    private val relay4 = candidate(CandidateKind.CANDIDATE_KIND_RELAY, 4)
    private val direct6 = candidate(CandidateKind.CANDIDATE_KIND_DIRECT, 16)

    // Any address size, a wrong one too: the phone's candidates are checked by refusal.
    private fun candidate(
        kind: CandidateKind,
        size: Int,
        port: Int = 40000,
    ): Candidate =
        AudioPathCore
            .candidate(kind, ByteArray(4), port)
            .toBuilder()
            .setAddress(ByteString.copyFrom(ByteArray(size) { 1 }))
            .build()

    private fun open(
        vararg c: Candidate,
        id: Int = 16,
        key: Int = 32,
    ) = OpenAudioPath
        .newBuilder()
        .setAudioId(ByteString.copyFrom(ByteArray(id)))
        .setKey(ByteString.copyFrom(ByteArray(key)))
        .addAllCandidates(c.toList())
        .build()

    @Test fun aPathNeedsItsIdItsKeyAndOneToFourGoodCandidates() {
        assertNull(AudioPathCore.refusal(open(direct4, relay4)))
        assertEquals(Code.CODE_BAD_VALUE to 1, AudioPathCore.refusal(open(direct4, id = 8)))
        assertEquals(Code.CODE_BAD_VALUE to 2, AudioPathCore.refusal(open(direct4, key = 31)))
        assertEquals(Code.CODE_BAD_VALUE to 3, AudioPathCore.refusal(open()))
        assertEquals(Code.CODE_BAD_VALUE to 3, AudioPathCore.refusal(open(direct4, direct4, direct4, direct4, direct4)))
        assertEquals(Code.CODE_BAD_VALUE to 3, AudioPathCore.refusal(open(candidate(CandidateKind.CANDIDATE_KIND_DIRECT, 5))))
        assertEquals(Code.CODE_BAD_VALUE to 3, AudioPathCore.refusal(open(candidate(CandidateKind.CANDIDATE_KIND_DIRECT, 4, port = 0))))
        assertEquals(Code.CODE_BAD_VALUE to 3, AudioPathCore.refusal(open(candidate(CandidateKind.CANDIDATE_KIND_UNSPECIFIED, 4))))
    }

    @Test fun aPathHasAtMostOneRelay() {
        assertEquals(Code.CODE_BAD_VALUE to 3, AudioPathCore.refusal(open(relay4, relay4)))
        assertFalse(AudioPathCore.hostRelays(listOf(direct4, relay4))) // the phone brought one: the host takes none
        assertTrue(AudioPathCore.hostRelays(listOf(direct4)))
    }

    private val lan4 = candidate(CandidateKind.CANDIDATE_KIND_LAN, 4)

    @Test fun aPhoneMayBringLocalNetworkCandidates() {
        assertNull(AudioPathCore.refusal(open(lan4, direct4)))
        assertTrue(AudioPathCore.lanOnly(listOf(lan4)))
        assertFalse(AudioPathCore.lanOnly(listOf(lan4, direct4)))
        assertFalse(AudioPathCore.lanOnly(emptyList()))
    }

    @Test fun theLocalNetworkWinsOverAnotherDirectWayWhichWinsOverARelay() {
        val lan = AudioPathCore.rank(toLan = true, relayed = false)
        val direct = AudioPathCore.rank(toLan = false, relayed = false)
        val relayed = AudioPathCore.rank(toLan = false, relayed = true)
        assertTrue(lan < direct && direct < relayed)
    }

    @Test fun onlyAPhoneThatBroughtLanCandidatesGetsTheHostsAndNeverMoreThanFour() {
        val hostLan = listOf(candidate(CandidateKind.CANDIDATE_KIND_LAN, 4), candidate(CandidateKind.CANDIDATE_KIND_LAN, 4, 40001))
        val hostNet = listOf(direct4, direct6, relay4)
        // An older phone knows no LAN kind and refuses an answer with one
        assertEquals(hostNet, AudioPathCore.answer(listOf(direct4), hostLan, hostNet))
        val answer = AudioPathCore.answer(listOf(lan4, direct4), hostLan, hostNet)
        assertEquals(AudioPathCore.MAX_CANDIDATES, answer.size)
        assertEquals(CandidateKind.CANDIDATE_KIND_LAN, answer.first().kind)
        assertEquals(hostNet, answer.drop(1))
        assertEquals(hostLan, AudioPathCore.answer(listOf(lan4), hostLan, emptyList()))
    }

    @Test fun onlyPrivateIpv4AddressesAreLanCandidates() {
        fun a(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }
        val all =
            listOf(a(10, 0, 0, 5), a(172, 16, 1, 2), a(172, 32, 1, 2), a(192, 168, 43, 1), a(8, 8, 8, 8), a(192, 168, 43, 1), ByteArray(16))
        assertEquals(
            listOf(listOf(10, 0, 0, 5), listOf(172, 16, 1, 2), listOf(192, 168, 43, 1)),
            AudioPathCore.lanAddresses(all).map { it.map { b -> b.toInt() and 0xFF } },
        )
    }

    // A call's caller audio starts on Bluetooth: the way the last call's audio came is not kept (16 Dec 2026, the
    // ringback went on a local network path the phone did not listen on yet).
    @Test fun aNewCallStartsOnBluetoothWhateverTheLastCallUsed() {
        val way = AudioPathCore.LatestWay()
        assertTrue(way.packet(Via.INTERNET))
        assertFalse(way.packet(Via.INTERNET))
        assertEquals(Via.INTERNET, AudioPathCore.via(way.via, bluetooth = true, internet = true, choked = false))
        way.callStarted()
        assertEquals(Via.BLUETOOTH, AudioPathCore.via(way.via, bluetooth = true, internet = true, choked = false))
        assertTrue(way.packet(Via.INTERNET))
    }

    // The TURN server's denied-peer-ip list (api-server/deploy/turn.compose.yml) and multicast: one such address fails a
    // whole CreatePermission with 403, as every call's relay did on 16 to 18 December 2026.
    @Test fun onlyGlobalAddressesAreAskedOfTheRelay() {
        fun ok(literal: String) = AudioPathCore.relayable(java.net.InetAddress.getByName(literal).address)
        val refused =
            listOf(
                "0.1.2.3", "10.0.0.5", "100.64.0.1", "100.127.255.255", "127.0.0.1", "169.254.1.1", "172.16.0.1",
                "172.31.255.255", "192.168.1.1", "224.0.0.1", "255.255.255.255", "::", "::1", "fc00::1", "fd12::1",
                "fe80::1", "febf::1", "ff02::1",
            )
        val global =
            listOf(
                "203.0.113.7", "198.51.100.1", "100.63.255.255", "100.128.0.1", "172.15.255.255", "172.32.0.1",
                "169.253.1.1", "192.169.0.1", "223.255.255.255", "2001:db8::1", "fbff::1", "fec0::1",
            )
        assertEquals(emptyList<String>(), refused.filter(::ok))
        assertEquals(global, global.filter(::ok))
    }

    @Test fun anIpv4MappedAddressIsJudgedAsItsIpv4AndOddSizesAreRefused() {
        fun mapped(vararg v4: Int) = ByteArray(16) { i -> if (i in 10..11) -1 else if (i >= 12) v4[i - 12].toByte() else 0 }
        assertFalse(AudioPathCore.relayable(mapped(192, 168, 1, 1)))
        assertTrue(AudioPathCore.relayable(mapped(203, 0, 113, 7)))
        assertFalse(AudioPathCore.relayable(ByteArray(0)))
        assertFalse(AudioPathCore.relayable(ByteArray(5)))
        assertFalse(AudioPathCore.relayable(ByteArray(17)))
    }

    @Test fun anIpv6OnlyPhoneGetsAnIpv6Relay() {
        assertTrue(AudioPathCore.wantsIpv6(listOf(direct6)))
        assertFalse(AudioPathCore.wantsIpv6(listOf(direct6, direct4)))
        assertFalse(AudioPathCore.wantsIpv6(emptyList()))
    }

    @Test fun callerAudioFollowsThePhonesLatestPacket() {
        assertEquals(Via.INTERNET, AudioPathCore.via(Via.INTERNET, bluetooth = true, internet = true))
        assertEquals(Via.BLUETOOTH, AudioPathCore.via(Via.BLUETOOTH, bluetooth = true, internet = true))
        // The way it came is gone: the other one carries it, so a path change never stops the audio.
        assertEquals(Via.INTERNET, AudioPathCore.via(Via.BLUETOOTH, bluetooth = false, internet = true))
        assertEquals(Via.BLUETOOTH, AudioPathCore.via(Via.INTERNET, bluetooth = true, internet = false))
        // Nothing from the phone yet: Bluetooth first.
        assertEquals(Via.BLUETOOTH, AudioPathCore.via(null, bluetooth = true, internet = true))
        assertEquals(Via.INTERNET, AudioPathCore.via(null, bluetooth = false, internet = true))
        assertNull(AudioPathCore.via(Via.INTERNET, bluetooth = false, internet = false))
    }

    // Two calls lost 18-26% of the caller's audio while Bluetooth blocked and the internet path stood ready.
    @Test fun aChokedBluetoothSendsTheCallersAudioOverTheInternet() {
        assertEquals(Via.INTERNET, AudioPathCore.via(Via.BLUETOOTH, bluetooth = true, internet = true, choked = true))
        // No internet path: Bluetooth is all there is.
        assertEquals(Via.BLUETOOTH, AudioPathCore.via(Via.BLUETOOTH, bluetooth = true, internet = false, choked = true))
    }

    @Test fun fiveDropsWithinASecondChokeBluetoothForTenSeconds() {
        val c = AudioPathCore.Choke()
        repeat(4) { assertFalse(c.dropped(1_000L + it * 100)) }
        assertFalse(c.choked(1_400))
        assertTrue(c.dropped(1_450))
        assertTrue(c.choked(1_450 + 9_999))
        // The hold ran out: Bluetooth is tried again.
        assertFalse(c.choked(1_450 + 10_000))
    }

    @Test fun dropsSpreadOverMoreThanASecondDoNotChoke() {
        val c = AudioPathCore.Choke()
        // One drop every 300 ms: never 5 within a second.
        for (i in 0 until 20) assertFalse(c.dropped(i * 300L))
        assertFalse(c.choked(6_000))
    }

    @Test fun aNewBluetoothChannelStartsUnchoked() {
        val c = AudioPathCore.Choke()
        repeat(5) { c.dropped(100L + it) }
        assertTrue(c.choked(200))
        c.reset()
        assertFalse(c.choked(200))
    }

    @Test fun theExpectedLossStaysBetweenFiveAndThirtyPercent() {
        // received, lost, the expected loss
        listOf(Triple(500, 0, 5), Triple(450, 50, 10), Triple(100, 400, 30), Triple(0, 0, null)).forEach { (received, lost, want) ->
            assertEquals(
                want,
                AudioPathCore.loss(
                    with(AudioReport.newBuilder()) {
                        this.received = received
                        this.lost = lost
                        build()
                    },
                ),
            )
        }
    }

    @Test fun theHostsReportCountsSinceTheLastOne() {
        val before = mapOf("recv" to 1000L, "plc" to 10L, "fec" to 5L, "late" to 2L, "txdrop" to 1L)
        val now = mapOf("recv" to 1490L, "plc" to 14L, "fec" to 9L, "late" to 3L, "txdrop" to 4L)
        val r = AudioPathCore.report(before, now, Local(2, 0, 7), Local(5, 1, 7))
        assertEquals(490, r.received)
        assertEquals(8, r.lost)
        assertEquals(1, r.late)
        assertEquals(6, r.droppedSent)
        assertEquals(1, r.sendErrors)
        assertEquals(0, r.skippedBytes)
    }

    @Test fun aNewCallsTotalsCountFromZero() {
        val r = AudioPathCore.report(mapOf("recv" to 9000L), mapOf("recv" to 300L), Local(0, 0, 0), Local(0, 0, 0))
        assertEquals(300, r.received)
    }
}
