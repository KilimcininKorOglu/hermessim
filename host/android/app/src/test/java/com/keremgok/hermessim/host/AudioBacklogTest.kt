// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import org.junit.Assert.assertEquals
import org.junit.Test

/** How many caller frames the backlog puts in one Bluetooth write (SmallPackets.framesForWrite). */
class AudioBacklogTest {
    @Test fun aNonSmallLinkSendsTwoFramesAWrite() {
        // Three queued: a pair goes, the odd frame waits for its own pair
        assertEquals(2, SmallPackets.framesForWrite(listOf(20, 20, 20), room = 4096, pairs = true, pack = 2))
    }

    @Test fun aBacklogDrainsBeyondThePair() {
        // Six queued (a backlog): the write keeps taking while at least a pair remains, leaving the lone trailing frame
        assertEquals(5, SmallPackets.framesForWrite(List(6) { 20 }, room = 4096, pairs = true, pack = 2))
    }

    @Test fun aPairNeverPassesTheRoom() {
        // Room for one 20-byte frame only: the pair cannot share it, so one goes
        assertEquals(1, SmallPackets.framesForWrite(listOf(20, 20, 20, 20), room = 20, pairs = true, pack = 2))
    }

    @Test fun atLeastOneFrameGoesWhateverTheRoom() {
        assertEquals(1, SmallPackets.framesForWrite(listOf(40), room = 5, pairs = true, pack = 2))
    }

    @Test fun aLinkThatSendsOneFrameAWriteDrainsWhatFits() {
        // pack 1, no pairs: the old behaviour, as many as fit in the room
        assertEquals(3, SmallPackets.framesForWrite(listOf(20, 20, 20), room = 4096, pairs = false, pack = 1))
    }
}
