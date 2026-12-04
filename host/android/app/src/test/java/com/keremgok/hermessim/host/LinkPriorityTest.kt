// HermesSIM host. Copyright (C) 2026 Kerem Gök. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import android.bluetooth.BluetoothGatt
import org.junit.Assert.assertEquals
import org.junit.Test

class LinkPriorityTest {
    @Test fun theLinkRunsFastOnlyDuringACall() {
        assertEquals("HIGH", LinkPriority.name(LinkPriority.of(inCall = true)))
        assertEquals("LOW_POWER", LinkPriority.name(LinkPriority.of(inCall = false)))
    }

    @Test fun theValuesAreAndroids() {
        assertEquals(
            listOf(BluetoothGatt.CONNECTION_PRIORITY_HIGH, BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER),
            listOf(LinkPriority.HIGH, LinkPriority.LOW_POWER),
        )
    }
}
