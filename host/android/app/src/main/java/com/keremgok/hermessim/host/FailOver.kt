// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

/**
 * When an internet call's audio leaves the route in use for the standby on mobile data (protocol/README.md "Standby"):
 * judged by the route's answers to the host's probe asks, twice a second, not by the Wi-Fi signal and not by how much
 * audio arrives (a muted phone sends none). An ask with no answer before the next one counts as lost. The audio moves
 * when the last [IN_A_ROW] went unanswered (1.5 s of a dead route), or [OF_LAST] of the last [WINDOW] (a route that
 * loses most of what it carries). Pure (FailOverTest).
 */
class FailOver {
    private val recent = ArrayDeque<Boolean>()

    /** One ask's outcome, in order: the reason to move now, or null. */
    fun answered(ok: Boolean): String? {
        recent.addLast(ok)
        if (recent.size > WINDOW) recent.removeFirst()
        if (recent.size >= IN_A_ROW && recent.takeLast(IN_A_ROW).none { it }) return DEAD
        if (recent.size == WINDOW && recent.count { !it } >= OF_LAST) return LOSSY
        return null
    }

    companion object {
        const val IN_A_ROW = 3
        const val WINDOW = 6
        const val OF_LAST = 4
        const val DEAD = "no answer on the route for 1.5 s"
        const val LOSSY = "4 of the last 6 asks on the route unanswered"
    }
}
