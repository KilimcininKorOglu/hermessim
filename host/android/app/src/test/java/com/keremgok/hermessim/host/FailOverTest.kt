// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * When the audio leaves the route in use for the standby (protocol/README.md "Standby"): the last 3 asks unanswered,
 * or 4 of the last 6, asked twice a second.
 */
class FailOverTest {
    private fun run(vararg answers: Boolean): List<String?> = FailOver().let { f -> answers.map(f::answered) }

    @Test fun `a route that answers never moves`() {
        assertTrue(run(*BooleanArray(600) { true }).all { it == null }) // five minutes
    }

    @Test fun `one or two lost answers in a row are no reason`() {
        assertTrue(run(true, true, false, true, true, false, false, true, true, true).all { it == null })
    }

    @Test fun `a dead route moves after a second and a half`() {
        val r = run(true, true, true, false, false, false)
        assertNull(r[4])
        assertEquals("no answer on the route for 1.5 s", r[5])
    }

    @Test fun `a route dead from the start moves too`() {
        assertEquals(listOf(null, null, "no answer on the route for 1.5 s"), run(false, false, false))
    }

    @Test fun `a route that loses most of its answers moves`() {
        // never three in a row, yet four of the last six gone
        val r = run(true, true, false, false, true, false, false)
        assertNull(r[5]) // t t f f t f: three of six
        assertEquals("4 of the last 6 asks on the route unanswered", r[6]) // t f f t f f
    }

    @Test fun `half the answers lost is not enough`() {
        assertTrue(run(*BooleanArray(40) { it % 2 == 0 }).all { it == null })
    }

    @Test fun `old losses leave the window`() {
        // f f t t t t t t: the two losses are older than the last six by the end
        assertTrue(run(false, false, true, true, true, true, true, true, false, true, false).all { it == null })
    }
}
