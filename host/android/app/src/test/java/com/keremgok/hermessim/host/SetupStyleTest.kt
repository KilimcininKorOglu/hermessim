// HermesSIM host. Copyright (C) 2026 Kerem Gök. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import com.keremgok.hermessim.host.SetupActivity.Mark
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** The setup screen's measures: the type scale 28/20/16/13, the spacing 4/8/12/16/24 and one colour role per mark. */
class SetupStyleTest {
    @Test
    fun `the type scale has four sizes and a larger one for the pairing code`() {
        assertEquals(28f, SetupStyle.TITLE_SP, 0f)
        assertEquals(20f, SetupStyle.CARD_TITLE_SP, 0f)
        assertEquals(16f, SetupStyle.BODY_SP, 0f)
        assertEquals(13f, SetupStyle.CAPTION_SP, 0f)
        assertEquals(40f, SetupStyle.CODE_SP, 0f)
    }

    @Test
    fun `spacing and the main button use the agreed steps`() {
        assertEquals(listOf(4, 8, 12, 16, 24), listOf(SetupStyle.XS, SetupStyle.S, SetupStyle.M, SetupStyle.L, SetupStyle.XL))
        assertEquals(52, SetupStyle.BUTTON_DP)
        assertEquals(40, SetupStyle.LOGO_DP)
    }

    @Test
    fun `a done mark is accent, a todo warn, a problem fail and a wait secondary`() {
        assertEquals(SetupStyle.Role.ACCENT, SetupStyle.role(Mark.OK))
        assertEquals(SetupStyle.Role.WARN, SetupStyle.role(Mark.WARN))
        assertEquals(SetupStyle.Role.FAIL, SetupStyle.role(Mark.FAIL))
        assertEquals(SetupStyle.Role.SECONDARY, SetupStyle.role(Mark.WAIT))
    }

    @Test
    fun `the four marks have four different icons`() {
        val icons = Mark.entries.map { SetupStyle.icon(it) }
        assertEquals(4, icons.toSet().size)
        icons.forEach { assertNotEquals(0, it) }
    }
}
