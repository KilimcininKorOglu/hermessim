// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Qualcomm's legacy voice path from a phone's own files, and from its sound card when the files say nothing: a Mi 6
 * (msm8998) on LineageOS 22 whose host sent its hardware inventory on 27 Nov 2026. Test resource
 * sagit-call-controls.txt: the call-audio controls of that card's 4402 (inventory lines, "numid\tname\ttype\tcount\trange").
 */
class AutoProfileTest {
    private val sagit =
        javaClass
            .getResource("/sagit-call-controls.txt")!!
            .readText()
            .lines()
            .mapNotNull {
                it.split('\t').getOrNull(1)
            }.toSet()

    // /proc/asound/pcm on that phone, the streams that matter (MultiMedia3 and the hostless ones have no say here)
    private val sagitPcms = mapOf("MultiMedia1" to 0, "MultiMedia2" to 1, "VoiceMMode1" to 2, "MultiMedia5" to 13, "MultiMedia9" to 27)
    private val stockPaths = """<mixer><path name="incall_music_uplink">
        <ctl name="Incall_Music Audio Mixer MultiMedia9" value="1" /></path>
        <path name="incall_music_uplink2"><ctl name="Incall_Music_2 Audio Mixer MultiMedia9" value="1" /></path></mixer>"""

    private fun build(
        mixers: List<String>,
        pcmIds: List<Int> = emptyList(),
        card: Set<String> = sagit,
        pcms: Map<String, Int> = sagitPcms,
        playback: Map<String, Int> = pcms,
    ) = AutoProfile.qcom("sagit", mixers, pcmIds, { it in card }, { pcms }, { playback })

    @Test fun theMi6OnACustomRomGetsTheCardsOwnRoute() {
        // Its only mixer file names no in-call music route at all
        val (p, said) =
            build(
                listOf(
                    """<mixer><path name="deep-buffer-playback"><ctl name="SLIMBUS_0_RX Audio Mixer MultiMedia1" value="1" /></path></mixer>""",
                ),
            )
        assertTrue(said, p != null)
        val j = p!!.json
        assertEquals("auto/sagit", p.id)
        assertEquals("qcom-legacy", j.getString("router"))
        assertEquals(1, j.getJSONObject("inject").getInt("pcm"))
        assertEquals("Incall_Music Audio Mixer MultiMedia2", j.getJSONObject("inject").getJSONObject("route_by_session").getString("1"))
        assertEquals("Incall_Music_2 Audio Mixer MultiMedia2", j.getJSONObject("inject").getJSONObject("route_by_session").getString("2"))
        assertEquals("MultiMedia1 Mixer VOC_REC_DL", j.getJSONObject("capture").getString("route"))
        assertEquals("", j.getJSONObject("capture").getString("rec_config")) // this kernel has no Voc Rec Config
        assertEquals("sound card", j.getString("route_from"))
        assertTrue(said, "from the sound card" in said)
    }

    @Test fun theVendorsPathStillWins() {
        val (p, said) = build(listOf(stockPaths))
        val j = p!!.json
        assertEquals(27, j.getJSONObject("inject").getInt("pcm")) // MultiMedia9 by name
        assertEquals("Incall_Music Audio Mixer MultiMedia9", j.getJSONObject("inject").getJSONObject("route_by_session").getString("1"))
        assertEquals("Incall_Music_2 Audio Mixer MultiMedia9", j.getJSONObject("inject").getJSONObject("route_by_session").getString("2"))
        assertFalse(j.has("route_from"))
        assertFalse(said, "sound card" in said)
        // ... and the PCM the vendor lists for it, when it lists one
        assertEquals(
            40,
            build(listOf(stockPaths), pcmIds = listOf(40))
                .first!!
                .json
                .getJSONObject("inject")
                .getInt("pcm"),
        )
    }

