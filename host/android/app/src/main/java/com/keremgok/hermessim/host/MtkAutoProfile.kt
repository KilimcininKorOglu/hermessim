// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import android.os.Build
import android.util.Log
import org.json.JSONObject

/**
 * MediaTek AFE (the Redmi Note 8 Pro's stack; per the AndroidDumps corpus also newer Dimensity chips) on a phone without
 * a profile, from the vendor's own audio_device.xml: the modem paths PLAYBACKn_TO_MD1 (our audio into the call) and
 * MD1_TO_CAPTURE* (the caller's audio), their controls switched on for the call; MD1_TO_ADDA_DL's controls (caller to
 * the DAC, host mic into the call) and any DL->DAC link of our playback channel held at 0 (host silence). PCM numbers
 * from /proc/asound/pcm by name (PLAYBACK2 -> Playback_2, CAPTURE_MONO_1 -> Capture_Mono_1). Rates: hermessimd negotiates.
 * Each control must exist on the live card ([has], hermessimd HAS); the call test still decides full voice.
 */
object MtkAutoProfile {
    private const val TAG = "HermesSimHost"

    fun build(xml: String, has: (String) -> Boolean): Profile? {
        val toMd = playbackToMd(xml)
            ?: run { Log.i(TAG, "auto profile (MediaTek): no PLAYBACKn_TO_MD1 path"); return null }
        val fromMd = captureFromMd(xml)
            ?: run { Log.i(TAG, "auto profile (MediaTek): no MD1_TO_CAPTURE path"); return null }
        val pcmNames = AsoundPcm.byName()
        val injName = "Playback_${toMd.second}"
        val capName = feName(fromMd.removePrefix("MD1_TO_"))
        val injPcm = pcmNames[injName]
        val capPcm = pcmNames[capName]
        if (injPcm == null || capPcm == null) { Log.i(TAG, "auto profile (MediaTek): PCM $injName=$injPcm, $capName=$capPcm"); return null }
        val on = (path(xml, toMd.first) + path(xml, fromMd)).filter { it.second == "1" || it.second.equals("On", true) }.map { it.first }
        val off = heldOff(xml, "DL${toMd.second}", on, has)
        val missing = (on + off).distinct().filterNot(has)
        if (on.isEmpty() || missing.isNotEmpty()) { Log.i(TAG, "auto profile (MediaTek): on=$on missing=$missing"); return null }
        val json = profileJson(capPcm, injPcm, capName, on, off)
        Log.i(TAG, "auto profile built (MediaTek): ${toMd.first} -> $injName (pcm $injPcm), $fromMd -> $capName (pcm $capPcm), " +
            "${on.size} on, ${off.size} held off")
        return Profile(json.getString("id"), json, "auto")
    }

    /** The kctl name/value pairs of the audio_device.xml path called [name]. */
    private fun path(xml: String, name: String): List<Pair<String, String>> =
        Regex("<path name=\"${Regex.escape(name)}\"[^>]*>(.*?)</path>", RegexOption.DOT_MATCHES_ALL).find(xml)?.groupValues?.get(1)
            ?.let { body -> Regex("<kctl name=\"([^\"]+)\" value=\"([^\"]+)\"").findAll(body).map { it.groupValues[1] to it.groupValues[2] }.toList() }
            .orEmpty()

    /** The modem path our audio goes into (path name to its PLAYBACK number), PLAYBACK2 first. */
    private fun playbackToMd(xml: String): Pair<String, String>? =
        Regex("<path name=\"(PLAYBACK(\\d+)_TO_MD1)\"").findAll(xml).map { it.groupValues[1] to it.groupValues[2] }.toList()
            .sortedBy { if (it.second == "2") 0 else 1 }.firstOrNull()

    /** The modem path the caller's audio comes out of: MONO_1 first, then CAPTURE2. */
    private fun captureFromMd(xml: String): String? =
        Regex("<path name=\"(MD1_TO_CAPTURE[A-Z_0-9]*)\"").findAll(xml).map { it.groupValues[1] }.toList()
            .sortedBy { when (it) { "MD1_TO_CAPTURE_MONO_1" -> 0; "MD1_TO_CAPTURE2" -> 1; else -> 2 } }.firstOrNull()

    /**
     * The controls held at 0 so the host stays silent: every DAC link of the modem's capture side (both channels)
     * and of our playback channel [dl], if the card has it ([has]).
     */
    private fun heldOff(xml: String, dl: String, on: List<String>, has: (String) -> Boolean): List<String> {
        val mdPcm = on.firstNotNullOfOrNull { Regex("PCM_(\\d+)_").find(it)?.groupValues?.get(1) }
        return (path(xml, "MD1_TO_ADDA_DL").map { it.first } +
            (1..4).flatMap { ch -> (1..2).flatMap { s -> listOfNotNull("ADDA_DL_CH$ch ${dl}_CH$s",
                mdPcm?.let { "ADDA_DL_CH$ch PCM_${it}_CAP_CH$s" }) } }.filter(has)).distinct()
    }

    private fun profileJson(capPcm: Int, injPcm: Int, capName: String, on: List<String>, off: List<String>): JSONObject {
        val controls = JSONObject().apply { off.forEach { put(it, 0) }; on.forEach { put(it, 1) } }
        return JSONObject().put("id", "auto/${Build.DEVICE}").put("router", "mtk-afe").put("card", 0)
            .put("capture", JSONObject().put("pcm", capPcm).put("rate", 16000).put("channels", if ("Mono" in capName) 1 else 2)
                .put("route", "-").put("rec_config", "-"))
            .put("inject", JSONObject().put("pcm", injPcm).put("rate", 48000).put("channels", 2).put("route_by_session", JSONObject()))
            .put("session_by_slot", JSONObject().put("0", 1).put("1", 1))
            .put("call_controls", controls)
    }

    /** CAPTURE_MONO_1 -> Capture_Mono_1, CAPTURE2 -> Capture_2 (MediaTek's front-end PCM names). */
    fun feName(s: String): String = s.split('_').joinToString("_") { w -> w.lowercase().replaceFirstChar { it.uppercase() } }
        .replace(Regex("^Capture(\\d)"), "Capture_$1")

}

/** The sound card's PCM devices by name, from /proc/asound/pcm (needs root: apps can't read /proc/asound). Profiles
 *  name PCMs where the number varies per board (MediaTek "Capture_Mono_1", Qualcomm "MultiMedia9"). */
object AsoundPcm {
    /** [byName] for the PCMs that have a playback stream ("00-01: MultiMedia2 (*) :  : playback 1 : capture 1"). */
    fun playbackByName(): Map<String, Int> = Root.sh("cat /proc/asound/pcm", 10_000).out.lines().filter { "playback" in it }
        .mapNotNull { Regex("^(\\d+)-(\\d+): (\\S+)").find(it)?.groupValues }.associate { it[3] to it[2].toInt() }

    fun byName(): Map<String, Int> = Root.sh("cat /proc/asound/pcm", 10_000).out.lines().mapNotNull { Regex("^(\\d+)-(\\d+): (\\S+)").find(it)?.groupValues }
        .associate { it[3] to it[2].toInt() }
}
