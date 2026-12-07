// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

private typealias Rec = HciRing.Rec

/**
 * How a pairing went between the host's Bluetooth and a phone, read from the record of the chip's traffic ([HciRing]):
 * links coming up and ending (with the chip's reason), pairing messages each way, a pairing that failed and why,
 * encryption starting or failing, whether the host had a key the phone asked for, and every request on the control
 * channel with its outcome: answered, refused (and how), or never answered.
 *
 * Why: a Poco X3 NFC on MIUI 14 accepted an S25 Ultra's pairing every time, the phone subscribed, and its Hello never
 * reached the host app; the phone's link ended 30 s after that write, Bluetooth's own wait for an answer (28 Nov 2026).
 * Both apps' logs stop at the edge of the Bluetooth stack, so neither said which side went silent or why a pairing the
 * host called done did not stick.
 *
 * What leaves here are lines of words and numbers: no address (a phone's addresses are told apart as "address A",
 * "address B"), no key, no value written or read. The record itself keeps only a data packet's first 14 bytes.
 * Pure (HciPairingTest).
 */
object HciPairing {
    private class Entry(
        val t: Long,
        val key: String,
        var text: String,
    ) {
        var n = 1
        var answers = 0
        var outcome = ""
        var last = t

        /** Still without its answer: a single request with no outcome, or a table read whose last request got none. */
        fun waits() = outcome.isEmpty() && (!key.startsWith("table:") || answers < n)
    }

    private val SMP_FAIL =
        mapOf(
            1 to "passkey entry failed",
            2 to "no out-of-band data",
            3 to "authentication requirements",
            4 to "confirm value failed",
            5 to "pairing not supported",
            6 to "encryption key size",
            7 to "command not supported",
            8 to "unspecified reason",
            9 to "repeated attempts",
            0x0a to "invalid parameters",
            0x0b to "key check failed",
            0x0c to "number comparison failed",
            0x0d to "classic pairing in progress",
            0x0e to "key derivation between the two radios not allowed",
            0x0f to "key rejected",
        )
    private val ATT_ERR =
        mapOf(
            0x01 to "invalid handle",
            0x02 to "read not permitted",
            0x03 to "write not permitted",
            0x05 to "insufficient authentication",
            0x06 to "request not supported",
            0x08 to "insufficient authorization",
            0x0a to "attribute not found",
            0x0c to "insufficient key size",
            0x0d to "invalid value length",
            0x0e to "unlikely error",
            0x0f to "insufficient encryption",
            0x11 to "insufficient resources",
            0x12 to "database out of sync",
        )
    private val REASON =
        mapOf(
            0x05 to "authentication failure",
            0x06 to "key missing",
            0x08 to "timeout: the radio lost it",
            0x13 to "the phone ended it",
            0x14 to "the phone ended it (low resources)",
            0x15 to "the phone ended it (power off)",
            0x16 to "the host ended it",
            0x1a to "unsupported feature",
            0x1f to "unspecified error",
            0x22 to "no response in time",
            0x28 to "instant passed",
            0x2a to "transaction collision",
            0x2f to "insufficient security",
            0x3b to "unacceptable link timing",
            0x3d to "encryption check failed",
            0x3e to "never established",
        )
    private val IO =
        mapOf(
            0 to "display only",
            1 to "display and yes/no",
            2 to "keyboard only",
            3 to "no input or output",
            4 to "keyboard and display",
        )
    private val PSM =
        mapOf(
            0x01 to "service lookup",
            0x03 to "RFCOMM: hands-free, phone book, messages",
            0x0f to "network",
            0x11 to "input device",
            0x13 to "input device",
            0x17 to "media control",
            0x19 to "media audio",
            0x1b to "media control",
            0x1f to "control channel",
            0x27 to "enhanced control channels",
        )
    private val DISCOVERY = setOf(0x04, 0x06, 0x08, 0x10)

