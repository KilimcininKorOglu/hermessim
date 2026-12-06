// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * How the host learns that a restart of Bluetooth drops this phone's pairing ([PairWatch.crossKeyPairing],
 * [PairWatch.sinceBluetoothOff]). Transports are Android's BluetoothDevice values: TRANSPORT_BREDR 1 (the classic
 * radio), TRANSPORT_LE 2. Times are elapsed ms; the window is half a minute.
 */
class PairWatchRestartTest {
    private val classic = 1
    private val le = 2
    private val phone = "00:11:22:33:44:55"
    private val other = "66:77:88:99:AA:BB"
    private val accept = 100_000L

    @Test fun aClassicRadioLinkToThePhoneThatIsPairingIsACrossKeyPairing() {
        assertTrue(PairWatch.crossKeyPairing(accept, accept + 2_000, phone, phone, classic))
        assertTrue(PairWatch.crossKeyPairing(accept, accept + 29_999, phone, phone, classic))
    }

    @Test fun anLeLinkIsNot() {
        assertFalse(PairWatch.crossKeyPairing(accept, accept + 2_000, phone, phone, le))
    }

    @Test fun anotherPhonesLinkIsNot() {
        assertFalse(PairWatch.crossKeyPairing(accept, accept + 2_000, other, phone, classic))
        assertFalse(PairWatch.crossKeyPairing(accept, accept + 2_000, null, phone, classic))
    }

    @Test fun aLinkHalfAMinuteAfterThePairingIsNot() {
        assertFalse(PairWatch.crossKeyPairing(accept, accept + 30_000, phone, phone, classic))
    }

    @Test fun withNoPairingAcceptedNoLinkIs() {
        assertFalse(PairWatch.crossKeyPairing(0L, 5_000, phone, phone, classic))
    }

    @Test fun aBondThatGoesWithinHalfAMinuteOfBluetoothGoingOffWentWithTheRestart() {
        assertEquals(0L, PairWatch.sinceBluetoothOff(accept, accept))
        assertEquals(1_500L, PairWatch.sinceBluetoothOff(accept, accept + 1_500))
        assertEquals(30_000L, PairWatch.sinceBluetoothOff(accept, accept + 30_000))
    }

    @Test fun aBondThatGoesLaterOrWithBluetoothNeverOffDidNot() {
        assertNull(PairWatch.sinceBluetoothOff(accept, accept + 30_001))
        assertNull(PairWatch.sinceBluetoothOff(0L, 5_000))
    }
}
