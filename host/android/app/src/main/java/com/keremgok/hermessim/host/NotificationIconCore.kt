// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

/** The notification's small icon, drawn here as a picture (see [HostService]). Pure: the size it is drawn at. */
object NotificationIconCore {
    private const val BASE_DP = 24
    private const val MAX_PX = 192

    /** The side in pixels: 24 dp on this screen, never under 24 px (a tiny density) nor over 192 px (a huge one). */
    fun sidePx(density: Float): Int = (BASE_DP * density).toInt().coerceIn(BASE_DP, MAX_PX)
}
