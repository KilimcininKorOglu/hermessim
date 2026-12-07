// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Samsung's ABOX call-forwarding route built from a real card and the family's stock mixer paths: a Galaxy A30 (Exynos
 * 7904, stock Android 11) whose host sent its hardware inventory on 29 Nov 2026 (a30-controls.txt), and the call paths
 * as the Galaxy A30s firmware's mixer_paths.xml has them (AndroidDumps corpus; only those lines, written out here).
 * Every expected control value is the index of the route's item in that card's own item list.
 */
class SamsungAboxAutoProfileTest {
    /** Inventory lines ("numid\tname\ttype\tcount\trange|items") as hermessimd answers HAS for them. */
    private fun card(lines: List<String>): (String) -> String? {
        val byName = lines.map { it.split('\t') }.filter { it.size >= 4 }.associateBy { it[1] }
        return { n ->
            byName[n]?.let { c -> "OK count=${c[3]}" + if (c[2] == "enum") " items=${c.getOrElse(4) { "" }}" else "" }
                ?: "ERR no such control"
        }
    }

    private val a30 =
        javaClass
            .getResource("/a30-controls.txt")!!
            .readText()
            .lines()
            .filter { it.isNotBlank() }
    private val paths = """<mixer>
        <ctl name="ABOX NSRC1" value="UAIF0" />
        <ctl name="EP EP On" value="0" />
        <path name="route-cp-tx"><ctl name="ABOX NSRC1" value="UAIF0" /></path>
        <path name="dev-dual-mic"><ctl name="MIC1 MIC1 On" value="1" /></path>
        <path name="incall_nb-handset-mic">
            <path name="route-cp-tx" />
            <path name="dev-dual-mic" />
        </path>
        <path name="call_forwarding_primary">
            <!-- AP Rx -> CP Tx -->
            <ctl name="ABOX UAIF SPK0" value="SIFS0" />
            <ctl name="ABOX NSRC1" value="UAIF1" />
            <ctl name="ABOX Sound Type" value="CALLFWD" />
        </path>
        <path name="call_forwarding_primary-mic">
            <!-- CP Rx -> AP Tx -->
            <ctl name="ABOX SPUS OUT4" value="SIFS2" />
            <ctl name="ABOX SIFS2" value="SPUS OUT4" />
            <ctl name="ABOX NSRC0" value="SIFS2" />
        </path>
    </mixer>"""

    // /proc/asound/pcm on that phone: 00-00..07 RDMA0-7 (playback), 00-08..12 WDMA0-4 (capture)
    private val pcms = (0..7).associate { "RDMA$it" to it } + (0..4).associate { "WDMA$it" to 8 + it }

    private fun build(
        lines: List<String> = a30,
        mixers: List<String> = listOf(paths),
        pcm: Map<String, Int> = pcms,
        volumes: List<String> = VendorAudio.outputVolumes(mixers),
    ) = SamsungAboxAutoProfile.build("a30", card(lines), mixers, { pcm }, volumes)

    private fun controls(p: Profile) = p.json.getJSONObject("call_controls")

    @Test fun thePathsAreTakenAsAndroidAppliesThem() {
        assertEquals(
            listOf("ABOX UAIF SPK0" to "SIFS0", "ABOX NSRC1" to "UAIF1", "ABOX Sound Type" to "CALLFWD"),
            SamsungAboxAutoProfile.expand(paths, "call_forwarding_primary"),
        )
        assertEquals(
            listOf("ABOX SPUS OUT4" to "SIFS2", "ABOX SIFS2" to "SPUS OUT4", "ABOX NSRC0" to "SIFS2"),
            SamsungAboxAutoProfile.expand(paths, "call_forwarding_primary-mic"),
        )
        // A path that names other paths takes their lines in, in place
        val nested = SamsungAboxAutoProfile.expand(paths, "incall_nb-handset-mic")!!
        assertEquals("ABOX NSRC1" to "UAIF0", nested.first())
        assertNull(SamsungAboxAutoProfile.expand(paths, "no-such-path"))
    }

    @Test fun aPathThatNamesItselfEndsInsteadOfLooping() {
        val loop = """<mixer><path name="loop"><ctl name="A" value="1" /><path name="loop" /></path></mixer>"""
        assertEquals(listOf("A" to "1"), SamsungAboxAutoProfile.expand(loop, "loop")!!.distinct())
    }

