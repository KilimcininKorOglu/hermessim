// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Requests on enhanced control channels: a packet that starts with its own two-byte length, on a link where the
 * phone opened PSM 0x27. The wording of the lines is the report's.
 */
class HciPairingEnhancedTest {
    private val h = 0x41

    private fun le(v: Int) = intArrayOf(v and 0xff, v shr 8 and 0xff)

    /** A data packet as [HciRing] hands it over: the record keeps its first 14 bytes, the length stays the whole one. */
    private fun data(
        ms: Double,
        fromPhone: Boolean,
        link: Int,
        cid: Int,
        vararg payload: Int,
    ): HciRing.Rec {
        val whole = le(link or ((if (fromPhone) 2 else 0) shl 12)) + le(payload.size + 4) + le(payload.size) + le(cid) + payload
        val d = whole.copyOf(minOf(14, whole.size))
        return HciRing.Rec((ms * 1000).toLong() + 1_000_000, fromPhone, 2, whole.size, ByteArray(d.size) { d[it].toByte() })
    }

    private fun down(
        ms: Double,
        link: Int,
    ) = HciRing.Rec((ms * 1000).toLong() + 1_000_000, true, 4, 6, byteArrayOf(0x05, 4, 0, link.toByte(), 0, 0x13))

    /** An LE link coming up, the host its peripheral (the chip's number [link] becomes "link 1" in the lines). */
    private fun up(
        ms: Double,
        link: Int,
    ): HciRing.Rec {
        val d = intArrayOf(0x3e, 19, 0x01, 0, *le(link), 1, 1, 1, 2, 3, 4, 5, 0x7a, *le(24), 0, 0, 0xf4, 0x01, 0)
        return HciRing.Rec((ms * 1000).toLong() + 1_000_000, true, 4, d.size, ByteArray(d.size) { d[it].toByte() })
    }

    /** The phone opens enhanced channels (PSM 0x27) and the host answers. */
    private fun opened() = listOf(data(0.0, true, h, 5, 0x17, 1, 8, 0, 0x27, 0), data(10.0, false, h, 5, 0x18, 1))

    @Test fun requestsOnEnhancedChannelsAreReadAndWaitApartFromThePlainChannel() {
        val recs =
            listOf(up(-5.0, h)) + opened() +
                listOf(
                    data(100.0, true, h, 0x40, 3, 0, 0x0a, 7, 0), // length 3, then: read 7
                    data(110.0, false, h, 0x52, 4, 0, 0x0b, 1, 2, 3), // its answer on the host's channel number
                    data(200.0, true, h, 0x41, 5, 0, 0x12, 45, 0, 9, 9), // a write to 45, never answered
                    data(5200.0, true, h, 0x70, 0x33, 0x44, 1, 2, 3, 4, 5, 6, 7, 8, 9), // audio-like: its first two bytes are no length
                    data(9000.0, true, h, 4, 0x02, 0x05, 0x02),
                    data(9010.0, false, h, 4, 0x03, 0x05, 0x02),
                )
        val l = HciPairing.lines(recs)
        val all = l.joinToString("\n")
        assertTrue(all, l.any { it.endsWith("link 1 (enhanced channel): phone reads 7: answered") })
        // The plain channel's request in between did not take the enhanced one's place: it ran until the record's end
        assertTrue(
            all,
            l.any {
                it.endsWith("link 1 (enhanced channel): phone writes to 45: NO ANSWER in the 8.8 s the record goes on (link still up)")
            },
        )
        assertTrue(all, l.any { it.endsWith("link 1: phone asks for the packet size: answered") })
        assertTrue(all, l.last().endsWith("link 1: 1 packets in and 0 out on data channels so far"))
    }

    @Test fun aPacketShapedLikeARequestOnALinkWithoutEnhancedChannelsIsCounted() {
        val l = HciPairing.lines(listOf(data(100.0, true, h, 0x40, 3, 0, 0x0a, 7, 0)))
        assertEquals(1, l.size)
        assertTrue(l[0], l[0].endsWith("link 0x41: 1 packets in and 0 out on data channels so far"))
    }

    @Test fun enhancedChannelsOfAnEndedLinkDoNotCarryOverToTheNextOneOnTheSameNumber() {
        val l = HciPairing.lines(opened() + down(50.0, h) + data(100.0, true, h, 0x40, 3, 0, 0x0a, 7, 0))
        val all = l.joinToString("\n")
        assertFalse(all, "enhanced channel" in all.substringAfter("down"))
        assertTrue(all, l.last().endsWith("link 0x41: 1 packets in and 0 out on data channels so far"))
    }

    @Test fun anEnhancedRequestStillWaitingWhenTheLinkEndsIsToldSo() {
        val l = HciPairing.lines(opened() + data(100.0, true, h, 0x41, 5, 0, 0x12, 45, 0, 9, 9) + down(600.0, h))
        val all = l.joinToString("\n")
        assertTrue(all, l.any { it.endsWith("link 0x41 (enhanced channel): phone writes to 45: NO ANSWER: the link ended 0.5 s later") })
    }

    @Test fun anErrorAnswerOnAnEnhancedChannelWhoseReasonTheRecordCutOff() {
        // The record keeps 14 bytes: on an enhanced channel the error's code is the fifteenth
        val write = data(100.0, true, h, 0x40, 5, 0, 0x12, 45, 0, 9, 9)
        val refusal = data(110.0, false, h, 0x52, 5, 0, 0x01, 0x12, 45, 0, 0x03)
        val l = HciPairing.lines(opened() + write + refusal)
        assertTrue(
            l.joinToString("\n"),
            l.any {
                it.endsWith("link 0x41 (enhanced channel): phone writes to 45: REFUSED (the record cuts the reason off)")
            },
        )
        // The end of a table is told by an error too: one whose reason is cut off still counts as an answer
        val table = data(100.0, true, h, 0x40, 3, 0, 0x10, 1, 0)
        val end = data(110.0, false, h, 0x52, 5, 0, 0x01, 0x10, 1, 0, 0x0a)
        val t = HciPairing.lines(opened() + table + end)
        assertTrue(
            t.joinToString("\n"),
            t.any {
                it.endsWith("link 0x41 (enhanced channel): phone reads the table of services (1 requests, 1 answered)")
            },
        )
        assertTrue(t.joinToString("\n"), t.none { "refuses a table request" in it })
    }
}
