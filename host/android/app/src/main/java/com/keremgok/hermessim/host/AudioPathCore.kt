// HermesSIM host. Copyright (C) 2026 Kerem Gök. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import com.google.protobuf.ByteString
import com.keremgok.hermessim.wire.AudioReport
import com.keremgok.hermessim.wire.Candidate
import com.keremgok.hermessim.wire.CandidateKind
import com.keremgok.hermessim.wire.Code
import com.keremgok.hermessim.wire.OpenAudioPath

/** The rules of a call's audio paths (protocol/README.md "Call audio"). Pure (AudioPathCoreTest). */
object AudioPathCore {
    enum class Via { BLUETOOTH, INTERNET }

    const val MAX_CANDIDATES = 4
    const val LOSS_MIN = 5
    const val LOSS_MAX = 30

    /** Why an OpenAudioPath can't be taken: its code and the field at fault, or null. */
    fun refusal(o: OpenAudioPath): Pair<Code, Int>? =
        when {
            o.audioId.size() != 16 -> {
                Code.CODE_BAD_VALUE to OpenAudioPath.AUDIO_ID_FIELD_NUMBER
            }

            o.key.size() != 32 -> {
                Code.CODE_BAD_VALUE to OpenAudioPath.KEY_FIELD_NUMBER
            }

            o.candidatesCount !in 1..MAX_CANDIDATES || !o.candidatesList.all(::valid) ||
                o.candidatesList.count { it.kind == CandidateKind.CANDIDATE_KIND_RELAY } > 1 -> {
                Code.CODE_BAD_VALUE to OpenAudioPath.CANDIDATES_FIELD_NUMBER
            }

            else -> {
                null
            }
        }

    private fun valid(c: Candidate) =
        (c.address.size() == 4 || c.address.size() == 16) && c.port in 1..65535 &&
            c.kind in setOf(CandidateKind.CANDIDATE_KIND_DIRECT, CandidateKind.CANDIDATE_KIND_RELAY, CandidateKind.CANDIDATE_KIND_LAN)

    /**
     * A probe's way, best first (protocol/README.md "Local network"): to one of the phone's local network
     * addresses 0, another direct way 1, through a relay 2.
     */
    fun rank(
        toLan: Boolean,
        relayed: Boolean,
    ): Int =
        when {
            relayed -> 2
            toLan -> 0
            else -> 1
        }

    /** The phone brought only local network candidates: the path needs no TURN server. */
    fun lanOnly(phone: List<Candidate>): Boolean = phone.isNotEmpty() && phone.all { it.kind == CandidateKind.CANDIDATE_KIND_LAN }

    /** The host's own addresses that can be LAN candidates: its private IPv4 ones (its Wi-Fi and its hotspot). */
    fun lanAddresses(all: List<ByteArray>): List<ByteArray> = all.filter(::privateV4).distinctBy { it.toList() }

    /**
     * The candidates the host answers with: LAN ones only to a phone that brought LAN ones itself (an older phone
     * knows no such kind), first, and never more than [MAX_CANDIDATES] in all (a phone refuses an answer with more).
     */
    fun answer(
        phone: List<Candidate>,
        lan: List<Candidate>,
        internet: List<Candidate>,
    ): List<Candidate> {
        val net = internet.take(MAX_CANDIDATES)
        if (phone.none { it.kind == CandidateKind.CANDIDATE_KIND_LAN }) return net
        return lan.take(MAX_CANDIDATES - net.size) + net
    }

    /**
     * The ranges a TURN server refuses as peers (its denied-peer-ip list and multicast), as prefix and bit count. One
     * refused address fails a whole CreatePermission, so these are never asked for.
     */
    private val notRelayed: Map<Int, List<Pair<ByteArray, Int>>> =
        mapOf(
            4 to
                listOf(
                    bytes(0) to 8,
                    bytes(10) to 8,
                    bytes(100, 64) to 10,
                    bytes(127) to 8,
                    bytes(169, 254) to 16,
                    bytes(172, 16) to 12,
                    bytes(192, 168) to 16,
                    bytes(224) to 3,
                ),
            16 to
                listOf(
                    ByteArray(16) to 128,
                    ByteArray(16).also { it[15] = 1 } to 128,
                    bytes(0xFC) to 7,
                    bytes(0xFE, 0x80) to 10,
                    bytes(0xFF) to 8,
                ),
        )

    private val v4Mapped = bytes(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF, 0xFF)

    /**
     * A peer address the TURN server lets the relay reach: a global one. Private, shared, loopback, link-local and
     * multicast addresses are not; an IPv4-mapped IPv6 address counts as its IPv4 address.
     */
    fun relayable(raw: ByteArray): Boolean {
        val a = if (raw.size == 16 && within(raw, v4Mapped, 96)) raw.copyOfRange(12, 16) else raw
        val denied = notRelayed[a.size] ?: return false
        return denied.none { (prefix, bits) -> within(a, prefix, bits) }
    }

    /** The first [bits] bits of [a] equal those of [prefix] (shorter than [a]: the rest is zero). */
    private fun within(
        a: ByteArray,
        prefix: ByteArray,
        bits: Int,
    ): Boolean {
        val whole = bits / 8
        for (i in 0 until whole) if (a[i] != prefix.getOrElse(i) { 0 }) return false
        val rest = bits % 8
        if (rest == 0) return true
        val mask = (0xFF shl (8 - rest)) and 0xFF
        return (a[whole].toInt() and mask) == (prefix.getOrElse(whole) { 0 }.toInt() and mask)
    }