    @Test fun buildsOnTheGalaxyA30() {
        val (p, why) = build()
        assertTrue(why, p != null)
        val j = p!!.json
        assertEquals("exynos-abox", j.getString("router"))
        assertEquals(9, j.getJSONObject("capture").getInt("pcm")) // WDMA1
        assertEquals("WDMA1", j.getJSONObject("capture").getString("pcm_name"))
        assertEquals(3, j.getJSONObject("inject").getInt("pcm")) // RDMA3
        val c = controls(p)
        assertEquals(5, c.getInt("ABOX Sound Type")) // VOICE|SPEAKER|HEADSET|BTVOICE|USB|CALLFWD|DEFAULT
        assertEquals(9, c.getInt("ABOX NSRC1")) // …|UAIF0|UAIF1: the route's own uplink source
        assertEquals(3, c.getInt("ABOX NSRC0")) // RESERVED|SIFS0|SIFS1|SIFS2: the downlink into WDMA1
        assertEquals(2, c.getInt("ABOX SPUS OUT4")) // SIFS1|SIFS0|SIFS2: the modem's downlink
        assertEquals(4, c.getInt("ABOX SIFS2")) // SPUS OUT0..7
        assertEquals(1, c.getInt("ABOX UAIF SPK0")) // RESERVED|SIFS0
        assertEquals(1, c.getInt("ABOX SPUS OUT3")) // our stream on the mix the route sends on
        assertEquals(0, c.getInt("ABOX SPUS IN3")) // RDMA|SIFSM
        assertEquals(0, c.getInt("EP EP On"))
        assertEquals(0, c.getInt("HP HP On"))
        assertEquals("g_call_forwarding_enable=true", p.halParams(true))
        assertEquals("g_call_forwarding_enable=false", p.halParams(false))
        assertTrue(p.callVolumeMax) // the recorded downlink passes the phone's call volume
        val lines = p.daemonSetLines()
        assertTrue(
            lines.containsAll(
                listOf("SET capture.pcm 9", "SET inject.pcm 3", "SET call ABOX Sound Type=5", "SET mute.tx -", "SET mute.rx -"),
            ),
        )
        // Only the codec outputs held off stay silent after the call; the route is given back with it, and the
        // daemon is told each after its own "SET call" line
        val quiet = j.getJSONArray("quiet_controls")
        val names = (0 until quiet.length()).map { quiet.getString(it) }
        assertTrue(names.toString(), names.containsAll(listOf("EP EP On", "HP HP On")))
        assertTrue(names.toString(), names.none { it.startsWith("ABOX") })
        assertTrue(lines.indexOf("SET call.quiet EP EP On") > lines.indexOf("SET call EP EP On=0"))
        // The card's voice PCMs are a Qualcomm thing: the daemon is told none are known
        assertTrue(lines.containsAll(listOf("SET voice.pcm.1 -1", "SET voice.pcm.2 -1")))
        assertTrue(why, why.startsWith("Samsung ABOX call forwarding: WDMA1 (pcm 9) <- downlink, RDMA3 (pcm 3) -> uplink"))
    }

    @Test fun theLastLineForAControlWins() {
        val twice =
            paths.replace(
                """<ctl name="ABOX NSRC1" value="UAIF1" />""",
                """<ctl name="ABOX NSRC1" value="UAIF0" /><ctl name="ABOX NSRC1" value="UAIF1" />""",
            )
        assertEquals(9, controls(build(mixers = listOf(twice)).first!!).getInt("ABOX NSRC1"))
    }

    @Test fun aNumberControlTakesTheNumberTheFileSets() {
        val withNumber =
            paths.replace(
                """<ctl name="ABOX Sound Type" value="CALLFWD" />""",
                """<ctl name="ABOX Sound Type" value="CALLFWD" /><ctl name="ABOX Echo Cancellation" value="2" />""",
            )
        assertEquals(2, controls(build(mixers = listOf(withNumber)).first!!).getInt("ABOX Echo Cancellation"))
    }

    @Test fun olderFirmwareNamesTheRouteMaster() {
        val master = paths.replace("call_forwarding_primary", "call_forwarding_master")
        assertTrue(build(mixers = listOf(master)).first != null)
    }

    @Test fun theFirstFileThatHasTheRouteIsUsed() {
        val first = "<mixer><path name=\"other\"><ctl name=\"A\" value=\"1\" /></path></mixer>"
        assertTrue(build(mixers = listOf(first, paths)).first != null)
    }

