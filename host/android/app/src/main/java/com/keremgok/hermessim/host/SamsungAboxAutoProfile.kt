// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import org.json.JSONObject

/**
 * Samsung's Exynos audio with the ABOX block (Galaxy A10 to A51, S10, Note 10: Exynos 7884/7904/9610/9611/9820/9825)
 * on a phone without a profile. Every such firmware carries Samsung's own "this phone is the modem for another device"
 * route: the mixer paths `call_forwarding_primary` (what the phone plays goes to the modem's uplink in place of the
 * microphone) and `call_forwarding_primary-mic` (the modem's downlink goes to the phone's ordinary recording stream),
 * 73 of 73 Samsung ABOX firmwares in the AndroidDumps corpus (19 Oct 2026).
 *
 * The route is taken from the phone's own mixer file, path by path as Android's audio service would apply it, never
 * from a list of names here: the same path names set other controls on each generation. Samsung's audio service is
 * asked to switch to it too (`g_call_forwarding_enable`, see [Profile.halParams]), so that it stops laying its own
 * call route over ours; the controls are held by the daemon either way.
 *
 * Only where the route is the plain kind: the downlink comes in through `ABOX NSRC0`, which is the recording stream
 * WDMA1, and the playback streams are the card's RDMAn. Newer generations (Exynos 850, 990, 2100 and later) record
 * through other blocks and streams and get no profile here yet.
 *
 * Built from a Galaxy A30's hardware list and its family's stock files (29 Nov 2026), with no such phone at hand: nothing
 * of this has carried a call yet. The phone's own call test decides, as for every automatic profile.
 */
object SamsungAboxAutoProfile {
    const val MARKER = "ABOX Sound Type"
    private const val MODE = "CALLFWD"

    /** The paths, in the order Samsung's audio service applies them (older 7884 firmware says "master"). */
    private val PATHS =
        listOf(
            listOf("call_forwarding_primary", "call_forwarding_primary-mic"),
            listOf("call_forwarding_master", "call_forwarding_master-mic"),
        )

    /** The downlink's way into a recording stream: only this one is known to end in WDMA1. */
    private const val DOWNLINK_IN = "ABOX NSRC0"
    const val CAPTURE_PCM = "WDMA1"

    /**
     * Where the host plays the phone's voice: a playback stream Android's own outputs leave alone, mixed into what the
     * route sends to the uplink (SIFS0). RDMA0 is Android's main output and RDMA4 the modem's downlink.
     */
    private val INJECT_PCMS = listOf("RDMA3", "RDMA2")
    private const val MIX = "SIFS0"

    /** The codec's output switches these phones have: held off for the call (host silence). */
    private val OUTPUTS = listOf("EP EP On", "HP HP On", "SPK SPK On", "RCV RCV On")

    private val PATH = Regex("""<path name="([^"]+)">(.*?)</path>""", RegexOption.DOT_MATCHES_ALL)
    private val STEP = Regex("""<ctl name="([^"]+)" value="([^"]*)"\s*/>|<path name="([^"]+)"\s*/>""")

    /** Why the phone gets no profile (the text goes to the auto_profile report). */
    private class Refused(
        why: String,
    ) : Exception(why)

    private fun refuse(why: String): Nothing = throw Refused(why)

    /**
     * A named path of a mixer file as the controls it sets, in apply order, with the paths it names taken in (as
     * Android's audio_route does). Null when the file has no such path. Pure.
     */
    fun expand(
        xml: String,
        name: String,
        depth: Int = 0,
    ): List<Pair<String, String>>? {
        if (depth > 8) return emptyList()
        val body =
            PATH
                .findAll(xml)
                .firstOrNull { it.groupValues[1] == name }
                ?.groupValues
                ?.get(2) ?: return null
        return STEP
            .findAll(body)
            .flatMap { m ->
                if (m.groupValues[1].isNotEmpty()) {
                    listOf(m.groupValues[1] to m.groupValues[2])
                } else {
                    expand(xml, m.groupValues[3], depth + 1).orEmpty()
                }
            }.toList()
    }

