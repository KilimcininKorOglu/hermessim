// HermesSIM host. Copyright (C) 2026 Kerem Gök. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * RootBt.unbondDone. Android's BluetoothDevice.removeBond returns false when the device holds no bond, so a stored
 * address whose bond is already gone must count as done: otherwise the removed-Mac cleanup retries it at every start.
 */
class RootBtTest {
    @Test
    fun deviceWithoutBondIsDoneAndRemoveIsNotCalled() {
        var calls = 0
        val done =
            RootBt.unbondDone(bonded = false) {
                calls++
                false
            }
        assertTrue(done)
        assertEquals(0, calls)
    }

    @Test
    fun bondedDeviceIsDoneWhenTheRemovalSucceeds() {
        var calls = 0
        val done =
            RootBt.unbondDone(bonded = true) {
                calls++
                true
            }
        assertTrue(done)
        assertEquals(1, calls)
    }

    @Test
    fun bondedDeviceStaysUnfinishedWhenTheRemovalIsRefused() {
        var calls = 0
        val done =
            RootBt.unbondDone(bonded = true) {
                calls++
                false
            }
        assertFalse(done)
        assertEquals(1, calls)
    }
}
