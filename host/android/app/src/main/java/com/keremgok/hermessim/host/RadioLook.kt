// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import android.util.Log

/**
 * One look at the Bluetooth stack: who scans ([LinkRadio.scans]) and what the chip did with a link's last seconds
 * ([HciRing]). Taken at a call's end and, on MediaTek hosts, once a link serves ([linkLook]); a call's numbers carry it.
 */
object RadioLook {
    private const val TAG = "HermesSimHost"

    // Where Android writes the record, and where Samsung's does (a Galaxy A13 on Android 14, 11 Nov 2026)
    private const val RINGS = "/data/misc/bluetooth/logs/btsnooz_hci.log /data/log/bt/btsnooz_hci.log"
    private const val MARK = "@ring"

    /** [scans]; how the chip sent the busiest link's last seconds, as numbers and in words; what that link agreed. */
    class Look(
        val scans: String,
        val sending: HciRing.Sending?,
        val hci: String,
        val link: String,
    )

    @Volatile private var links: Map<Int, HciRing.Link> = emptyMap()

    @Volatile private var buffers = ""

    // [HciRing.chip], kept: the chip's answers leave the record with time
    @Volatile private var chip = ""

    // [HciRing.longestIn], the most seen since the app started
    @Volatile private var longestIn = 0

    @Volatile private var linkLooked = false
    private val mediatek: Boolean by lazy {
        LinkRadio.isMediatek(listOf(Compat.soc(), Compat.prop("ro.board.platform"), android.os.Build.HARDWARE))
    }

    /** A new link: what an earlier one agreed no longer holds, and it gets its own look. */
    fun forget() {
        links = emptyMap()
        linkLooked = false
    }

    /**
     * One root command, two seconds or three: the Bluetooth dump's scanner list, then the record of the chip's traffic
     * that the same dump has just written ([HciRing]). Only numbers leave here. Asked at a call's end and by [linkLook],
     * never during a call: the dump runs inside the Bluetooth stack. Never throws.
     */
    fun look(): Look =
        runCatching {
            val r =
                Root.sh(
                    "dumpsys bluetooth_manager | sed -n '/GATT Scanner Map/,/GATT Advertiser Map/p;/Le scan:/p' | head -c 16000; " +
                        "echo; echo $MARK; f=\$(ls -t $RINGS 2>/dev/null | head -1); if [ -n \"\$f\" ]; then echo age \$(( \$(date +%s) - \$(stat -c %Y \$f) )); base64 \$f | head -c 8000000; " +
                        "else echo none; ls /data/misc/bluetooth/logs /data/log/bt 2>&1 | head -12; fi",
                    3_000,
                )
            val scans = LinkRadio.scans(r.out.substringBefore("\n$MARK\n"))
            val rest = r.out.substringAfter("\n$MARK\n", "")
            when {
                rest.isEmpty() -> Look(scans, null, "no answer", "")

                // No such file on this phone: what its Bluetooth keeps instead, by name (a folder listing, no content)
                !rest.startsWith("age ") -> Look(scans, null, "no record file (${otherFiles(rest)})", "")

                else -> fromRecord(scans, rest)
            }
        }.getOrElse {
            Log.w(TAG, "BLE look failed: $it")
            Look("", null, "failed: ${it.javaClass.simpleName}", "")
        }