    /** What the host tells the chip about one link (its number follows the opcode). */
    private val LINK_COMMANDS =
        mapOf(
            0x2019 to "host starts encryption with a stored key",
            0x201a to "host has the key and gives it to the chip",
            0x201b to "host has NO key for this phone",
        )
    private val CLASSIC_COMMANDS =
        mapOf(
            0x040b to "classic: host has the key and gives it to the chip",
            0x040c to "classic: host has NO key for this phone",
            0x0409 to "classic: host accepts the link",
            0x042c to "classic pairing: host confirms",
            0x042d to "classic pairing: host declines",
        )
    private val CLASSIC_EVENTS = mapOf(0x17 to "classic: the chip asks for the key", 0x33 to "classic pairing: confirmation asked")

    /** Control channel opcodes: requests ({at}: the handle asked about), what answers them, and what needs no answer. */
    private val ATT_ASKS =
        mapOf(
            0x02 to "asks for the packet size",
            0x0a to "reads {at}",
            0x0c to "reads {at}",
            0x0e to "reads several values",
            0x20 to "reads several values",
            0x12 to "writes to {at}",
            0x16 to "writes a long value to {at}",
            0x18 to "ends a long write",
            0x1d to "indicates on {at}",
        )
    private val ATT_ANSWERS = setOf(0x03, 0x05, 0x07, 0x09, 0x11, 0x0b, 0x0d, 0x0f, 0x21, 0x13, 0x17, 0x19)
    private val ATT_UNANSWERED = setOf(0x52, 0xd2)
    private val ATT_NOTIFIES = setOf(0x1b, 0x23)

    /** The PSM of enhanced control channels, and the bit that marks their requests apart from the plain channel's in a link's key. */
    private const val PSM_ENHANCED = 0x27
    private const val ENHANCED_SLOT = 0x10000

    /** Signalling messages of the data-channel layer that need only the link and who sent them. */
    private val L2CAP_NOTES =
        mapOf(
            0x15 to "answers the data channel request",
            0x18 to "answers the enhanced channels request",
            0x06 to "closes a data channel",
            0x01 to "rejects a signalling command",
        )
    private val SMP_NOTES = mapOf(8 to "sends its identity key", 0x0a to "sends a signing key")

    private fun hex(v: Int) = "0x%02x".format(v)

    private fun reason(code: Int) = REASON[code]?.let { "$it, ${hex(code)}" } ?: hex(code)

    private fun psmNote(
        psm: Int,
        open: String,
        close: String,
    ) = PSM[psm]?.let { "$open$it$close" }.orEmpty()

    private fun authBits(a: Int) =
        listOfNotNull(
            if (a and 3 ==
                1
            ) {
                "bonding"
            } else {
                "no bonding"
            },
            if (a and 4 != 0) "protected from a man in the middle" else null,
            if (a and 8 != 0) "secure connections" else "legacy pairing",
            if (a and 0x20 != 0) "CT2" else null,
        ).joinToString(", ")

    private fun keys(k: Int) =
        listOfNotNull(
            if (k and 1 !=
                0
            ) {
                "encryption"
            } else {
                null
            },
            if (k and 2 != 0) "identity" else null,
            if (k and 4 != 0) "signing" else null,
            if (k and 8 != 0) "the other radio's key" else null,
        ).joinToString(" + ").ifEmpty { "none" }

    /** What kind of address a phone connected with: [type] is the chip's address type, [a] its six bytes (lowest first). */
    private fun addressKind(
        type: Int,
        a: List<Int>,
    ) = when (type) {
        0 -> {
            "public"
        }

        1 -> {
            when (a[5] and 0xc0) {
                0xc0 -> "random, fixed"
                0x40 -> "random, private (changes)"
                else -> "random, one-time"
            }
        }

        2 -> {
            "private, and the host holds the key that resolves it (public identity)"
        }

        else -> {
            "private, and the host holds the key that resolves it (random identity)"
        }
    }

    /**
     * The last [seconds] of [recs] as lines, oldest first, each led by how long before the record's end it happened
     * ("-31.2 s"); at most [max] (the newest stay, the first line then says how many were left out). Links and
     * addresses are learned from the whole record, so a link that came up earlier is still named. [endAgo]: how many
     * seconds before now the record's last entry was made, when that is known: the times then count back from now,
     * like the steps Android told ([PairWatch]).
     */
    fun lines(
        recs: List<HciRing.Rec>,
        seconds: Int = 120,
        max: Int = 120,
        endAgo: Double = 0.0,
    ): List<String> {
        if (recs.isEmpty()) return emptyList()
        val end = recs.last().t
        val reading = Reading(end - seconds * 1_000_000L)
        recs.forEach(reading::read)
        reading.finish(end)
        val text = collapse(reading.out, end, endAgo)
        return if (text.size <= max) text else listOf("... ${text.size - max + 1} earlier lines left out") + text.takeLast(max - 1)
    }

