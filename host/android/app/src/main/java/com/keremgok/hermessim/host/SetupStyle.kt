// HermesSIM host. Copyright (C) 2026 Kerem Gök. GPL-3.0-or-later.
package com.keremgok.hermessim.host

/**
 * The measures of the setup screen, in one place so every card, row and button lines up: four text sizes (and the
 * pairing code's own), five spacing steps, the main button and the logo. The activity uses these names at every call
 * site; nothing here touches Android graphics, so the rules run in JVM tests.
 */
internal object SetupStyle {
    const val TITLE_SP = 28f
    const val CARD_TITLE_SP = 20f
    const val BODY_SP = 16f
    const val CAPTION_SP = 13f

    /** The pairing code a phone types, larger than any text of the scale. */
    const val CODE_SP = 40f

    const val XS = 4
    const val S = 8
    const val M = 12
    const val L = 16
    const val XL = 24

    const val BUTTON_DP = 52
    const val LOGO_DP = 40

    /** Which colour a mark takes on its badge. */
    enum class Role { ACCENT, WARN, FAIL, SECONDARY }

    fun role(mark: SetupActivity.Mark): Role =
        when (mark) {
            SetupActivity.Mark.OK -> Role.ACCENT
            SetupActivity.Mark.WARN -> Role.WARN
            SetupActivity.Mark.FAIL -> Role.FAIL
            SetupActivity.Mark.WAIT -> Role.SECONDARY
        }

    fun icon(mark: SetupActivity.Mark): Int =
        when (mark) {
            SetupActivity.Mark.OK -> R.drawable.ic_mark_ok
            SetupActivity.Mark.WARN -> R.drawable.ic_mark_warn
            SetupActivity.Mark.FAIL -> R.drawable.ic_mark_fail
            SetupActivity.Mark.WAIT -> R.drawable.ic_mark_wait
        }
}