    private fun otherFiles(rest: String): String =
        rest
            .lines()
            .drop(1)
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "timeout" }
            .joinToString(" ")
            .take(200)

    /** [rest]: "age N", then the record file in base64. */
    private fun fromRecord(
        scans: String,
        rest: String,
    ): Look {
        val age =
            rest
                .substringBefore('\n')
                .removePrefix("age ")
                .trim()
                .toLongOrNull() ?: -1
        val b64 = rest.substringAfter('\n').filterNot { it.isWhitespace() }.removeSuffix("timeout")
        val file =
            java.util.Base64
                .getDecoder()
                .decode(b64.take(b64.length - b64.length % 4))
        val (recs, how) = HciFile.read(file)
        val stale = if (age in 0..5) "" else ", written $age s ago"
        if (recs.isEmpty()) return Look(scans, null, "record not readable (${HciFile.probe(file)}$stale)", "")
        links = HciRing.links(recs, links)
        HciRing.buffers(recs).let { if (it.isNotEmpty()) buffers = it }
        HciRing.chip(recs).let { if (it.isNotEmpty()) chip = it }
        longestIn = maxOf(longestIn, HciRing.longestIn(recs, links.keys))
        val s = HciRing.sending(recs)
        val link = linkText(s)
        val layout = if (how.isEmpty()) "" else ", $how"
        return Look(scans, s, (s?.text() ?: "no data sent") + " | ${HciRing.size(recs)}$layout$stale", link.removePrefix(", "))
    }

    /** What the busiest link agreed (or the only one), the chip's room, and how many links share it: its room is divided between them. */
    private fun linkText(s: HciRing.Sending?): String {
        val agreed = s?.let { links[it.handle] } ?: links.values.singleOrNull()
        SmallPackets.learned(agreed)
        return agreed?.text().orEmpty() +
            (if (buffers.isEmpty()) "" else ", chip room $buffers") + (if (links.size > 1) ", ${links.size} links up" else "") +
            (if (chip.isEmpty()) "" else ", chip $chip") + (if (longestIn > 0) ", longest packet in $longestIn B" else "")
    }

    /**
     * The record of the chip's traffic alone, with how it was found, or no records and why. For a pairing that went
     * nowhere ([PairWatch]), never in a call. Where the Bluetooth dump writes no file, the record is in the dump's own
     * text (Android 12 and older, and makers who kept that: a Xiaomi on Android 13 has no file either, 28 Nov 2026):
     * the same entries [HciFile] reads from a Galaxy A13's file, compressed, behind a nine-byte lead. Never throws.
     */
    fun record(): Record =
        runCatching {
            // A file the dump did not just write is another time's record: then the dump's own text, if it has one
            val r =
                Root.sh(
                    "d=\$(dumpsys bluetooth_manager 2>/dev/null); f=\$(ls -t $RINGS 2>/dev/null | head -1); a=999999; " +
                        "[ -n \"\$f\" ] && a=\$(( \$(date +%s) - \$(stat -c %Y \$f) )); " +
                        "if [ \$a -le 60 ]; then echo file \$a; base64 \$f | head -c 8000000; " +
                        "else echo dump; echo \"\$d\" | sed -n '/BEGIN:BTSNOOP_LOG_SUMMARY/,/END:BTSNOOP_LOG_SUMMARY/p' | head -c 3000000; fi",
                    12_000,
                )
            readRecord(r.out.substringBefore('\n'), r.out.substringAfter('\n', ""))
        }.getOrElse { Record(emptyList(), "failed: ${it.javaClass.simpleName}") }

    /** [first]: "file N" (the record file, N s old) or "dump" (the dump's text); [body]: the rest of the answer, in base64. */
    private fun readRecord(
        first: String,
        body: String,
    ): Record {
        val dump = first == "dump"
        val b64 =
            (if (dump) body.lines().filterNot { it.startsWith("---") }.joinToString("") else body)
                .filterNot { it.isWhitespace() }
                .removeSuffix("timeout")
        if (!dump && !first.startsWith("file ")) return Record(emptyList(), "no answer")
        if (b64.length < 16) return Record(emptyList(), if (dump) "no record file, none in the dump" else "empty record file")
        val bytes =
            java.util.Base64
                .getDecoder()
                .decode(b64.take(b64.length - b64.length % 4))
        return decodeRecord(dump, first.removePrefix("file ").trim().toLongOrNull() ?: 0, bytes)
    }

    /** [age]: seconds since the record file was written (0 for a dump's text). */
    private fun decodeRecord(
        dump: Boolean,
        age: Long,
        bytes: ByteArray,
    ): Record {
        val file = if (dump) HciFile.FILE_HEAD + bytes else bytes
        val (recs, how) = HciFile.read(file, oldUs = dump && HciFile.dumpInUs(bytes))
        val where =
            (if (dump) "from the dump" else "from the file") + (if (how.isEmpty()) "" else ", $how") +
                (if (age > 5) ", written $age s ago" else "")
        if (recs.isEmpty()) return Record(emptyList(), "record not readable (${HciFile.probe(file)}, $where)")
        val ago = recordEndAgo(dump, bytes, how, recs)
        return Record(
            recs,
            "${HciRing.size(recs)}, $where" +
                if (ago !=
                    null
                ) {
                    ""
                } else {
                    ", times count back from the record's last entry"
                },
            ago ?: 0.0,
        )
    }

    /**
     * How long ago the record's last entry was made, in seconds, or null when that is not known. A file's entries carry
     * the time; a dump's text says it once in its lead.
     */
    private fun recordEndAgo(
        dump: Boolean,
        bytes: ByteArray,
        how: String,
        recs: List<HciRing.Rec>,
    ): Double? {
        val endMs =
            if (dump) {
                HciFile.dumpEndMs(bytes)
            } else if (how.startsWith("old layout")) {
                0
            } else {
                (recs.last().t - HciFile.EPOCH_US) /
                    1000
            }
        val ago = (System.currentTimeMillis() - endMs) / 1000.0
        return if (endMs > 0 && ago > -5 && ago < 86_400) maxOf(0.0, ago) else null
    }

    /** [record]'s answer: the records, how they were found (or why there are none), and how long ago the last one was made (0 = not known). */
    class Record(
        val recs: List<HciRing.Rec>,
        val how: String,
        val endAgo: Double = 0.0,
    )

    /**
     * What a link agreed on (packet length, interval), while the record still holds it: a call's audio pushes that out
     * within seconds. Once per link, 20 s after the phone's Hello ([Relay]), on MediaTek hosts only: theirs is the
     * sending that needs explaining, and a look is a dump inside the Bluetooth stack. It used to run on every full-voice
     * host 6 s after a link came up, which is when a restarted host may be dropping that link or switching Bluetooth off
     * and on to get an iPhone's Hello; an iPhone did not get back to its Redmi Note 9 Pro host over Bluetooth for three
     * minutes after the host updated itself (11 Nov 2026). Nothing shows the look caused it; it no longer runs there.
     * Never in a call. Any thread.
     */
    fun linkLook() {
        if (!mediatek || linkLooked || !VoiceGate.fullVoice || CallRegistry.anyCall()) return
        linkLooked = true
        Thread {
            val l = look()
            Log.i(TAG, "BLE link: ${l.link.ifEmpty { l.hci }}")
            // A look that got no answer says nothing: the next Hello looks again
            if (l.hci.startsWith("no answer") || l.hci.startsWith("failed")) {
                linkLooked = false
                return@Thread
            }
            // Once per version: what the link agreed and what this phone's record keeps need no call to be known
            Diag.event(
                "link_radio",
                org.json
                    .JSONObject()
                    .put("what", "agreed")
                    .put("hci_link", l.link)
                    .put("hci", l.hci)
                    .put("bt_scans", l.scans)
                    .put("phy", LinkRadio.inUse),
                withLog = false,
                onceFor = Diag.version(),
            )
        }.apply { isDaemon = true }.start()
    }
}