    @Test fun theCardsRouteNeedsItsPlaybackStreamAndItsControls() {
        val none = listOf("<mixer></mixer>")
        // No MultiMedia2 playback: MultiMedia9 is next
        assertEquals(
            27,
            build(none, playback = sagitPcms - "MultiMedia2")
                .first!!
                .json
                .getJSONObject("inject")
                .getInt("pcm"),
        )
        // The front end the vendor lists a PCM for comes first, by that PCM's name
        assertEquals("Incall_Music Audio Mixer MultiMedia5", VendorAudio.kernelRoute(listOf(13), { it in sagit }, sagitPcms))
        // Never MultiMedia1 (the capture front end), listed or not
        assertEquals("Incall_Music Audio Mixer MultiMedia2", VendorAudio.kernelRoute(listOf(0), { it in sagit }, sagitPcms))
        // A card without the controls (Exynos, a newer Qualcomm audio stack): nothing, and it says so
        val (p, said) = build(none, card = setOf("Voice Tx Device Mute", "Voice Rx Device Mute"))
        assertNull(p)
        assertTrue(said, "no incall music control" in said)
        // The route without the second session's, or without the call record route: not built
        assertNull(build(none, card = sagit - "Incall_Music_2 Audio Mixer MultiMedia2").first)
        assertNull(build(none, card = sagit - "MultiMedia1 Mixer VOC_REC_DL").first)
    }

    @Test fun theVolumesThePhonesOwnFilesSetOnItsOutputsAreHeldToo() {
        // The earpiece and the speakers hang on a separate amplifier: the codec's volumes are not on the way
        val paths =
            stockPaths.replace(
                "</mixer>",
                """
            <path name="dmic4"><ctl name="TX_DEC3 Volume" value="84" /></path>
            <path name="handset">
                <ctl name="TERT_MI2S_RX Channels" value="One" />
                <ctl name="TAS256X PLAYBACK VOLUME LEFT" value="51" />
                <ctl name="TAS256X RX MODE LEFT" value="Receiver" />
                <ctl name="TAS256X ASI Left Switch" value="1" />
            </path>
            <path name="voice-handset"><path name="handset" /></path>
            <path name="speaker-right"><ctl name="TAS256X PLAYBACK VOLUME RIGHT" value="52" /><ctl name="EAR PA GAIN" value="G_6_DB" /></path>
            <path name="headset-mic"><ctl name="ADC2 Volume" value="12" /></path>
            <path name="fm-radio"><ctl name="FM Playback Volume" value="9" /></path>
            <path name="headphones"><ctl name="HPHL Volume" value="20" /><ctl name="Missing Volume" value="3" /><ctl name="Zero Volume" value="0" />
                <ctl name="AIF1TX1 Input 1 Volume" value="32" /><ctl name="L Knee Ramp Volume Attenuation" value="2" /><ctl name="AMP Master Volume Mute" value="1" /></path>
            </mixer>""",
            )
        // Output paths only; a plain number above zero; "volume" in the name; no recording side, attenuation, ramp or mute
        assertEquals(
            listOf("TAS256X PLAYBACK VOLUME LEFT", "TAS256X PLAYBACK VOLUME RIGHT", "HPHL Volume", "Missing Volume"),
            VendorAudio.outputVolumes(listOf(paths)),
        )
        // Only those the card has are held, with the codec's own after them
        val card =
            sagit +
                setOf(
                    "TAS256X PLAYBACK VOLUME LEFT",
                    "TAS256X PLAYBACK VOLUME RIGHT",
                    "HPHL Volume",
                    "Zero Volume",
                    "TX_DEC3 Volume",
                    "ADC2 Volume",
                    "RX_RX0 Digital Volume",
                    "EAR PA GAIN",
                )
        val (p, said) = build(listOf(paths), card = card - sagit.filter { "Digital Volume" in it }.toSet() + "RX_RX0 Digital Volume")
        val cc = p!!.json.getJSONObject("call_controls")
        assertEquals(
            setOf("TAS256X PLAYBACK VOLUME LEFT", "TAS256X PLAYBACK VOLUME RIGHT", "HPHL Volume", "RX_RX0 Digital Volume"),
            cc.keys().asSequence().toSet(),
        )
        assertTrue(said, said.endsWith(", 4 host volume controls held at 0 in a call"))
        assertTrue(p.daemonSetLines().contains("SET call TAS256X PLAYBACK VOLUME LEFT=0"))
    }