    private fun bytes(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }

    /** 10/8, 172.16/12 and 192.168/16: the addresses a Wi-Fi network or the host's hotspot hands out. */
    private fun privateV4(a: ByteArray): Boolean {
        if (a.size != 4) return false
        val b0 = a[0].toInt() and 0xFF
        val b1 = a[1].toInt() and 0xFF
        return b0 == 10 || (b0 == 172 && b1 in 16..31) || (b0 == 192 && b1 == 168)
    }

    /** A candidate to offer: an IPv4 or IPv6 [address] and its [port]. */
    fun candidate(
        kind: CandidateKind,
        address: ByteArray,
        port: Int,
    ): Candidate {
        require(address.size == 4 || address.size == 16) { "an address of ${address.size} bytes" }
        return Candidate
            .newBuilder()
            .setKind(kind)
            .setAddress(ByteString.copyFrom(address))
            .setPort(port)
            .build()
    }

    /**
     * The way the phone's latest audio packet came ([AudioRouter]). A call starts with none, so the caller's audio
     * starts on Bluetooth: one kept from the call before sent a new call's ringback on a path the phone was not yet
     * listening on, and the phone gave that path up after 3 s (16 Dec 2026).
     */
    class LatestWay {
        @Volatile var via: Via? = null
            private set

        /** A packet came from [from]: true when that is a change. */
        fun packet(from: Via): Boolean {
            if (via == from) return false
            via = from
            return true
        }

        fun callStarted() {
            via = null
        }
    }

    /** The host takes an allocation only when the phone brought no relay: a path has at most one. */
    fun hostRelays(phone: List<Candidate>): Boolean = phone.none { it.kind == CandidateKind.CANDIDATE_KIND_RELAY }

    /** The phone can be reached only over IPv6: the host's relay must be IPv6 too. */
    fun wantsIpv6(phone: List<Candidate>): Boolean = phone.isNotEmpty() && phone.all { it.address.size() == 16 }

    /**
     * Where the caller's audio goes: the internet path while Bluetooth is [choked] ([Choke]); else the way the phone's
     * latest packet came, while it is still there; else Bluetooth, else the internet path; null with neither.
     */
    fun via(
        last: Via?,
        bluetooth: Boolean,
        internet: Boolean,
        choked: Boolean = false,
    ): Via? {
        val up = { v: Via -> if (v == Via.BLUETOOTH) bluetooth else internet }
        return when {
            choked && internet -> Via.INTERNET
            last != null && up(last) -> last
            bluetooth -> Via.BLUETOOTH
            internet -> Via.INTERNET
            else -> null
        }
    }

    /** The encoder's expected loss from the phone's report, 5 to 30 percent; null when the report counted nothing. */
    fun loss(r: AudioReport): Int? {
        val all = r.received.toLong() + r.lost
        if (all == 0L) return null
        return (r.lost * 100L / all).toInt().coerceIn(LOSS_MIN, LOSS_MAX)
    }

    /** The host's own counters, apart from the daemon's. */
    data class Local(
        val droppedSent: Long,
        val sendErrors: Long,
        val skippedBytes: Long,
    )

    /**
     * The host's report for the time since the last one: the daemon's AUDIO? totals [now] against [before], and the
     * host's own counters. A total that went down started again (a new call): it counts from zero.
     */
    fun report(
        before: Map<String, Long>,
        now: Map<String, Long>,
        localBefore: Local,
        local: Local,
    ): AudioReport {
        fun d(key: String) = since(before[key] ?: 0, now[key] ?: 0)
        return AudioReport
            .newBuilder()
            .setReceived(d("recv").toInt())
            .setLost((d("plc") + d("fec")).toInt())
            .setLate(d("late").toInt())
            .setDroppedSent((d("txdrop") + since(localBefore.droppedSent, local.droppedSent)).toInt())
            .setSendErrors(since(localBefore.sendErrors, local.sendErrors).toInt())
            .setSkippedBytes(since(localBefore.skippedBytes, local.skippedBytes).toInt())
            .build()
    }

    private fun since(
        before: Long,
        now: Long,
    ) = if (now >= before) now - before else now

    /**
     * Bluetooth that stops taking the caller's audio: [DROPS] frames dropped within [WINDOW_MS] choke it for [HOLD_MS],
     * and the caller's audio goes over the internet path meanwhile (two calls on 26 Nov 2026 lost 18-26% of it while the
     * Bluetooth writes blocked 3.5 s of every 5 s and the internet path was ready). After the hold Bluetooth is tried
     * again; a new choke holds again. [dropped] has one caller, the audio router's thread.
     */
    class Choke {
        // null: no drop counted yet (a Long.MIN_VALUE start overflowed now - start and never opened a new window)
        private var windowStart: Long? = null
        private var drops = 0

        @Volatile private var until = Long.MIN_VALUE

        /** One frame Bluetooth had no room for at [now]; true when this drop starts a choke. */
        fun dropped(now: Long): Boolean {
            val start = windowStart
            if (start == null || now - start > WINDOW_MS) {
                windowStart = now
                drops = 0
            }
            drops++
            if (drops < DROPS || choked(now)) return false
            until = now + HOLD_MS
            drops = 0
            return true
        }

        fun choked(now: Long): Boolean = now < until

        fun reset() {
            until = Long.MIN_VALUE
            drops = 0
            windowStart = null
        }

        companion object {
            const val DROPS = 5
            const val WINDOW_MS = 1_000L
            const val HOLD_MS = 10_000L
        }
    }
}
