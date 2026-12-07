// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.keremgok.hermessim.wire.HotspotUsage
import java.time.LocalDate
import java.time.YearMonth

/**
 * Data shared through the hotspot, counted on the host from the hotspot interface's kernel byte counters
 * (read by hermessimd: sysfs needs root). Polled once a minute and only while the hotspot is on, so the
 * cost is two small file reads per minute. Counters restart when the interface comes back up: a value
 * lower than the last one is treated as a fresh counter.
 */
object DataUsage {
    private const val TAG = "HermesSimHost"
    private const val POLL_MS = 60_000L
    private val main = Handler(Looper.getMainLooper())
    private lateinit var app: Context

    @Volatile private var ifaces: List<String> = emptyList()
    private var onUpdate: (() -> Unit)? = null

    private val prefs get() = app.getSharedPreferences("usage", Context.MODE_PRIVATE)

    fun init(
        ctx: Context,
        updated: () -> Unit,
    ) {
        app = ctx.applicationContext
        onUpdate = updated
    }

    /** The hotspot's next start ends a call pause (HotspotPause): its session numbers carry on instead of restarting. */
    @Volatile private var continuing = false

    fun continueSession() {
        continuing = true
    }

    /** Wi-Fi tethering interfaces changed (from Hotspot's tethering callback). */
    fun tetheringChanged(wifiIfaces: List<String>) {
        if (!::app.isInitialized) return
        val wasOn = ifaces.isNotEmpty()
        ifaces = wifiIfaces
        if (!wasOn && wifiIfaces.isNotEmpty()) {
            HotspotGuard.up(wifiIfaces.first(), fresh = !continuing)
            if (continuing) {
                continuing = false // back after a call pause: the same session goes on
            } else {
                prefs
                    .edit()
                    .putLong("session_down", 0)
                    .putLong("session_up", 0)
                    .apply()
            }
            wifiIfaces.forEach { forgetLast(it) } // a new session starts from the counter's current value
            main.removeCallbacks(poll)
            main.postDelayed(poll, 5_000)
        } else if (wasOn && wifiIfaces.isEmpty()) {
            main.removeCallbacks(poll)
            Hotspot.clearClients()
            HotspotGuard.down(paused = HotspotPause.paused)
        }
    }

    private val poll =
        object : Runnable {
            override fun run() {
                for (iface in ifaces) {
                    sample(iface)
                    Hotspot.refreshClients(iface)
                }
                if (ifaces.isNotEmpty()) main.postDelayed(this, POLL_MS)
            }
        }

    private fun sample(iface: String) =
        Daemon.query("IFSTATS $iface") { reply ->
            val rx =
                Regex("rx=(\\d+)")
                    .find(reply ?: "")
                    ?.groupValues
                    ?.get(1)
                    ?.toLongOrNull() ?: return@query
            val tx =
                Regex("tx=(\\d+)")
                    .find(reply ?: "")
                    ?.groupValues
                    ?.get(1)
                    ?.toLongOrNull() ?: return@query
            val p = prefs
            // tx on the hotspot interface = data sent to connected devices (their download).
            val down = since(tx, p.getLong("last_tx_$iface", -1))
            val up = since(rx, p.getLong("last_rx_$iface", -1))
            val e = p.edit().putLong("last_rx_$iface", rx).putLong("last_tx_$iface", tx)
            if (down + up > 0) add(p, e, down, up)
            e.apply()
            if (down + up > 0) {
                Log.i(TAG, "hotspot data +${(down + up) / 1024} KiB")
                main.post { onUpdate?.invoke() }
            }
        }

    /** Bytes counted since [last] (-1: none yet, so nothing); a counter below it started again from 0. */
    private fun since(
        now: Long,
        last: Long,
    ): Long =
        when {
            last < 0 -> 0L
            now >= last -> now - last
            else -> now
        }

    /** Adds [down] and [up] to the session, today's and this month's totals, in [e]. */
    private fun add(
        p: android.content.SharedPreferences,
        e: android.content.SharedPreferences.Editor,
        down: Long,
        up: Long,
    ) {
        val day = LocalDate.now().toString()
        val month = YearMonth.now().toString()
        val todayBase = if (p.getString("day", null) == day) p.getLong("today", 0) else 0
        val monthBase = if (p.getString("month_key", null) == month) p.getLong("month", 0) else 0
        e
            .putLong("session_down", p.getLong("session_down", 0) + down)
            .putLong("session_up", p.getLong("session_up", 0) + up)
            .putString("day", day)
            .putLong("today", todayBase + down + up)
            .putString("month_key", month)
            .putLong("month", monthBase + down + up)
    }

    private fun forgetLast(iface: String) =
        Daemon.query("IFSTATS $iface") { reply ->
            val rx =
                Regex("rx=(\\d+)")
                    .find(reply ?: "")
                    ?.groupValues
                    ?.get(1)
                    ?.toLongOrNull() ?: -1
            val tx =
                Regex("tx=(\\d+)")
                    .find(reply ?: "")
                    ?.groupValues
                    ?.get(1)
                    ?.toLongOrNull() ?: -1
            prefs
                .edit()
                .putLong("last_rx_$iface", rx)
                .putLong("last_tx_$iface", tx)
                .apply()
        }

    fun usage(): HotspotUsage {
        if (!::app.isInitialized) return HotspotUsage.getDefaultInstance()
        val p = prefs
        val today = if (p.getString("day", null) == LocalDate.now().toString()) p.getLong("today", 0) else 0
        val month = if (p.getString("month_key", null) == YearMonth.now().toString()) p.getLong("month", 0) else 0
        return HotspotUsage
            .newBuilder()
            .setSessionDown(p.getLong("session_down", 0))
            .setSessionUp(p.getLong("session_up", 0))
            .setToday(today)
            .setMonth(month)
            .build()
    }
}
