// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * The chip's record is input from outside the app: another phone's pairing traffic, truncated, reordered or made up by a
 * maker's own layout. Whatever it holds, [HciPairing.lines] must not throw and must not let an address or a key leave
 * the host (its lines name phones "address A", "address B" and hold no byte of a key).
 */
class HciPairingHostileTest {
    private val pool =
        intArrayOf(0, 0, 1, 1, 2, 3, 4, 5, 6, 8, 9, 0x0a, 0x0b, 0x0c, 0x0e, 0x13, 0x16, 0x41, 0x42, 0x43, 0x40, 0x7a, 0xc0, 0x4f, 0xff)
    private val ops = intArrayOf(0x2019, 0x201a, 0x201b, 0x040b, 0x040c, 0x0406, 0x0405, 0x0409, 0x042c, 0x042d, 0x0c03, 0x2001)
    private val codes = intArrayOf(0x3e, 0x08, 0x59, 0x30, 0x05, 0x04, 0x03, 0x17, 0x18, 0x33, 0x36, 0x06, 0x0e, 0x13)
    private val metas = intArrayOf(0x01, 0x0a, 0x29, 0x05, 0x02)
    private val cids = intArrayOf(1, 4, 5, 6, 7, 0x40, 0x41, 0x99, 0x03)
    private val att =
        intArrayOf(
            0x01,
            0x02,
            0x04,
            0x06,
            0x08,
            0x10,
            0x0a,
            0x0c,
            0x0e,
            0x20,
            0x12,
            0x16,
            0x18,
            0x1d,
            0x03,
            0x05,
            0x07,
            0x09,
            0x11,
            0x0b,
            0x0d,
            0x0f,
            0x21,
            0x13,
            0x17,
            0x19,
            0x1e,
            0x52,
            0xd2,
            0x1b,
            0x23,
            0x77,
        )
    private val smp = intArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 0x0a, 0x0b, 0x0c, 0x0d, 0x0e, 0x30)
    private val sig = intArrayOf(0x14, 0x15, 0x17, 0x18, 0x06, 0x01, 0x02, 0x40)
    private var addr = IntArray(4)

    private fun le(v: Int) = intArrayOf(v and 0xff, v shr 8 and 0xff)

    private fun bytes(d: IntArray) = ByteArray(d.size) { d[it].toByte() }

    private fun link(rnd: Random) = intArrayOf(0x41, 0x42, 0x43)[rnd.nextInt(3)]

    private fun params(
        rnd: Random,
        max: Int,
    ) = IntArray(rnd.nextInt(max + 1)) {
        if (rnd.nextInt(5) ==
            0
        ) {
            rnd.nextInt(256)
        } else {
            pool[rnd.nextInt(pool.size)]
        }
    }

    private fun record(
        rnd: Random,
        t: Long,
    ): HciRing.Rec {
        val p = params(rnd, 20)
        return when (rnd.nextInt(10)) {
            0, 1 -> {
                val d = le(ops[rnd.nextInt(ops.size)]) + intArrayOf(p.size) + p
                HciRing.Rec(t, false, 1, d.size, bytes(d))
            }

            2, 3, 4 -> {
                event(rnd, t, p)
            }

            else -> {
                data(rnd, t, p)
            }
        }
    }

    private fun event(
        rnd: Random,
        t: Long,
        p: IntArray,
    ): HciRing.Rec {
        val code = codes[rnd.nextInt(codes.size)]
        val q = IntArray(maxOf(p.size, 16)) { if (it < p.size) p[it] else pool[rnd.nextInt(pool.size)] }
        if (code == 0x3e) meta(rnd, q) else other(rnd, q)
        val d = intArrayOf(code, q.size) + q
        return HciRing.Rec(t, true, 4, d.size, bytes(d))
    }

    /** A LE meta event's parameters, now and then with the phone's address or a cut body. */
    private fun meta(
        rnd: Random,
        q: IntArray,
    ) {
        q[0] = metas[rnd.nextInt(metas.size)]
        q[1] = if (rnd.nextInt(6) == 0) 0x3e else 0
        q[2] = link(rnd)
        q[3] = 0
        q[4] = rnd.nextInt(3)
        q[5] = rnd.nextInt(5)
        if (rnd.nextBoolean()) q[11] = intArrayOf(0xc0, 0x40, 0x00, 0x7a)[rnd.nextInt(4)]
        if (rnd.nextBoolean()) for (i in 0..3) q[6 + i] = addr[i]
        if (q[0] == 0x05 && rnd.nextBoolean()) for (i in 3..12) q[i] = 0
    }

    /** Any other event's parameters: a status, mostly 0, and a link. */
    private fun other(
        rnd: Random,
        q: IntArray,
    ) {
        q[0] = if (rnd.nextInt(5) == 0) pool[rnd.nextInt(pool.size)] else 0
        q[1] = link(rnd)
        q[2] = 0
    }

    private fun data(
        rnd: Random,
        t: Long,
        p: IntArray,
    ): HciRing.Rec {
        val fromPhone = rnd.nextBoolean()
        val cid = cids[rnd.nextInt(cids.size)]
        val first = first(rnd, cid)
        if ((cid == 6 || cid == 7) && first == 9 && p.size >= 5 && rnd.nextBoolean()) for (i in 0..3) p[1 + i] = addr[i]
        val flags = if (rnd.nextInt(8) == 0) 1 else 0
        val whole =
            le(link(rnd) or (((if (fromPhone) 2 else 0) or flags) shl 12)) + le(p.size + 5) + le(p.size + 1) + le(cid) + intArrayOf(first) +
                p
        val kept = if (rnd.nextInt(12) == 0) rnd.nextInt(whole.size + 1) else minOf(14, whole.size)
        return HciRing.Rec(t, fromPhone, 2, whole.size, bytes(whole.copyOf(kept)))
    }

    /** The first byte after a data packet's channel [cid]: an opcode of the protocol that channel carries. */
    private fun first(
        rnd: Random,
        cid: Int,
    ): Int =
        when (cid) {
            4 -> att[rnd.nextInt(att.size)]
            6, 7 -> smp[rnd.nextInt(smp.size)]
            5 -> sig[rnd.nextInt(sig.size)]
            1 -> intArrayOf(2, 3)[rnd.nextInt(2)]
            else -> 0
        }

    private fun list(seed: Long): List<HciRing.Rec> {
        val rnd = Random(seed)
        addr = IntArray(4) { 0x10 + rnd.nextInt(0xe0) }
        var t = 1_000_000L + rnd.nextInt(1000)
        return List(1 + rnd.nextInt(70)) {
            t += if (rnd.nextInt(15) == 0) 1_000_000L * rnd.nextInt(90) else 1000L * rnd.nextInt(2000)
            record(rnd, t)
        }
    }

    private val macLike = Regex("""(?i)\b[0-9a-f]{2}(:[0-9a-f]{2}){2,}\b""")
    private val longHex = Regex("""(?i)\b(0x)?[0-9a-f]{12,}\b""")

    @Test fun anyRecordReadsWithoutAnErrorAndLeaksNoAddressOrKey() {
        for (seed in 0L until 3000L) {
            val recs = list(seed)
            for ((seconds, max) in listOf(120 to 120, 5 to 3)) {
                val text = HciPairing.lines(recs, seconds, max)
                assertTrue("seed $seed: ${text.size} lines for max $max", text.size <= max)
                for (line in text) {
                    assertTrue("seed $seed leaks an address: $line", !macLike.containsMatchIn(line))
                    assertTrue("seed $seed leaks a long value: $line", !longHex.containsMatchIn(line))
                    // The phone's own address bytes never appear in a run, joined or colon-separated
                    val lower = line.lowercase()
                    assertTrue("seed $seed leaks the phone's address: $line", !lower.contains(addr.joinToString("") { "%02x".format(it) }))
                    assertTrue("seed $seed leaks the phone's address: $line", !lower.contains(addr.joinToString(":") { "%02x".format(it) }))
                }
            }
        }
    }

    @Test fun aCommandWithoutParametersReadsAsLinkZeroAndOtherCutRecordsAreLeftOut() {
        // A data packet cut short of its signalling byte, a command with no link number, a meta event with no body, an empty event:
        // only the command says anything (its link number reads as 0), and the others are left out without an error
        val recs =
            listOf(
                HciRing.Rec(1_000_000, true, 2, 4, byteArrayOf(0x41, 0x20, 0, 0)),
                HciRing.Rec(1_100_000, false, 1, 2, byteArrayOf(0x19, 0x20)),
                HciRing.Rec(1_200_000, true, 4, 1, byteArrayOf(0x3e)),
                HciRing.Rec(1_300_000, true, 4, 0, ByteArray(0)),
            )
        assertEquals(listOf("-0.2 s link 0x00: host starts encryption with a stored key"), HciPairing.lines(recs))
    }

    @Test fun aRecordWithNothingInItHasNoLines() = assertEquals(emptyList<String>(), HciPairing.lines(emptyList()))
}