    @Test fun volumesTheFilesSetAreHeldOffWhenTheCardHasThem() {
        val (p, _) = build(volumes = listOf("Headphone Volume", "No Such Volume"))
        val c = controls(p!!)
        assertEquals(0, c.getInt("Headphone Volume"))
        assertFalse(c.has("No Such Volume"))
        // A volume that is also an enum (more than a number) is not held at 0
        assertFalse(controls(build(volumes = listOf("ABOX Sound Type")).first!!).getInt("ABOX Sound Type") == 0)
    }

    @Test fun theRoutesFileIsTheOneAndroidReadsFirst() {
        val names = listOf("mixer_paths_x.xml", "audio.xml", "mixer_paths.xml").map { File(it) }
        assertEquals(
            listOf("mixer_paths.xml", "mixer_paths_x.xml", "audio.xml"),
            SamsungAboxAutoProfile.mixerFilesFirst(names).map { it.name },
        )
    }

    @Test fun otherPhonesAreNotThisFamily() {
        // No ABOX at all: silent, so the next builder tries
        assertEquals(null to "", SamsungAboxAutoProfile.build("x", { "ERR no such control" }, listOf(paths), { pcms }))
        // ABOX, but the firmware's paths bring the downlink in another way (a newer generation): no profile, and why
        val other = paths.replace("""<ctl name="ABOX NSRC0" value="SIFS2" />""", """<ctl name="ABOX NSRC3" value="SIFS2" />""")
        val (p, why) = build(mixers = listOf(other))
        assertNull(p)
        assertTrue(why, "a generation not built yet" in why)
        // No call-forwarding paths in the file
        val (q, whyQ) = build(mixers = listOf("<mixer></mixer>"))
        assertNull(q)
        assertTrue(whyQ, "no call_forwarding paths" in whyQ)
        // The recording stream is not there by name
        val (r, whyR) = build(pcm = pcms - "WDMA1")
        assertNull(r)
        assertTrue(whyR, "no PCM WDMA1" in whyR)
        assertFalse(build().first!!.json.has("mute"))
    }

    @Test fun aCardOrRouteThatDoesNotMatchGetsNoProfileAndSaysWhy() {
        // The card's sound type has no call-forwarding item
        val noFwd = a30.map { if (it.contains("ABOX Sound Type")) it.replace("CALLFWD", "OTHER") else it }
        val (a, whyA) = build(lines = noFwd)
        assertNull(a)
        assertTrue(whyA, "has no CALLFWD" in whyA)
        // The card is judged before the files are read: its own answer comes first when both are wrong
        val (a2, whyA2) = build(lines = noFwd, mixers = listOf("<mixer></mixer>"))
        assertNull(a2)
        assertTrue(whyA2, "has no CALLFWD" in whyA2)
        // The file's route does not switch the sound type to call forwarding
        val noSwitch = paths.replace("""<ctl name="ABOX Sound Type" value="CALLFWD" />""", "")
        val (b, whyB) = build(mixers = listOf(noSwitch))
        assertNull(b)
        assertTrue(whyB, "don't set ABOX Sound Type=CALLFWD" in whyB)
        // A control the route sets is missing on the card
        val (c, whyC) = build(lines = a30.filterNot { it.contains("\tABOX UAIF SPK0\t") })
        assertNull(c)
        assertTrue(whyC, "no ABOX UAIF SPK0" in whyC)
        // An item the route names is not one of the card's items
        val (d, whyD) = build(mixers = listOf(paths.replace("""value="SIFS0" />""", """value="SIFSX" />""")))
        assertNull(d)
        assertTrue(whyD, "has no SIFSX" in whyD)
        // A number control set to something that is no number
        val text =
            paths.replace(
                """<ctl name="ABOX Sound Type" value="CALLFWD" />""",
                """<ctl name="ABOX Sound Type" value="CALLFWD" /><ctl name="ABOX Echo Cancellation" value="abc" />""",
            )
        val (e, whyE) = build(mixers = listOf(text))
        assertNull(e)
        assertTrue(whyE, "ABOX Echo Cancellation=abc is no number" in whyE)
        // No playback stream that can be put on the mix the route sends on
        val (f, whyF) = build(pcm = pcms - "RDMA3" - "RDMA2")
        assertNull(f)
        assertTrue(whyF, "no playback stream" in whyF)
    }

    @Test fun theSecondPlaybackStreamIsUsedWhenTheFirstIsMissing() {
        val (p, _) = build(pcm = pcms - "RDMA3")
        assertEquals(2, p!!.json.getJSONObject("inject").getInt("pcm"))
        assertEquals(1, controls(p).getInt("ABOX SPUS OUT2"))
    }
}
