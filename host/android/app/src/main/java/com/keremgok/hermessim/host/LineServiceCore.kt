// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import android.telephony.ServiceState

/**
 * Whether a line has mobile service, and what the phones see of a line that has none. The signal level alone does not
 * say it: a line without service kept level 4, and the system put "No service" in place of the carrier's name (host
 * log, 24 Dec 2026).
 */
object LineServiceCore {
    /**
     * [voice]: the line's voice registration (a [ServiceState] state). [data]: whether the line is registered for mobile
     * data. A line registered for either has service, so emergency calls only is none. Both are null when the modem's
     * state cannot be read, which counts as service: the line keeps what it showed before.
     */
    fun inService(
        voice: Int?,
        data: Boolean?,
    ): Boolean = (voice == null && data == null) || voice == ServiceState.STATE_IN_SERVICE || data == true

    /** [line] as the phones see it: without service it has no bars, and no name (the system's text is not a carrier). */
    fun shown(line: SimLine): SimLine = if (line.inService) line else line.copy(signal = 0, carrier = "")
}
