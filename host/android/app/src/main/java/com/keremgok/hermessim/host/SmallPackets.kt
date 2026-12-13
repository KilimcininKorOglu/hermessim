// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import android.content.Context
import android.content.SharedPreferences
import android.util.Log

/**
 * Whether this host's Bluetooth link sends in the smallest radio packets, 27 bytes: seen in the chip's record
 * ([RadioLook]), by this run or an earlier one (a call can start before the first look at a new link). A Galaxy A13's
 * chip allows no more, and such a link is the only one whose call audio may go lean ([LeanAudio]).
 */
object SmallPackets {
    private const val TAG = "HermesSimHost"

    private var prefs: SharedPreferences? = null

    @Volatile private var seen: Boolean? = null

    /** adb debug (AUDIO_LEAN): treat this host's link as one of small packets until the app restarts. */
    @Volatile var forced = false

    /** adb debug (AUDIO_LEAN --ez pairs): force two-frame writes on or off. */
    @Volatile var pairsForced: Boolean? = null

    /** adb debug (AUDIO_LEAN --ei pack): force the frames put in one write (0 = as the host decides). */
    @Volatile var packForced: Int? = null

    /** Reads what earlier looks learned about this host's link (HostApp, once). */
    fun init(ctx: Context) {
        val p = ctx.applicationContext.getSharedPreferences("link", Context.MODE_PRIVATE)
        prefs = p
        if (p.contains("small")) seen = p.getBoolean("small", false)
    }

    /**
     * The link sends in small packets. False until a record says so: on every other host a struggling link means the
     * phone is leaving Bluetooth range, and that call belongs on the internet, not on a lower bit rate.
     */
    val small: Boolean get() = forced || seen == true

    /**
     * Two whole frames of call audio a write, on every link that is not one of small packets. A pair is one long radio
     * packet, so one packet a connection slot carries them both and a call needs half as many packets. With 27-byte
     * packets a pair is three or four radio packets and gains nothing, so those links go lean ([LeanAudio]) instead.
     */
    val pairs: Boolean get() = pairsForced ?: !small

    /** Frames put in one write to the phone: 2 with [pairs], else 1. */
    val pack: Int get() = packForced ?: if (pairs) 2 else 1

    /**
     * How many of the queued frames (their sizes in order) go in one write of at most [room] bytes. At least one fits
     * whatever [room]. In [pairs] mode the write stops at [pack] frames once fewer than a pair remain, so steady audio
     * goes out in pairs; a backlog (a pair or more still waiting) keeps sharing the write. Pure (AudioBacklog uses it).
     */
    fun framesForWrite(
        sizes: List<Int>,
        room: Int,
        pairs: Boolean,
        pack: Int,
    ): Int {
        var n = 0
        var frames = 0
        while (frames < sizes.size) {
            val size = sizes[frames]
            if (n != 0 && n + size > room) break
            if (pairs && frames >= pack && sizes.size - frames < pack) break
            n += size
            frames++
        }
        return frames
    }

    /** For a call's numbers: "yes", "no", "?" (no record ever said), "forced". */
    fun text(): String =
        when {
            forced -> "forced"
            seen == null -> "?"
            seen == true -> "yes"
            else -> "no"
        }

    /** A look saw what the link agreed ([RadioLook]); kept across restarts. */
    fun learned(link: HciRing.Link?) {
        val s = link?.small ?: return
        if (s == seen) return
        seen = s
        Log.i(TAG, "BLE link: ${if (s) "small radio packets (27 B) on this host" else "radio packets longer than 27 B on this host"}")
        prefs?.edit()?.putBoolean("small", s)?.apply()
    }
}
