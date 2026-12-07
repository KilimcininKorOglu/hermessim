// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The automatic profile for MediaTek's older audio driver ([MtkUsbCallAutoProfile]), against the sound card a Doov
 * R70 (MT6765, Android 14) reported: the lines of its /proc/asound/pcm and the controls of its mixer that matter here,
 * written out (kernel names).
 */
class MtkUsbCallAutoProfileTest {
    private val pcm =
        listOf(
            "00-00: MultiMedia1_PLayback mt-soc-codec-tx-dai-0 :  : playback 1",
            "00-01: MultiMedia1_Capture mt-soc-codec-rx-dai-1 :  : capture 1",
            "00-02: Voice_MD1_PLayback mt-soc-codec-voicemd1-dai-2 :  : playback 1 : capture 1",
            "00-17: Voice_MD2_PLayback mt-soc-codec-voicemd2-dai-17 :  : playback 1 : capture 1",
            "00-26: Voice_USB_PLayback mt-soc-codec-voiceusb-dai-26 :  : playback 1 : capture 1",
            "00-27: Voice_USB_EchoRef mt-soc-codec-voiceusb-echoref-dai-27 :  : playback 1",
        )
    private val card =
        mapOf(
            "Audio_Amp_R_Switch" to "Off|On",
            "Audio_Amp_L_Switch" to "Off|On",
            "Voice_Amp_Switch" to "Off|On",
            "Speaker_Amp_Switch" to "Off|On",
            "Headset_Speaker_Amp_Switch" to "Off|On",
            "Ext_Speaker_Amp_Switch" to "Off|On",
            "Receiver_Speaker_Switch" to "Off|On",
            "USB_Modem_Select" to "md1|md2",
            "USB_Voice_UL_Select" to "primary|usb",
            "USB_Voice_Loopback_Switch" to "Off|On",
            "Codec_ADC_SampleRate" to "",
            "Codec_DAC_SampleRate" to "",
        )

    /** The daemon's HAS answers for [controls]: "OK count=1 items=a|b" for an enum, "OK count=1" for a number. */
    private fun build(
        pcmLines: List<String> = pcm,
        controls: Map<String, String> = card,
    ) = MtkUsbCallAutoProfile.build("r70", { n ->
        controls[n]?.let { if (it.isEmpty()) "OK count=1" else "OK count=1 items=$it" } ?: "ERR no such control"
    }, pcmLines)

    private fun built(controls: Map<String, String> = card): Profile = checkNotNull(build(controls = controls).first)

    @Test fun theR70GetsTheUsbCallStreamBothWays() {
        val (p, said) = build()
        val j = checkNotNull(p).json
        assertEquals("auto/r70", p.id)
        assertEquals("auto", p.source)
        assertEquals("mtk-usbcall", j.getString("router"))
        // One PCM for both directions, the phone's own call stream to wait for, the selector the daemon steps
        assertEquals(26, j.getJSONObject("capture").getInt("pcm"))
        assertEquals(26, j.getJSONObject("inject").getInt("pcm"))
        assertEquals(2, j.getJSONObject("voice_pcm_by_session").getInt("1"))
        assertEquals("USB_Voice_UL_Select", j.getString("uplink_select"))
        // The downlink read on this route has passed the modem's share of the call volume
        assertTrue(p.callVolumeMax)
        // Both SIMs' calls run on the one modem
        assertEquals(1, p.sessionForSlot(0))
        assertEquals(1, p.sessionForSlot(1))
        assertTrue(said, "PCM 26" in said && "6 amplifier switches" in said)
    }

    @Test fun everyAmplifierSwitchIsHeldOffAndTheModemSelectAtMd1() {
        val cc = built().json.getJSONObject("call_controls")
        // The selector is no held control: the daemon writes it step by step
        assertEquals(
            setOf(
                "USB_Modem_Select",
                "Voice_Amp_Switch",
                "Speaker_Amp_Switch",
                "Ext_Speaker_Amp_Switch",
                "Headset_Speaker_Amp_Switch",
                "Audio_Amp_L_Switch",
                "Audio_Amp_R_Switch",
            ),
            cc.keys().asSequence().toSet(),
        )
        assertTrue(cc.keys().asSequence().all { cc.getInt(it) == 0 })
    }

