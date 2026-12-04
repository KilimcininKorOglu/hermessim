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

    @Test fun theFastAskSaysWhatBecameOfTheRequest() {
        // A kept client role that Android took the request on
        assertEquals("asked", LinkPriority.fastAsk(hadRole = true, accepted = true, madeRole = true))
        // Android refuses only when the role is dead on its side: a new one takes its place
        assertEquals("client role replaced", LinkPriority.fastAsk(hadRole = true, accepted = false, madeRole = true))
        // No role was kept for the link: one is made
        assertEquals("new client role", LinkPriority.fastAsk(hadRole = false, accepted = false, madeRole = true))
        // The Bluetooth service gave no new role, with or without a dead one before it
        assertEquals("no client role", LinkPriority.fastAsk(hadRole = false, accepted = false, madeRole = false))
        assertEquals("no client role", LinkPriority.fastAsk(hadRole = true, accepted = false, madeRole = false))
    }

    @Test fun aCallsRecordShowsTheRateTheCallRanOn() {
        // The call's own rate wins over the one asked back as it ended
        assertEquals(15.0, LinkPriority.reportedInterval(callMs = 15.0, lastMs = 112.5), 0.0)
        // No call rate known: the last reported one; nothing reported: 0
        assertEquals(112.5, LinkPriority.reportedInterval(callMs = 0.0, lastMs = 112.5), 0.0)
        assertEquals(0.0, LinkPriority.reportedInterval(callMs = 0.0, lastMs = 0.0), 0.0)
    }
}
