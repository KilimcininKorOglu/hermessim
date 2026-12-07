// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

/**
 * The phone's call volume held at its top for a relayed call and given back after ([Profile.callVolumeMax]). Pure:
 * [Daemon] reads and sets the stream, this decides what to set.
 */
object CallVolumeCore {
    /** The volume to set as a call starts: the top, when the profile wants it and no earlier volume is held yet. */
    fun raiseTo(
        wanted: Boolean,
        held: Int,
        top: Int,
    ): Int? = if (wanted && held < 0) top else null

    /** The volume to set as a call ends: the one held; null when none is (nothing was raised). */
    fun giveBack(held: Int): Int? = held.takeIf { it >= 0 }
}