    /** The same line again and again (a keep-alive written and answered every minute) is its first one and a count. */
    private fun collapse(
        entries: List<Entry>,
        end: Long,
        endAgo: Double,
    ): List<String> {
        val text = ArrayList<String>()
        var same = ""
        var times = 0
        for (e in entries) {
            val body = body(e)
            if (body == same) {
                times++
                continue
            }
            countRepeats(text, times)
            same = body
            times = 1
            text += "-${"%.1f".format(java.util.Locale.ROOT, (end - e.t) / 1e6 + endAgo)} s $body"
        }
        countRepeats(text, times)
        return text
    }

    private fun countRepeats(
        text: MutableList<String>,
        times: Int,
    ) {
        if (times > 1) text[text.size - 1] = text.last() + " (x$times)"
    }

    private fun body(e: Entry): String {
        val count =
            if (e.key.startsWith("table:")) {
                " (${e.n} requests, ${e.answers} answered)"
            } else if (e.n > 1) {
                " (x${e.n})"
            } else {
                ""
            }
        return e.text + count + (if (e.outcome.isEmpty()) "" else ": ${e.outcome}")
    }

    /** What one pass over a record learns: the lines so far in [out], and the links, addresses and open requests behind them. */
    private class Reading(
        private val from: Long,
    ) {
        val out = ArrayList<Entry>()
        private val links = HashMap<Int, String>() // the chip's link number -> "link 1"
        private val classic = HashSet<Int>()
        private val peer = HashMap<Int, List<Int>>() // a link's phone address: compared, never printed
        private val addresses = ArrayList<List<Int>>()
        private val pending = HashMap<Pair<Int, Boolean>, Entry>() // (link, asked by the phone) -> the request waiting
        private val other = HashMap<Int, IntArray>() // data-channel packets per link: in, out
        private val enhanced = HashSet<Int>() // links on which enhanced control channels were opened
        private var linkNo = 0

        private val events: Map<Int, (Rec) -> Unit> =
            mapOf(
                0x3e to ::meta,
                0x08 to ::encryption,
                0x59 to ::encryption,
                0x30 to ::keyRefresh,
                0x05 to ::disconnect,
                0x04 to ::classicLinkAsked,
                0x03 to ::classicUp,
                0x18 to ::keyStored,
                0x36 to ::classicPairingEnded,
                0x06 to ::authFailed,
            )

        private fun letter(a: List<Int>): String {
            var i = addresses.indexOfFirst { it == a || (a.size < 6 && it.take(a.size) == a) }
            if (i < 0 && a.size == 6) {
                addresses += a
                i = addresses.size - 1
            }
            return if (i < 0) "an address not seen before" else "address ${'A' + i % 26}"
        }

        private fun name(h: Int) = links[h] ?: "link ${hex(h)}"

        private fun handle(
            r: Rec,
            at: Int,
        ) = r.u16(at) and 0x0fff

        private fun secs(
            a: Long,
            b: Long,
        ) = "%.1f".format(java.util.Locale.ROOT, (b - a) / 1e6)

        private fun add(
            t: Long,
            key: String,
            text: String,
        ): Entry? {
            if (t < from) return null
            val prev = out.lastOrNull()
            if (prev != null && prev.key == key && key.isNotEmpty()) {
                prev.n++
                prev.last = t
                return prev
            }
            return Entry(t, key, text).also { out += it }
        }

        private fun close(
            h: Int,
            t: Long,
            how: String,
        ) {
            for (slot in intArrayOf(h, h or ENHANCED_SLOT)) {
                for (fromPhone in booleanArrayOf(true, false)) {
                    pending.remove(slot to fromPhone)?.let { if (it.waits()) it.outcome = "NO ANSWER: $how ${secs(it.last, t)} s later" }
                }
            }
        }

        fun read(r: Rec) {
            when (r.kind) {
                1 -> command(r)
                4 -> event(r)
                2 -> if (r.starts && r.d.size >= 9) data(r)
            }
        }

        /** Requests still unanswered when the record ends, and the data-channel packets counted on links still up. */
        fun finish(end: Long) {
            for ((k, e) in pending) {
                if (e.waits()) {
                    e.outcome =
                        "NO ANSWER in the ${secs(e.last, end)} s the record goes on" +
                        if (k.first and 0xffff !in links) "" else " (link still up)"
                }
            }
            for ((h, n) in other) {
                if (n[0] + n[1] >
                    0
                ) {
                    out += Entry(end, "", "${name(h)}: ${n[0]} packets in and ${n[1]} out on data channels so far")
                }
            }
        }

        // ---- what the host told the chip

        private fun command(r: Rec) {
            val op = r.u16(0)
            val h = handle(r, 3)
            LINK_COMMANDS[op]?.let { add(r.t, "", "${name(h)}: $it") }
            CLASSIC_COMMANDS[op]?.let { add(r.t, "", it) }
            when (op) {
                0x0406 -> add(r.t, "", "${name(h)}: host asks the chip to end it (${reason(r.u8(5))})")
                0x0405 -> add(r.t, "", "classic: host connects to ${letter((3..8).map(r::u8))}")
            }
        }

        // ---- what the chip told the host

        private fun event(r: Rec) {
            val code = r.u8(0)
            val text = CLASSIC_EVENTS[code]
            if (text != null) add(r.t, "", text) else events[code]?.invoke(r)
        }

        private fun meta(r: Rec) {
            when (r.u8(2)) {
                0x01, 0x0a, 0x29 -> {
                    leUp(r)
                }

                0x05 -> {
                    val fresh = (5..14).all { r.u8(it) == 0 }
                    add(
                        r.t,
                        "",
                        "${name(
                            handle(r, 3),
                        )}: phone starts encryption with ${if (fresh) "a new or secure-connections key" else "a stored legacy key"}",
                    )
                }
            }
        }

        private fun leUp(r: Rec) {
            val h = handle(r, 4)
            if (r.u8(3) != 0) {
                add(r.t, "", "LE link failed to come up (${reason(r.u8(3))})")
                return
            }
            close(h, r.t, "a new link took its number")
            links[h] = "link ${++linkNo}"
            classic.remove(h)
            val a = (8..13).map(r::u8)
            peer[h] = a
            add(
                r.t,
                "",
                "${name(
                    h,
                )} up (LE, host is ${if (r.u8(6) == 1) "peripheral" else "central"}), phone's ${letter(a)}: ${addressKind(r.u8(7), a)}",
            )
        }

        private fun encryption(r: Rec) {
            val h = handle(r, 3)
            add(
                r.t,
                "",
                if (r.u8(2) !=
                    0
                ) {
                    "${name(h)}: encryption FAILED (${reason(r.u8(2))})"
                } else {
                    "${name(h)}: encryption ${if (r.u8(5) != 0) "on" else "off"}"
                },
            )
        }

        private fun keyRefresh(r: Rec) {
            add(r.t, "", "${name(handle(r, 3))}: key refreshed${if (r.u8(2) != 0) " FAILED (${reason(r.u8(2))})" else ""}")
        }

        private fun disconnect(r: Rec) {
            if (r.u8(2) != 0) return
            val h = handle(r, 3)
            close(h, r.t, "the link ended")
            add(r.t, "", "${name(h)} down (${reason(r.u8(5))})")
            other.remove(h)?.let {
                if (it[0] + it[1] >
                    0
                ) {
                    add(r.t, "", "${name(h)}: ${it[0]} packets in and ${it[1]} out on data channels while it was up")
                }
            }
            links.remove(h)
            classic.remove(h)
            peer.remove(h)
            enhanced.remove(h)
        }

        private fun classicLinkAsked(r: Rec) {
            add(r.t, "", "classic: ${letter((2..7).map(r::u8))} asks for a link")
        }

        private fun classicUp(r: Rec) {
            if (r.u8(2) != 0) {
                add(r.t, "", "classic link failed to come up (${reason(r.u8(2))})")
                return
            }
            val h = handle(r, 3)
            links[h] = "link ${++linkNo}"
            classic += h
            val a = (5..10).map(r::u8)
            peer[h] = a
            add(r.t, "", "${name(h)} up (classic), phone's ${letter(a)}")
        }

        private fun keyStored(r: Rec) {
            add(r.t, "", "classic: a new key is stored (type ${r.u8(24)})")
        }

        private fun classicPairingEnded(r: Rec) {
            add(r.t, "", "classic pairing ${if (r.u8(2) == 0) "done" else "FAILED (${reason(r.u8(2))})"}")
        }

        private fun authFailed(r: Rec) {
            if (r.u8(2) != 0) add(r.t, "", "${name(handle(r, 3))}: authentication FAILED (${reason(r.u8(2))})")
        }

        // ---- data packets, by the channel they travel on

        private fun data(r: Rec) {
            val h = r.handle
            val who = if (r.fromChip) "phone" else "host"
            val code = r.u8(8)
            when (val cid = r.u16(6)) {
                6, 7 -> smp(r, h, code, "${name(h)}${if (cid == 7) " (pairing over the classic radio)" else ""}: $who")
                4 -> att(r, h, 0, who)
                5 -> signalling(r, h, code, who)
                1 -> classicChannel(r, h, code, who)
                else -> otherChannel(r, h, cid, who)
            }
        }

        /**
         * A data channel. An enhanced control channel carries the same requests behind a two-byte length: a packet that
         * is exactly that long on a link where such channels were opened is read as one; any other is counted.
         */
        private fun otherChannel(
            r: Rec,
            h: Int,
            cid: Int,
            who: String,
        ) {
            if (cid < 0x40) return
            if (h in enhanced && r.d.size >= 11 && r.u16(8) + 2 == r.u16(4)) {
                att(r, h, 2, who)
            } else if (r.t >= from) {
                other.getOrPut(h) { IntArray(2) }[if (r.fromChip) 0 else 1]++
            }
        }

        private fun classicChannel(
            r: Rec,
            h: Int,
            code: Int,
            who: String,
        ) {
            if (code == 0x02) add(r.t, "", "${name(h)}: $who opens PSM ${hex(r.u16(12))}${psmNote(r.u16(12), " (", ")")}")
        }

        private fun signalling(
            r: Rec,
            h: Int,
            code: Int,
            who: String,
        ) {
            val l = "${name(h)}: $who"
            L2CAP_NOTES[code]?.let { add(r.t, "", "$l $it") }
            when (code) {
                0x14 -> {
                    add(r.t, "", "$l opens a data channel (PSM ${hex(r.u16(12))})")
                }

                0x17 -> {
                    if (r.u16(12) == PSM_ENHANCED) enhanced += h
                    add(r.t, "", "$l opens enhanced channels (PSM ${hex(r.u16(12))}${psmNote(r.u16(12), ": ", "")})")
                }
            }
        }

        // ---- pairing messages

        /** [l]: the line's lead, link and sender. */
        private fun smp(
            r: Rec,
            h: Int,
            code: Int,
            l: String,
        ) {
            SMP_NOTES[code]?.let { add(r.t, "", "$l $it") }
            when (code) {
                1, 2 -> pairingExchange(r, l, code)
                3, 4, 0x0c, 0x0d, 0x0e -> add(r.t, "values:$h", "${name(h)}: pairing values exchanged")
                5 -> add(r.t, "", "$l: pairing FAILED (${SMP_FAIL[r.u8(9)] ?: "reason"}, ${hex(r.u8(9))})")
                6, 7 -> add(r.t, "enc:$h:${if (r.fromChip) "phone" else "host"}", "$l sends an encryption key")
                9 -> identityAddress(r, h, l)
                0x0b -> add(r.t, "", "$l asks for security (${authBits(r.u8(9))})")
            }
        }

        private fun pairingExchange(
            r: Rec,
            l: String,
            code: Int,
        ) {
            val wants = if (code == 1 && r.d.size > 13) ", wants keys: ${keys(r.u8(13))}" else ""
            add(
                r.t,
                "",
                "$l: pairing ${if (code == 1) "request" else "response"} (${IO[r.u8(9)] ?: hex(r.u8(9))}, ${authBits(r.u8(11))}$wants)",
            )
        }

        private fun identityAddress(
            r: Rec,
            h: Int,
            l: String,
        ) {
            val a = (10 until minOf(16, r.d.size)).map(r::u8)
            val same = peer[h]?.let { a.isNotEmpty() && it.take(a.size) == a }
            add(r.t, "", "$l sends its identity address (${if (r.u8(9) == 0) "public" else "random, fixed"}): ${whose(r, a, same)}")
        }

        private fun whose(
            r: Rec,
            a: List<Int>,
            same: Boolean?,
        ) = when {
            !r.fromChip -> "its own"
            same == true -> "the one it connected with"
            else -> "not the one it connected with, ${letter(a)}"
        }

        // ---- the control channel (ATT): a request becomes a line and waits in [pending] for its answer, which becomes that
        // line's outcome; reading the table of services is many requests and one line

        /**
         * [off]: 0 on the control channel itself, 2 on an enhanced one (the packet starts with its length). Those are told
         * apart in the line, and their requests wait apart from the plain channel's (all enhanced channels of a link
         * together: which one a packet came on is not told the same way in both directions).
         */
        private fun att(
            r: Rec,
            h: Int,
            off: Int,
            who: String,
        ) {
            val op = r.u8(8 + off)
            val slot = if (off == 0) h else h or ENHANCED_SLOT
            val l = "${name(h)}${if (off == 0) "" else " (enhanced channel)"}: $who"
            val at = r.u16(9 + off)
            when {
                op == 0x01 -> refusal(r, slot, off, l)
                op in DISCOVERY -> ask(r, slot, "table:$slot:${r.fromChip}", "$l reads the table of services")
                op in ATT_ASKS -> ask(r, slot, "", "$l ${ATT_ASKS.getValue(op).replace("{at}", at.toString())}")
                op in ATT_ANSWERS -> answer(r, slot, l, "answered")
                op == 0x1e -> answer(r, slot, l, "confirmed")
                op in ATT_UNANSWERED -> add(r.t, "cmd:$slot:${r.fromChip}:$at", "$l writes to $at without asking for an answer")
                op in ATT_NOTIFIES -> add(r.t, "note:$slot:${r.fromChip}:$at", "$l notifies on $at")
            }
        }

        private fun ask(
            r: Rec,
            h: Int,
            key: String,
            text: String,
        ) {
            val k = h to r.fromChip
            val before = pending[k]
            val e = add(r.t, key, text)
            if (before != null && before !== e && before.waits()) before.outcome = "NO ANSWER before the next request"
            if (e != null) pending[k] = e else pending.remove(k)
        }

        private fun answer(
            r: Rec,
            h: Int,
            l: String,
            text: String,
        ) {
            val e = pending[h to !r.fromChip]
            if (e == null) {
                add(r.t, "", "$l answers an earlier request: $text")
                return
            }
            if (e.key.startsWith("table:")) {
                e.answers++
                return
            }
            e.outcome = text
            pending.remove(h to !r.fromChip)
        }

        /** An error answer. The table's end is told by "attribute not found": an answer like any other. */
        private fun refusal(
            r: Rec,
            h: Int,
            off: Int,
            l: String,
        ) {
            val asked = r.u8(9 + off)
            // On an enhanced channel the record's 14 bytes end before the error's code
            val err = if (12 + off < r.d.size) r.u8(12 + off) else -1
            val table = pending[h to !r.fromChip]?.takeIf { it.key.startsWith("table:") }
            val why = if (err < 0) "the record cuts the reason off" else "${ATT_ERR[err] ?: "error"}, ${hex(err)}"
            when {
                table != null && asked in DISCOVERY && (err == 0x0a || err < 0) -> {
                    table.answers++
                }

                table != null -> {
                    table.answers++
                    add(r.t, "", "$l refuses a table request ($why)")
                }

                else -> {
                    answer(r, h, l, "REFUSED ($why)")
                }
            }
        }
    }
}
