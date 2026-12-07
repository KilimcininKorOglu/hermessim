// HermesSIM host. Copyright (C) 2026 Kerem Gök. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import org.junit.Assert.assertEquals
import org.junit.Test

/** The stored entries of the removed Mac support: which Bluetooth addresses the cleanup unbonds. */
class RemovedMacsTest {
    private val a = "AA:BB:CC:DD:EE:01"
    private val b = "AA:BB:CC:DD:EE:02"

    @Test fun `each stored entry gives its address, in order, once`() {
        val stored = listOf("id1|$a|Desk", "id2|$b|Laptop", "id3|$a|Desk again")
        assertEquals(listOf(a, b), RemovedMacsCore.addresses(stored))
    }

    @Test fun `a name that holds the separator does not move the address`() {
        assertEquals(listOf(a), RemovedMacsCore.addresses(listOf("id1|$a|Desk|room 2")))
    }

    /** RootBt.unbond refuses any address that is not 17 upper-case hex and colon characters; a bad entry is never passed on. */
    @Test fun `an entry without a valid address is skipped`() {
        val stored =
            listOf(
                "id1|aa:bb:cc:dd:ee:03|lower case",
                "id2|AA:BB:CC:DD:EE|too short",
                "id3|AA:BB:CC:DD:EE:04:05|too long",
                "id4|AA:BB:CC:DD:EE:0G|not hex",
                "id5|$a",
                "no separators at all",
                "",
                "id6|--mac-source; reboot|name",
            )
        assertEquals(emptyList<String>(), RemovedMacsCore.addresses(stored))
    }

    @Test fun `bad entries do not hide the good ones`() {
        assertEquals(listOf(b), RemovedMacsCore.addresses(listOf("junk", "id|$b|ok", "id|x|bad")))
    }

    @Test fun `nothing stored gives nothing to unbond`() {
        assertEquals(emptyList<String>(), RemovedMacsCore.addresses(emptySet()))
    }
}