    /** The items of an enum control in a HAS reply ("OK count=1 items=A|B"); empty for a number or a switch. */
    private fun items(reply: String): List<String> =
        reply
            .substringAfter(" items=", "")
            .takeIf { it.isNotEmpty() }
            ?.split('|')
            .orEmpty()

    /**
     * The phone's mixer files in the order its audio service reads them: the plain "mixer_paths.xml" first, because a
     * firmware can carry other boards' files beside it. Pure.
     */
    fun mixerFilesFirst(files: List<java.io.File>): List<java.io.File> = files.sortedBy { it.name != "mixer_paths.xml" }

    /**
     * [ask]: hermessimd's HAS reply for a control ("OK count=1 items=A|B"), null or ERR when it isn't there. [mixers]:
     * the phone's mixer path files, the one its audio service uses first. [pcms]: /proc/asound/pcm by name. Returns
     * the profile, or null and why (empty: not this family at all, so other builders may try).
     */
    fun build(
        device: String,
        ask: (String) -> String?,
        mixers: List<String>,
        pcms: () -> Map<String, Int>,
        volumes: List<String> = emptyList(),
    ): Pair<Profile?, String> {
        val reply = { n: String -> ask(n)?.takeIf { it.startsWith("OK") } }
        val marker = reply(MARKER) ?: return null to ""
        return try {
            assemble(device, reply, items(marker), mixers, pcms, volumes)
        } catch (e: Refused) {
            null to e.message.orEmpty()
        }
    }