    @Test fun theDaemonIsToldTheStepsTheWatchAndTheRestControls() {
        val l = built().daemonSetLines()
        assertTrue(
            l.toString(),
            l.containsAll(
                listOf(
                    "SET capture.pcm 26",
                    "SET inject.pcm 26",
                    "SET voice.pcm.1 2",
                    "SET voice.pcm.2 -1",
                    "SET uplink.select USB_Voice_UL_Select",
                    "SET watch 100",
                    "SET call USB_Modem_Select=0",
                    "SET call Voice_Amp_Switch=0",
                    "SET voice.rate.play Codec_DAC_SampleRate",
                    "SET voice.rate.rec Codec_ADC_SampleRate",
                    "SET call.quiet Voice_Amp_Switch",
                    "SET call.rest Voice_Amp_Switch",
                    "SET call.rest Audio_Amp_R_Switch",
                ),
            ),
        )
        // Nothing of Qualcomm's: no record route, no device mutes
        assertTrue(l.containsAll(listOf("SET capture -", "SET rec_config -", "SET inject.1 -", "SET mute.tx -", "SET mute.rx -")))
        // The modem select is held like any call control, and is not an output to keep silent
        assertFalse("SET call.quiet USB_Modem_Select" in l)
        assertFalse("SET call.rest USB_Modem_Select" in l)
        // A rest control comes after the line that makes it a call control
        assertTrue(l.indexOf("SET call Voice_Amp_Switch=0") < l.indexOf("SET call.rest Voice_Amp_Switch"))
    }

    /** A daemon that had this profile loses its stepped route, rate controls and watch to a profile of another family. */
    @Test fun aProfileOfAnotherFamilyClearsTheSteppedRoute() {
        val other = Profile("x", JSONObject("""{"capture":{"pcm":0},"inject":{"pcm":23}}"""))
        assertTrue(
            other.daemonSetLines().containsAll(
                listOf(
                    "SET uplink.select -",
                    "SET watch 0",
                    "SET voice.rate.play -",
                    "SET voice.rate.rec -",
                ),
            ),
        )
    }

    /** A codec without one of its rate controls: the other is still given, in its own place. */
    @Test fun aMissingRateControlLeavesTheOtherInItsPlace() {
        val l = built(card - "Codec_DAC_SampleRate").daemonSetLines()
        assertTrue(l.toString(), l.containsAll(listOf("SET voice.rate.play -", "SET voice.rate.rec Codec_ADC_SampleRate")))
    }

    @Test fun everyControlItDrivesIsOneTheFitCheckAsksFor() {
        val names = built().controlNames()
        assertTrue(names.toString(), names.containsAll(listOf("USB_Voice_UL_Select", "Voice_Amp_Switch", "USB_Modem_Select")))
    }

    @Test fun aCardWithFewerAmplifierSwitchesHoldsThoseItHas() {
        val p = built(card - "Ext_Speaker_Amp_Switch" - "Headset_Speaker_Amp_Switch")
        assertEquals(5, p.json.getJSONObject("call_controls").length())
        assertEquals(4, p.json.getJSONArray("rest_controls").length())
    }

    /** The newer MediaTek driver's card (or MT6580's older one): no such PCM, nothing to say. */
    @Test fun aPhoneWithoutThatStreamIsNotOfThisFamily() {
        val (p, said) = build(pcmLines = pcm.filterNot { "Voice_USB_PLayback" in it })
        assertNull(p)
        assertEquals("", said)
    }

    @Test fun aStreamWithOneDirectionIsSaid() {
        val (p, said) = build(pcmLines = pcm.map { if ("Voice_USB_PLayback" in it) it.removeSuffix(" : capture 1") else it })
        assertNull(p)
        assertTrue(said, "both directions" in said)
    }

    @Test fun aMissingCallStreamIsSaid() {
        val (p, said) = build(pcmLines = pcm.filterNot { "Voice_MD1" in it })
        assertNull(p)
        assertTrue(said, "Voice_MD1_PLayback" in said)
    }

    @Test fun aMissingSelectorIsSaid() {
        val (p, said) = build(controls = card - "USB_Voice_UL_Select")
        assertNull(p)
        assertTrue(said, "USB_Voice_UL_Select" in said)
    }

    /** The daemon writes the selector by its items' numbers: one whose items are in another order is refused. */
    @Test fun aSelectorWithItsItemsInAnotherOrderIsRefused() {
        assertNull(build(controls = card + ("USB_Voice_UL_Select" to "usb|primary")).first)
    }

    @Test fun aModemSelectNotStartingAtMd1IsRefused() {
        val (p, said) = build(controls = card + ("USB_Modem_Select" to "md2|md1"))
        assertNull(p)
        assertTrue(said, "USB_Modem_Select" in said)
    }

    @Test fun aCardWithoutAmplifierSwitchesIsSaid() {
        val (p, said) = build(controls = card.filterKeys { !it.endsWith("Amp_Switch") && !it.startsWith("Audio_Amp") })
        assertNull(p)
        assertTrue(said, "amplifier" in said)
    }
}
