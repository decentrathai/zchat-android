package co.electriccoin.zcash.ui.screen.ai

import co.electriccoin.zcash.ui.regression.PolSourceFiles
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * ZC-2540 (high, money): the AI top-up sheet's custom USD field quotes up to MAX_CUSTOM_TOPUP_USD = 1,000,000 and
 * silently clamps anything larger to that, but the AI server credits one deposit only up to $10,000
 * (backend ADMIN_CREDIT_MAX_MICRO_USD). Above that the deposit watcher poisons the deposit: the user's ZEC arrives,
 * is never credited, and nobody tells the user.
 *
 * Wanted:
 * 1. The largest custom amount the app quotes is 10,000 USD, a named constant. customUsdTier gives 10,000 for
 *    "10000" and null (no quote, no Pay button) for anything above it, never a silent clamp to a different amount.
 * 2. The sheet says why: a hint string `ai_max_topup` (sibling of `ai_min_topup`) in values and values-es, shown by
 *    AiTopupSheet.kt for an over-limit entry.
 * Guards: $1 and $100 still quote; under $1 still gives no tier and the existing `ai_min_topup` hint.
 */
class AiTopupCustomAmountStopsAtTheServerCreditLimitTest {
    private val sheet by lazy { PolSourceFiles.main("screen/ai/AiTopupSheet.kt").readText() }
    private val en by lazy { PolSourceFiles.res("common/values/ai_strings.xml").readText() }
    private val es by lazy { PolSourceFiles.res("common/values-es/ai_strings.xml").readText() }

    @Test
    fun `the largest custom top-up the app quotes is 1,000 USD, under the server's 10,000 USD credit limit`() {
        assertEquals(
            1_000L,
            MAX_CUSTOM_TOPUP_USD,
            "ZC-2540: the server credits one deposit only up to \$10,000 at its own price (up to 25% off the quote's); " +
                "the limit keeps that headroom; ZC-2556: owner W-230.1 sets it to \$1,000",
        )
    }

    @Test
    fun `1,000 USD still quotes 1,000`() {
        assertEquals(1_000, customUsdTier("1000"))
    }

    @Test
    fun `an amount above 10,000 USD gives no quote instead of being clamped`() {
        for (typed in listOf("10001", "50000", "1000000", "99999999999")) {
            val tier = customUsdTier(typed)
            assertNull(
                tier,
                "ZC-2540: '$typed' USD must give no tier (no quote, no Pay), got $tier: the server would not credit it",
            )
        }
    }

    @Test
    fun `small amounts are unchanged`() {
        assertEquals(1, customUsdTier("1"))
        assertEquals(100, customUsdTier("100"))
        assertNull(customUsdTier("0.99"), "under \$1 is still no top-up")
    }

    @Test
    fun `an over-limit hint exists in English and Spanish`() {
        val enText = stringValue(en, "ai_max_topup")
        val esText = stringValue(es, "ai_max_topup")
        assertTrue(enText != null && enText.isNotBlank(), "ZC-2540: values/ai_strings.xml needs ai_max_topup")
        assertTrue(esText != null && esText.isNotBlank(), "ZC-2540: values-es/ai_strings.xml needs ai_max_topup")
        assertNotEquals(enText, esText, "ai_max_topup in values-es must be Spanish, not the English copy")
        assertEquals(placeholders(enText), placeholders(esText), "ai_max_topup: the same placeholders in en and es")
        if (placeholders(enText).isEmpty()) {
            // A fixed amount written in the text: en thousands comma, es thousands point (app-texts es.md).
            assertTrue("10,000" in enText, "ai_max_topup (en) must name the limit \$10,000: '$enText'")
            assertTrue("10.000" in esText, "ai_max_topup (es) must name the limit \$10.000: '$esText'")
        }
    }

    @Test
    fun `the sheet shows the over-limit hint and still shows the minimum hint`() {
        assertTrue(
            Regex("""R\.string\.ai_max_topup\b""").containsMatchIn(sheet),
            "ZC-2540: AiTopupSheet.kt must tell the user why an amount over \$10,000 gives no quote (R.string.ai_max_topup)",
        )
        assertTrue(
            Regex("""R\.string\.ai_min_topup\b""").containsMatchIn(sheet),
            "the under-\$1 hint (R.string.ai_min_topup) must stay",
        )
    }

    private fun stringValue(
        xml: String,
        key: String
    ): String? =
        Regex("""<string\s+name="${Regex.escape(key)}"[^>]*>(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
            .find(xml)
            ?.groupValues
            ?.get(1)

    private fun placeholders(text: String?): Set<String> =
        Regex("""%\d+\$[sd]""").findAll(text.orEmpty()).map { it.value }.toSet()
}
