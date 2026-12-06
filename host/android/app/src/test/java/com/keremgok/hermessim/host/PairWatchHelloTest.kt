// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A pairing whose Hello came before the host accepted it has ended well: no wait for a Hello starts. The rule: the same
 * phone said Hello less than 5 s before the accept.
 */
class PairWatchHelloTest {
    private val phone = "00:11:22:33:44:55"
    private val other = "66:77:88:99:AA:BB"
    private val now = 1_000_000L

    @Test fun aHelloFromTheSamePhoneJustBeforeTheAcceptEndsThePairing() {
        assertTrue(PairWatch.helloCameFirst(phone, phone, now - 74, now))
        assertTrue(PairWatch.helloCameFirst(phone, phone, now - 4_999, now))
    }

    @Test fun aHelloFromAnotherPhoneDoesNot() {
        assertFalse(PairWatch.helloCameFirst(phone, other, now - 74, now))
    }

    @Test fun aHelloFiveSecondsOrMoreBeforeTheAcceptDoesNot() {
        assertFalse(PairWatch.helloCameFirst(phone, phone, now - 5_000, now))
        assertFalse(PairWatch.helloCameFirst(phone, phone, now - 600_000, now))
    }

    @Test fun noHelloYetDoesNot() {
        assertFalse(PairWatch.helloCameFirst(phone, null, 0, now))
        assertFalse(PairWatch.helloCameFirst(phone, null, 0, 100))
    }
}
