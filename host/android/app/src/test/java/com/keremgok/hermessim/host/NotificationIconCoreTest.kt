// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import org.junit.Assert.assertEquals
import org.junit.Test

/** The picture of the notification icon is 24 dp on the screen and kept inside what a bitmap can sensibly be. */
class NotificationIconCoreTest {
    @Test fun theSideIs24DpOnTheScreen() {
        assertEquals(24, NotificationIconCore.sidePx(1.0f))
        assertEquals(72, NotificationIconCore.sidePx(3.0f))
        assertEquals(54, NotificationIconCore.sidePx(2.25f))
    }

    @Test fun aTinyDensityNeverGivesAPictureUnder24Px() {
        assertEquals(24, NotificationIconCore.sidePx(0.5f))
        assertEquals(24, NotificationIconCore.sidePx(0f))
    }

    @Test fun aHugeDensityNeverGivesAPictureOver192Px() {
        assertEquals(192, NotificationIconCore.sidePx(8.0f))
        assertEquals(192, NotificationIconCore.sidePx(100f))
    }
}
