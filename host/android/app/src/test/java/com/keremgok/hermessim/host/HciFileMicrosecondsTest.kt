// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The record of a Bluetooth dump whose lead and entry times count in microseconds, not milliseconds. */
class HciFileMicrosecondsTest {
    @Test fun aDumpThatCountsInMicroseconds() {
        // Android's own dump: the lead's time and the time between entries are microseconds
        val body = java.io.ByteArrayOutputStream()

        fun put(
            v: Long,
            n: Int,
        ) {
            for (i in 0 until n) body.write((v shr (8 * i)).toInt() and 0xff)
        }

        fun packet(
            deltaUs: Long,
            kind: Int,
            real: Int,
            vararg d: Int,
        ) {
            put(d.size + 1L, 2)
            put(real.toLong(), 2)
            put(deltaUs, 4)
            body.write(kind)
            d.forEach { body.write(it) }
        }
        for (i in 0 until 20) {
            packet(1_000_000, 0x11, 15, 0x41, 0x20, 11, 0, 7, 0, 4, 0, 0x12, 45, 0, 1, 2, 3) // a write request to 45, a second after the last entry
            packet(2_000, 0x21, 9, 0x41, 0x00, 5, 0, 1, 0, 4, 0, 0x13) // its answer 2 ms later
        }
        val packed =
            java.io
                .ByteArrayOutputStream()
                .also { o ->
                    java.util.zip
                        .DeflaterOutputStream(o)
                        .use { it.write(body.toByteArray()) }
                }.toByteArray()
        val endUs = 1_795_000_000_000_000L
        val blob = byteArrayOf(2) + ByteArray(8) { (endUs shr (8 * it)).toByte() } + packed
        assertTrue(HciFile.dumpInUs(blob))
        assertEquals(endUs / 1000, HciFile.dumpEndMs(blob))
        val recs = HciFile.read(HciFile.FILE_HEAD + blob, oldUs = HciFile.dumpInUs(blob)).first
        // Nineteen rounds of a second and 2 ms, and the last answer's 2 ms
        assertEquals(19.04, (recs.last().t - recs.first().t) / 1e6, 0.01)
        assertTrue(HciPairing.lines(recs).single().endsWith("link 0x41: phone writes to 45: answered (x20)"))
        // Without the flag the same bytes are read as milliseconds, as a Galaxy A13's file is
        assertEquals(19_040.0, HciFile.read(HciFile.FILE_HEAD + blob).first.let { (it.last().t - it.first().t) / 1e6 }, 1.0)
    }

    @Test fun aDumpWhoseLeadIsInMillisecondsStaysInMilliseconds() {
        val ms = 1_795_000_000_000L
        val blob = byteArrayOf(2) + ByteArray(8) { (ms shr (8 * it)).toByte() } + ByteArray(4)
        assertFalse(HciFile.dumpInUs(blob))
        assertEquals(ms, HciFile.dumpEndMs(blob))
        assertFalse(HciFile.dumpInUs(byteArrayOf(2, 1, 2)))
    }
}
