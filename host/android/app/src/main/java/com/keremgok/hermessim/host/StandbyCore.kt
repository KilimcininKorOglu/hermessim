// HermesSIM host. Copyright (C) 2026 Kerem Gök. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import com.keremgok.hermessim.wire.Candidate
import com.keremgok.hermessim.wire.Feature

/**
 * The rules of the internet audio path's standby on the host's mobile data (protocol/README.md "Standby"). Pure
 * (StandbyCoreTest).
 */
object StandbyCore {
    /** How often the route in use is asked whether it is alive. */
    const val WATCH_MS = 500L

    /** A standby whose last probe from the phone is older than this is nothing to move to. */
    const val FRESH_MS = 6_000L

    /** The most candidates a standby announces. */
    const val MAX_CANDIDATES = 2

    const val WIFI_GONE = "the host's Wi-Fi is gone"
    const val PHONE_MOVED = "the phone's audio came on the standby"

    /** The phone's Hello says it follows the audio to a standby. */
    fun phoneFollows(features: Long): Boolean = (features and (1L shl Feature.FEATURE_AUDIO_STANDBY.number)) != 0L

    /**
     * A standby is made for this path now (the phone's first audio over it came): the phone follows, the path has
     * internet candidates, and the host's default network is Wi-Fi (on mobile data there is nothing to fall back to).
     */
    fun wanted(
        phoneFollows: Boolean,
        lanOnly: Boolean,
        onWifi: Boolean,
    ): Boolean = phoneFollows && !lanOnly && onWifi

    /**
     * Why the audio moves to the standby now, or null: the route in use stopped answering ([failover], from
     * [FailOver]) or the host's Wi-Fi is gone, and the phone's last probe on the standby came at [heardAt] (0: never),
     * no more than [FRESH_MS] before [now].
     */
    fun move(
        failover: String?,
        wifiGone: Boolean,
        heardAt: Long,
        now: Long,
    ): String? {
        val why = failover ?: WIFI_GONE.takeIf { wifiGone } ?: return null
        return why.takeIf { heardAt > 0 && now - heardAt <= FRESH_MS }
    }

    /** The standby's candidates: its IPv4 address, then its relay, then its IPv6 address, at most [MAX_CANDIDATES]. */
    fun candidates(
        ipv4: Candidate?,
        relay: Candidate?,
        ipv6: Candidate?,
    ): List<Candidate> = listOfNotNull(ipv4, relay, ipv6).take(MAX_CANDIDATES)

    /**
     * The probe asks on the route in use: one waits at a time, and each new ask says whether the one before was
     * answered. One asking thread; answers from the reader thread.
     */
    class Asks {
        @Volatile private var waiting: Int? = null

        @Volatile private var answered = false

        /** A new ask with [id]: whether the one before was answered, null for the first. */
        fun ask(id: Int): Boolean? {
            val before = if (waiting == null) null else answered
            answered = false
            waiting = id
            return before
        }

        /** An answer with [id] came: it counts only for the ask that waits. */
        fun answer(id: Int) {
            if (id == waiting) answered = true
        }
    }
}
