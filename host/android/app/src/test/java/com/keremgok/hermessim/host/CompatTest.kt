// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Which support table row is this phone (Compat.modelRow), and how the chip is named (Compat.socName). */
class CompatTest {
    private fun row(
        name: String,
        models: List<String>,
        devices: List<String>,
    ) = JSONObject().put("name", name).put("models", JSONArray(models)).put("devices", JSONArray(devices))

    private val table =
        listOf(
            row("Redmi Note 9 Pro", listOf("Redmi Note 9 Pro"), listOf("joyeuse")),
            row("Redmi Note 9S / Note 9 Pro (India)", listOf("Redmi Note 9S", "Redmi Note 9 Pro"), listOf("curtana")),
            row("Redmi Note 9 Pro 5G", listOf("Redmi Note 9 Pro"), listOf("gauguin")),
        )

    @Test fun aSharedModelNameIsToldApartByTheCodename() {
        assertEquals("Redmi Note 9S / Note 9 Pro (India)", Compat.modelRow(table, "Redmi Note 9 Pro", "curtana")?.optString("name"))
        assertEquals("Redmi Note 9 Pro 5G", Compat.modelRow(table, "redmi note 9 pro", "gauguin")?.optString("name"))
        assertEquals("Redmi Note 9 Pro", Compat.modelRow(table, "Redmi Note 9 Pro", "joyeuse")?.optString("name"))
    }

    @Test fun anUnknownCodenameTakesTheFirstRowNamingTheModel() {
        assertEquals("Redmi Note 9 Pro", Compat.modelRow(table, "Redmi Note 9 Pro", "other")?.optString("name"))
        assertEquals("Redmi Note 9S / Note 9 Pro (India)", Compat.modelRow(table, "Redmi Note 9S", "joyeuse")?.optString("name"))
        assertNull(Compat.modelRow(table, "Pixel 8", "shiba"))
    }

    private fun phone(
        name: String,
        tier: String,
        models: List<String>,
        devices: List<String>,
        note: String? = null,
    ) = row(name, models, devices).put("tier", tier).also { if (note != null) it.put("note", note) }

    private fun makerRule(
        vararg makers: String,
        reason: String,
    ) = JSONObject().put("manufacturers", JSONArray(makers.toList())).put("tier", "unsupported").put("reason", reason)

    private fun table(
        rules: List<JSONObject> = emptyList(),
        phones: List<JSONObject> = emptyList(),
    ) = JSONObject().put("rules", JSONArray(rules)).put("phones", JSONArray(phones))

    private fun me(
        maker: String,
        model: String,
        device: String = "dev",
        sdk: Int = 34,
        platforms: Set<String> = emptySet(),
    ) = Compat.Me(maker, model, device, sdk, platforms)

    @Test fun aMakerRuleDecidesBeforeAnyPhoneRow() {
        val t =
            table(
                listOf(makerRule("hmd global", "hmd", "nokia", reason = "No unlock")),
                listOf(phone("Nokia 6.1", "verified", listOf("TA-1043"), listOf("PL2"))),
            )
        val v = Compat.evaluate(t, me("HMD Global", "TA-1043", "PL2"))
        assertEquals(Compat.Tier.UNSUPPORTED, v.tier)
        assertEquals("No unlock", v.note)
        assertEquals("HMD Global TA-1043", v.name)
    }

    @Test fun aModelNamedInExceptModelsLeavesTheMakerRuleAndTakesItsRow() {
        val rule = makerRule("hmd global", "hmd", "nokia", reason = "No unlock").put("except_models", JSONArray(listOf("Nokia 3.2")))
        val t = table(listOf(rule), listOf(phone("Nokia 3.2", "expected", listOf("Nokia 3.2"), listOf("DPL_sprout"))))
        val exception = Compat.evaluate(t, me("HMD Global", "Nokia 3.2", "DPL_sprout"))
        assertEquals(Compat.Tier.EXPECTED, exception.tier)
        assertEquals("Nokia 3.2", exception.name)
        assertEquals(Compat.Tier.EXPECTED, Compat.evaluate(t, me("HMD Global", "nokia 3.2", "DPL_sprout")).tier)
        val other = Compat.evaluate(t, me("HMD Global", "Nokia 6.1", "PL2"))
        assertEquals(Compat.Tier.UNSUPPORTED, other.tier)
        assertEquals("No unlock", other.note)
    }

    @Test fun aModelRegexRuleHitsOnlyTheModelsItNamesAndOnlyForItsMakers() {
        val us =
            JSONObject()
                .put(
                    "manufacturers",
                    JSONArray(listOf("samsung")),
                ).put("model_regex", "^SM-[A-Z][0-9]{3,4}[A-Z]?(U|U1|W)$")
                .put("reason", "US model")
        val t = table(listOf(us))
        assertEquals(Compat.Tier.UNSUPPORTED, Compat.evaluate(t, me("samsung", "SM-G781U")).tier)
        assertEquals(Compat.Tier.UNKNOWN, Compat.evaluate(t, me("samsung", "SM-G781B")).tier)
        assertEquals(Compat.Tier.UNKNOWN, Compat.evaluate(t, me("xiaomi", "SM-G781U")).tier)
    }

