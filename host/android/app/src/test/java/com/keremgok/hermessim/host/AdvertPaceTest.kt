// HermesSIM host. Copyright (C) 2026 Kerem Gök. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AdvertPaceTest {
    private data class Case(
        val why: String,
        val pairable: Boolean,
        val phoneLinked: Boolean,
        val ms: Long,
        val slow: Boolean,
    )

    @Test fun theHostSlowsDownOnlyTwoMinutesAfterThePhoneLeft() {
        val cases =
            listOf(
                Case("just left", pairable = false, phoneLinked = false, ms = 119_999, slow = false),
                Case("two minutes", pairable = false, phoneLinked = false, ms = 120_000, slow = true),
                Case("an hour", pairable = false, phoneLinked = false, ms = 3_600_000, slow = true),
                // The Add host sheet lists it: the user is looking at the phone right now
                Case("waiting to be paired", pairable = true, phoneLinked = false, ms = 3_600_000, slow = false),
                // The phone is linked: its host stays easy to find
                Case("a phone is linked", pairable = false, phoneLinked = true, ms = 3_600_000, slow = false),
            )
        for (c in cases) assertEquals(c.why, c.slow, AdvertPace.slow(c.pairable, c.phoneLinked, c.ms))
    }

    @Test fun theWaitCountsDownToTheSlowInterval() {
        assertEquals(listOf(120_000L, 1L, 0L, 0L), listOf(0L, 119_999L, 120_000L, 500_000L).map(AdvertPace::waitMs))
    }

    // Status 18 after a link ended never cleared on the same set (27 of 27, 16 to 18 Dec 2026): a new set at once.
    @Test fun aSetStillBusyAfterALinkIsReplacedAtOnceOthersAreTriedAgainFirst() {
        assertNull(AdvertPace.enableAgainMs(18, tries = 1))
        assertEquals(400L, AdvertPace.enableAgainMs(1, tries = 1))
        assertEquals(1600L, AdvertPace.enableAgainMs(1, tries = 4))
        assertNull(AdvertPace.enableAgainMs(1, tries = 5))
    }
}
