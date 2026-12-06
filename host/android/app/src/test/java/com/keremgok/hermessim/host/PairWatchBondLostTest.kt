// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which bond changes are Android dropping the paired phone's bond by itself ([PairWatch.droppedByAndroid]). The bond
 * states are Android's BluetoothDevice values: BOND_NONE 10, BOND_BONDING 11, BOND_BONDED 12.
 */
class PairWatchBondLostTest {
    private val none = 10
    private val pairing = 11
    private val paired = 12
    private val phone = "00:11:22:33:44:55"
    private val other = "66:77:88:99:AA:BB"

    @Test fun thePairedPhonesBondGoingFromPairedToNoneIsReported() {
        assertTrue(PairWatch.droppedByAndroid(paired, none, phone, phone))
    }

    @Test fun anotherPhonesDroppedBondIsNotReported() {
        assertFalse(PairWatch.droppedByAndroid(paired, none, other, phone))
    }

    /** An Unpair or a retirement clears the paired phone's address before it removes the bond. */
    @Test fun aBondDroppedWithNoPhonePairedIsNotReported() {
        assertFalse(PairWatch.droppedByAndroid(paired, none, phone, null))
    }

    @Test fun aFailedPairingIsNotReported() {
        assertFalse(PairWatch.droppedByAndroid(pairing, none, phone, phone))
    }

    @Test fun aBondThatIsMadeIsNotReported() {
        assertFalse(PairWatch.droppedByAndroid(none, paired, phone, phone))
        assertFalse(PairWatch.droppedByAndroid(pairing, paired, phone, phone))
    }

    @Test fun aBondThatStartsPairingAgainIsNotReported() {
        assertFalse(PairWatch.droppedByAndroid(paired, pairing, phone, phone))
    }

    /** A broadcast without a device: nothing to match against the paired phone. */
    @Test fun aChangeWithoutAnAddressIsNotReported() {
        assertFalse(PairWatch.droppedByAndroid(paired, none, null, phone))
        assertFalse(PairWatch.droppedByAndroid(paired, none, null, null))
    }
}