    private fun assemble(
        device: String,
        reply: (String) -> String?,
        markerItems: List<String>,
        mixers: List<String>,
        pcms: () -> Map<String, Int>,
        volumes: List<String>,
    ): Pair<Profile?, String> {
        if (MODE !in markerItems) refuse("Samsung ABOX: $MARKER has no $MODE ($markerItems)")
        val route = routeOf(mixers)
        val controls = JSONObject()
        // The codec's outputs off first, then the route in Samsung's order; a later line for a control wins, as when applied
        val (outputs, quiet) = heldOff(reply, volumes)
        (outputs + quiet).forEach { controls.put(it, 0) }
        for ((name, value) in route) controls.remove(name).also { controls.put(name, routeValue(reply, name, value)) }

        val pcm = pcms()
        val cap = pcm[CAPTURE_PCM] ?: refuse("Samsung ABOX: no PCM $CAPTURE_PCM (${pcm.keys.take(16)})")
        val inj = injectStream(reply, pcm)
        holdInjectStream(controls, reply, inj)
        val profile = Profile("auto/$device", profileJson(device, cap, inj, pcm.getValue(inj), controls, outputs + quiet), "auto")
        return profile to "Samsung ABOX call forwarding: $CAPTURE_PCM (pcm $cap) <- downlink, $inj (pcm ${pcm[inj]}) -> uplink, " +
            "${route.map {
                it.first
            }.distinct().size} route controls from the phone's own paths, ${outputs.size + quiet.size} outputs held off"
    }

    /** The first mixer file that has the route (the phone's audio service reads one), as the controls it sets. */
    private fun routeOf(mixers: List<String>): List<Pair<String, String>> {
        val route =
            mixers.firstNotNullOfOrNull { x -> PATHS.firstNotNullOfOrNull { names -> expandAll(x, names) } }
                ?: refuse("Samsung ABOX: no call_forwarding paths in the mixer files")
        if (route.none { it.first == MARKER && it.second == MODE }) {
            refuse(
                "Samsung ABOX: the call_forwarding paths don't set $MARKER=$MODE",
            )
        }
        if (route.none { it.first == DOWNLINK_IN }) {
            refuse(
                "Samsung ABOX: the downlink doesn't come in through $DOWNLINK_IN (${route.map {
                    it.first
                }.distinct()}): a generation not built yet",
            )
        }
        return route
    }

    /** Every named path of [names] taken from [xml], one after the other; null when one of them is missing. */
    private fun expandAll(
        xml: String,
        names: List<String>,
    ): List<Pair<String, String>>? {
        val parts = names.map { expand(xml, it) ?: return null }
        return parts.flatten()
    }

    /** True when the card has [name] and it is a number or a switch (no enum items). */
    private fun isPlain(
        reply: (String) -> String?,
        name: String,
    ): Boolean = reply(name)?.let { items(it).isEmpty() } == true

    /** The codec's outputs and the host's own volumes the phone's files set, as far as this card has them: held at 0. */
    private fun heldOff(
        reply: (String) -> String?,
        volumes: List<String>,
    ): Pair<List<String>, List<String>> {
        val outputs = OUTPUTS.filter { isPlain(reply, it) }
        val quiet = volumes.filter { isPlain(reply, it) && it !in outputs }.take(12)
        return outputs to quiet
    }

    /** The value a route line sets, as the card's own number: an enum item by its index, a number as it is. */
    private fun routeValue(
        reply: (String) -> String?,
        name: String,
        value: String,
    ): Long {
        val options = items(reply(name) ?: refuse("Samsung ABOX: no $name"))
        if (options.isEmpty()) return value.toLongOrNull() ?: refuse("Samsung ABOX: $name=$value is no number")
        val index = options.indexOf(value)
        if (index < 0) refuse("Samsung ABOX: $name has no $value ($options)")
        return index.toLong()
    }

    /** The playback stream our voice goes in at: one that can be put on the mix the route sends to the uplink. */
    private fun injectStream(
        reply: (String) -> String?,
        pcm: Map<String, Int>,
    ): String =
        INJECT_PCMS.firstOrNull { n -> pcm[n] != null && reply("ABOX SPUS OUT${n.removePrefix("RDMA")}")?.let { MIX in items(it) } == true }
            ?: refuse("Samsung ABOX: no playback stream of $INJECT_PCMS that can be put on $MIX")

    /** Our stream has to reach the mix the route sends on: its own output switch on that mix, held for the call. */
    private fun holdInjectStream(
        controls: JSONObject,
        reply: (String) -> String?,
        inj: String,
    ) {
        val out = "ABOX SPUS OUT${inj.removePrefix("RDMA")}"
        controls.put(out, items(reply(out) ?: refuse("Samsung ABOX: no $out")).indexOf(MIX))
        val into = "ABOX SPUS IN${inj.removePrefix("RDMA")}"
        val rdma = reply(into)?.let { items(it).indexOf("RDMA") } ?: -1
        if (rdma >= 0) controls.put(into, rdma)
    }

    private fun profileJson(
        device: String,
        capturePcm: Int,
        inj: String,
        injectPcm: Int,
        controls: JSONObject,
        held: List<String>,
    ): JSONObject =
        JSONObject()
            .put("id", "auto/$device")
            .put("router", "exynos-abox")
            .put("card", 0)
            .put(
                "capture",
                JSONObject()
                    .put("pcm", capturePcm)
                    .put("pcm_name", CAPTURE_PCM)
                    .put("rate", 48000)
                    .put("channels", 2)
                    .put("route", "-")
                    .put("rec_config", "-"),
            ).put(
                "inject",
                JSONObject()
                    .put("pcm", injectPcm)
                    .put("pcm_name", inj)
                    .put("rate", 48000)
                    .put("channels", 2)
                    .put("route_by_session", JSONObject()),
            ).put("session_by_slot", JSONObject().put("0", 1).put("1", 1))
            .put("call_controls", controls)
            // The outputs held off are the host's own silence, kept until the phone's audio has left the call (the
            // tones Android plays once a call is over); the route is given back at the call's end. One the route
            // itself sets to something is the route's.
            .put("quiet_controls", org.json.JSONArray(held.filter { controls.opt(it) == 0 }))
            .put("hal_params", JSONObject().put("enter", "g_call_forwarding_enable=true").put("leave", "g_call_forwarding_enable=false"))
            // The downlink this route records has passed the phone's own call volume (the modem is told the level of
            // Android's call volume). A Galaxy A30's first call test: our voice reached the caller, the caller's came
            // in at a fifth of full scale at best. The earpiece is held off for the call, so the level can be at its
            // top while the call runs.
            .put("call_volume", "max")
}
