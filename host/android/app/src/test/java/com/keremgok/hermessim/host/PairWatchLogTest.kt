// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What PairWatch keeps of the Bluetooth log and when it reports. */
class PairWatchLogTest {
    private val day = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.ROOT)

    private fun at(s: String) = day.parse("2026-11-28 $s")!!.time

    @Test fun theBluetoothLogKeepsThePairingNotTheScanBookkeeping() {
        val log =
            buildString {
                appendLine("11-28 16:33:48.400 I/bt_btif_dm( 2222): bond_state_changed: state=2, prev_state=1")
                appendLine(
                    "11-28 16:33:48.500 V/bt_stack( 2222): [VERBOSE1:gatt_utils.cc(1544)] found p_reg tcb_idx=0 gatt_if=1  conn_id=0x1",
                )
                appendLine("11-28 16:33:48.600 E/bt_stack( 2222): [ERROR:gatt_api.cc(570)] conn_id=0x0008 waiting for other op_code")
                repeat(400) {
                    appendLine(
                        "11-28 16:34:20.4%02d D/BtGatt.ScanManager( 2222): callback done for scannerId - 5 status - 0".format(it % 100),
                    )
                }
                repeat(300) { appendLine("11-28 16:34:21.%03d W/bt_l2cap( 2222): something late $it".format(it)) }
            }
        val l = PairWatch.stackLog(log, at("16:33:00.000"), at("16:35:00.000"))
        assertEquals(201, l.size)
        assertEquals("16:33:48.400 I bt_btif_dm: bond_state_changed: state=2, prev_state=1", l[0])
        assertEquals("16:33:48.600 E bt_stack: [ERROR:gatt_api.cc(570)] conn_id=0x0008 waiting for other op_code", l[1])
        assertEquals("... 102 lines left out", l[140])
        assertTrue(l.none { "ScanManager" in it || "found p_reg" in it })
    }

    @Test fun theMostDetailedLevelAndTheScanNoiseAreLeftOutEvenWhenTheyMentionAPairing() {
        val log =
            """
            11-28 16:33:48.100 V/bt_smp  ( 2222): smp pairing verbose detail
            11-28 16:33:48.200 W/BtGatt.ScanManager( 2222): pairing scan filter warning
            11-28 16:33:48.300 W/bt_stack( 2222): bta_gattc_hdl_event pairing noise
            11-28 16:33:48.400 W/bt_smp  ( 2222): smp pairing failed
            """.trimIndent()
        assertEquals(listOf("16:33:48.400 W bt_smp: smp pairing failed"), PairWatch.stackLog(log, at("16:33:00.000"), at("16:35:00.000")))
    }

    @Test fun aFailedPairingIsReportedAtMostOnceInTenMinutes() {
        assertTrue(PairWatch.gapPassed(0, 5))
        assertFalse(PairWatch.gapPassed(1_000, 1_000 + 10 * 60_000L - 1))
        assertTrue(PairWatch.gapPassed(1_000, 1_000 + 10 * 60_000L))
    }
}