    @Test fun anAmplifiersOwnStayMutedSwitchIsHeldOnInACall() {
        val card = sagit + setOf("TAS256X PLAYBACK VOLUME LEFT", "SmartPA System Mute")
        val paths =
            stockPaths.replace(
                "</mixer>",
                """<path name="handset"><ctl name="TAS256X PLAYBACK VOLUME LEFT" value="51" /></path></mixer>""",
            )
        // Without the switch on the card, nothing of it is held
        val (plain, _) = build(listOf(paths), card = card - "SmartPA System Mute")
        assertFalse(plain!!.json.getJSONObject("call_controls").has("SmartPA System Mute"))
        // With it, it is held at 1 (on) next to the volumes at 0, and the summary says so
        val (muted, said) = build(listOf(paths), card = card)
        val cc = muted!!.json.getJSONObject("call_controls")
        assertEquals(1, cc.getInt("SmartPA System Mute"))
        assertEquals(0, cc.getInt("TAS256X PLAYBACK VOLUME LEFT"))
        assertTrue(muted.daemonSetLines().contains("SET call SmartPA System Mute=1"))
        assertTrue(said, said.endsWith(", amplifier kept muted in a call (SmartPA System Mute)"))
        // The volumes and the mute are the host's own silence: the daemon keeps them held after the call, each named
        // after its own "SET call" line (a name it does not know is refused)
        val quiet = muted.json.getJSONArray("quiet_controls")
        assertEquals(cc.length(), quiet.length())
        val lines = muted.daemonSetLines()
        assertTrue(lines.contains("SET call.quiet SmartPA System Mute"))
        assertTrue(lines.contains("SET call.quiet TAS256X PLAYBACK VOLUME LEFT"))
        assertTrue(lines.indexOf("SET call.quiet SmartPA System Mute") > lines.indexOf("SET call SmartPA System Mute=1"))
        // The switch alone, with no volume to hold, still makes the call controls
        val (alone, _) = build(listOf(stockPaths), card = sagit + "SmartPA System Mute")
        assertEquals(1, alone!!.json.getJSONObject("call_controls").getInt("SmartPA System Mute"))
    }

    @Test fun aMixerFileWithOversizedOrMissingValuesIsReadWithoutFailing() {
        // A value too long for a number reads as no level; a file with no path at all gives nothing
        val paths = """<mixer><path name="speaker"><ctl name="SPK Volume" value="99999999999999999999999" /><ctl name="AMP Volume" value="7" /></path></mixer>"""
        assertEquals(listOf("AMP Volume"), VendorAudio.outputVolumes(listOf(paths)))
        assertEquals(emptyList<String>(), VendorAudio.outputVolumes(listOf("", "<mixer></mixer>")))
    }

    // A Nokia 3.2's stock files (sdm429, 27 Nov 2026): the first session's route plays MultiMedia2, the second's MultiMedia9
    private val nokiaPaths = """<mixer><path name="incall_music_uplink">
        <ctl name="Incall_Music Audio Mixer MultiMedia2" value="1" /></path>
        <path name="incall_music_uplink2"><ctl name="Incall_Music_2 Audio Mixer MultiMedia9" value="1" /></path></mixer>"""

    @Test fun theSecondSessionsRoutePlaysTheInjectPcmsFrontEnd() {
        val route = { card: Set<String>, session: String ->
            build(
                listOf(nokiaPaths),
                pcmIds = listOf(1),
                card = card,
            ).first!!.json.getJSONObject("inject").getJSONObject("route_by_session").getString(session)
        }
        // One inject PCM, so both sessions play its front end: the card's own second route for it
        assertEquals("Incall_Music Audio Mixer MultiMedia2", route(sagit, "1"))
        assertEquals("Incall_Music_2 Audio Mixer MultiMedia2", route(sagit, "2"))
        assertFalse(build(listOf(nokiaPaths), pcmIds = listOf(1)).first!!.json.has("route_from"))
        // A card without that route keeps the vendor's own (as before)
        assertEquals("Incall_Music_2 Audio Mixer MultiMedia9", route(sagit - "Incall_Music_2 Audio Mixer MultiMedia2", "2"))
        // Both sessions on one front end: the vendor's stands
        assertEquals(
            "Incall_Music_2 Audio Mixer MultiMedia9",
            build(listOf(stockPaths))
                .first!!
                .json
                .getJSONObject("inject")
                .getJSONObject("route_by_session")
                .getString("2"),
        )
    }