    @Test fun aMinSdkRuleHitsOnlyOlderAndroid() {
        val t = table(listOf(JSONObject().put("min_sdk", 30).put("reason", "Too old")))
        assertEquals(Compat.Tier.UNSUPPORTED, Compat.evaluate(t, me("any", "m", sdk = 29)).tier)
        assertEquals(Compat.Tier.UNKNOWN, Compat.evaluate(t, me("any", "m", sdk = 30)).tier)
    }

    @Test fun aRuleWhosePatternDoesNotCompileIsSkippedNotFatal() {
        val broken = JSONObject().put("manufacturers", JSONArray(listOf("acme"))).put("model_regex", "([").put("reason", "x")
        assertEquals(Compat.Tier.UNKNOWN, Compat.evaluate(table(listOf(broken)), me("acme", "m")).tier)
    }

    @Test fun theExactModelRowBeatsTheSharedCodename() {
        val t =
            table(
                phones =
                    listOf(
                        phone("S20 FE", "verified", listOf("SM-G780F"), listOf("r8q")),
                        phone("S20 FE 5G", "experimental", listOf("SM-G781B"), listOf("r8q")),
                    ),
            )
        val v = Compat.evaluate(t, me("samsung", "SM-G781B", "r8q"))
        assertEquals("S20 FE 5G", v.name)
        assertEquals(Compat.Tier.EXPERIMENTAL, v.tier)
    }

    @Test fun anotherModelOfAVerifiedCodenameIsOnlyExpected() {
        val t = table(phones = listOf(phone("Pixel 6", "verified", listOf("GB7N6"), listOf("oriole"))))
        val v = Compat.evaluate(t, me("google", "GR1YH", "oriole"))
        assertEquals(Compat.Tier.EXPECTED, v.tier)
        assertEquals("Pixel 6 (GR1YH)", v.name)
    }

    @Test fun anUnsupportedRowWithoutANoteTellsTheMakerRulesReason() {
        val t =
            table(listOf(makerRule("lg", reason = "LG locks it")), listOf(phone("G8", "unsupported", listOf("LM-G820"), listOf("alpha"))))
        val v = Compat.evaluate(t, me("other", "LM-G820", "alpha"))
        assertEquals(Compat.Tier.UNSUPPORTED, v.tier)
        assertEquals("", v.note)
        val own =
            table(
                listOf(makerRule("lg", reason = "LG locks it")),
                listOf(phone("G8", "unsupported", listOf("LM-G820"), listOf("alpha"), note = "Own note")),
            )
        assertEquals("Own note", Compat.evaluate(own, me("other", "LM-G820", "alpha")).note)
        assertEquals("LG locks it", Compat.evaluate(t, me("lg", "LM-G820", "alpha")).note)
    }

    @Test fun anUnlistedPhoneTakesItsChipFamilysTier() {
        val t =
            table()
                .put(
                    "platforms",
                    JSONObject().put("sm8350", "fam-a").put("mt6768", "fam-b"),
                ).put("platform_tiers", JSONObject().put("sm8350", "expected"))
                .put(
                    "families",
                    JSONObject()
                        .put(
                            "fam-a",
                            JSONObject().put("router", true).put("about", "A"),
                        ).put("fam-b", JSONObject().put("about", "B")),
                )
        assertEquals(Compat.Tier.EXPECTED, Compat.evaluate(t, me("x", "m", platforms = setOf("sm8350"))).tier)
        assertEquals(Compat.Tier.NOT_YET, Compat.evaluate(t, me("x", "m", platforms = setOf("mt6768"))).tier)
        assertEquals(Compat.Tier.UNKNOWN, Compat.evaluate(t, me("x", "m", platforms = setOf("other"))).tier)
        assertEquals(Compat.Tier.UNKNOWN, Compat.evaluate(null, me("x", "m")).tier)
    }

    @Test fun aChipNamedUnknownFallsBackToTheBoardPlatformThenTheHardware() {
        assertEquals("Qualcomm SM7125", Compat.socName("Qualcomm SM7125", { "atoll" }, { "qcom" }))
        assertEquals("atoll", Compat.socName("unknown unknown", { "atoll" }, { "qcom" }))
        assertEquals("Mediatek", Compat.socName("Mediatek unknown", { "mt6768" }, { "mt6768" }))
        assertEquals("exynos7870", Compat.socName("", { "" }, { "exynos7870" }))
    }
}