    @Test fun theVoiceSessionsPcmsGoToTheDaemonWhenBothAreThere() {
        val lines = { pcms: Map<String, Int> ->
            build(listOf(nokiaPaths), pcmIds = listOf(1), pcms = pcms + ("MultiMedia2" to 1)).first!!.daemonSetLines()
        }
        assertTrue(lines(mapOf("VoiceMMode1" to 2, "VoiceMMode2" to 15)).containsAll(listOf("SET voice.pcm.1 2", "SET voice.pcm.2 15")))
        // One of them alone, or neither: not known (-1), so the slot's session stands; the daemon is told so every time
        for (pcms in listOf(mapOf("VoiceMMode1" to 2), mapOf("VoiceMMode2" to 15), emptyMap())) {
            val l = lines(pcms)
            assertTrue("$pcms", l.contains("SET voice.pcm.1 -1") && l.contains("SET voice.pcm.2 -1"))
        }
        assertEquals(null, voicePcms(mapOf("CS-Voice" to 2, "Voice2" to 15)))
    }

    @Test fun aDaemonThatDoesNotAnswerIsNotACardThatLacksTheControl() {
        // The daemon is being swapped for an update's new one: every question goes unanswered
        val gone = AutoProfile.answering { null }
        assertTrue(runCatching { gone("Voice Tx Device Mute") }.exceptionOrNull() is DaemonGoneException)
        // The same through the profile's own check: an error, not a "missing controls" verdict that ends the try
        val built =
            runCatching {
                AutoProfile.qcom("sagit", listOf(stockPaths), emptyList(), { gone(it).startsWith("OK") }, { sagitPcms }, { sagitPcms })
            }
        assertTrue(built.exceptionOrNull() is DaemonGoneException)
        // An unreadable file is an IOException too, but not the daemon going away: it must not read as one
        assertFalse(java.io.IOException("audio_device.xml: read failed") is DaemonGoneException)
        // An answer, even a refusal, is the daemon speaking
        val answers = AutoProfile.answering { if (it in sagit) "OK 1" else "ERR" }
        assertTrue(answers("Voice Tx Device Mute").startsWith("OK"))
        assertFalse(answers("No Such Control").startsWith("OK"))
    }

    @Test fun theVolumesOfTheAmplifiersThePhonesFilesOnlySetUpAreHeldToo() {
        // A Mi 10T Pro: earpiece and speaker on two Cirrus amplifiers, which its files set up by source and gain and
        // never by volume; the headphones' volumes are the only ones its output paths give a number
        val paths =
            stockPaths.replace(
                "</mixer>",
                """
            <ctl name="PCM Source" value="None" />
            <ctl name="AMP PCM Gain" value="18" />
            <ctl name="RCV PCM Source" value="None" />
            <ctl name="RCV AMP PCM Gain" value="18" />
            <ctl name="RCV DACPCM Source" value="None" />
            <path name="speaker"><ctl name="PCM Source" value="DSP" /><ctl name="RCV PCM Source" value="DSP" /></path>
            <path name="handset"><ctl name="RCV PCM Source" value="DSP" /><ctl name="RCV AMP PCM Gain" value="0" /></path>
            <path name="voice-speaker"><path name="speaker" /><ctl name="TOP AMP PCM Gain" value="14" /></path>
            <path name="headphones"><ctl name="HPHL Volume" value="20" /><ctl name="Left Digital PCM Volume" value="817" /></path>
            </mixer>""",
            )
        assertEquals(listOf("HPHL Volume", "Left Digital PCM Volume"), VendorAudio.outputVolumes(listOf(paths)))
        assertEquals(
            listOf("Digital PCM Volume", "RCV Digital PCM Volume", "TOP Digital PCM Volume", "Left Digital PCM Volume"),
            VendorAudio.amplifierVolumes(listOf(paths)),
        )
        // Only the ones the card has; one both lists name is held once
        val card =
            sagit - sagit.filter { "Digital Volume" in it }.toSet() +
                setOf("HPHL Volume", "Digital PCM Volume", "RCV Digital PCM Volume", "Left Digital PCM Volume", "RX_RX0 Digital Volume")
        val (p, said) = build(listOf(paths), card = card)
        val cc = p!!.json.getJSONObject("call_controls")
        assertEquals(
            setOf("HPHL Volume", "Left Digital PCM Volume", "Digital PCM Volume", "RCV Digital PCM Volume", "RX_RX0 Digital Volume"),
            cc.keys().asSequence().toSet(),
        )
        assertTrue(said, said.endsWith(", 5 host volume controls held at 0 in a call"))
        assertTrue(p.daemonSetLines().containsAll(listOf("SET call RCV Digital PCM Volume=0", "SET call.quiet RCV Digital PCM Volume")))
        // Files that name no such amplifier: nothing of the kind is asked for
        assertEquals(emptyList<String>(), VendorAudio.amplifierVolumes(listOf(stockPaths)))
    }

    @Test fun theHostsOwnVolumesAreHeldSilentInACall() {
        // A Poco X3 NFC's codec: three playback volumes and their mix twins; no call control where the card has none
        val poco =
            sagit +
                setOf(
                    "RX_RX0 Digital Volume",
                    "RX_RX1 Digital Volume",
                    "RX_RX2 Digital Volume",
                    "RX_RX0 Mix Digital Volume",
                    "RX_RX1 Mix Digital Volume",
                    "RX_RX2 Mix Digital Volume",
                    "EAR PA GAIN",
                )
        val (p, said) = build(listOf(stockPaths), card = poco)
        val cc = p!!.json.getJSONObject("call_controls")
        assertEquals(6, cc.length())
        assertEquals(0, cc.getInt("RX_RX0 Digital Volume"))
        assertEquals(0, cc.getInt("RX_RX2 Mix Digital Volume"))
        assertTrue(said, said.endsWith(", 6 host volume controls held at 0 in a call"))
        // They go to the daemon as controls of the call, and count among the controls the profile needs on the card
        assertTrue(p.daemonSetLines().contains("SET call RX_RX0 Digital Volume=0"))
        assertTrue("RX_RX1 Digital Volume" in p.controlNames())
        val (plain, _) = build(listOf(stockPaths), card = sagit - sagit.filter { "Digital Volume" in it }.toSet())
        assertFalse(plain!!.json.has("call_controls"))
        // Nothing to keep silent: no quiet list, and the daemon is told none
        assertFalse(plain.json.has("quiet_controls"))
        assertTrue(plain.daemonSetLines().none { it.startsWith("SET call.quiet") })
    }

    @Test fun onlyTheCodecsPlaybackVolumesAreHeldAndNoMoreThanTwentyFour() {
        // Controls that only look alike stay as they are: a microphone's volume, a gain, a name the list does not know
        val odd =
            setOf(
                "DEC0 Volume",
                "RX_RX3 Digital Volume",
                "RX9 Digital Volume",
                "WSA_RX2 Digital Volume",
                "EAR PA GAIN",
                "SPK PA Digital Volume",
            )
        assertEquals(emptyList<String>(), AutoProfile.hostVolumes(has = { it in odd }))
        // A card that has every name of the list: the first 24 of its 28, none twice
        val all = AutoProfile.hostVolumes(has = { true })
        assertEquals(24, all.size)
        assertEquals(all.size, all.toSet().size)
        assertTrue(all.all { it.endsWith(" Digital Volume") })
    }
}
