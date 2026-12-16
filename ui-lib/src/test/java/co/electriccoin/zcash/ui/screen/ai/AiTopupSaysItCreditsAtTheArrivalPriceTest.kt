package co.electriccoin.zcash.ui.screen.ai

import co.electriccoin.zcash.ui.regression.PolSourceFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ZC-2357 (owner report 20 Nov 2026, HONOR; owner decision W-219): a $1 top-up quoted 0.00122359 ZEC at about $817.27
 * was credited $0.998987 at $816.44: the watcher credits at the ZEC price when the payment arrives, not the quoted
 * one. That stays (W-219), but the top-up sheet must say so; today it shows the quote ("$1 = … ZEC") and nothing
 * about which price the credit uses.
 *
 * Wanted (money-path rule 4, app-texts): once the top-up sheet shows the amount and its ZEC quote, a text of the sheet
 * says the credit uses the ZEC price when the payment arrives, in English and Spanish. It may be the same text as the
 * wait note of ZC-2358 ([AiTopupTellsTheWaitInMinutesTest]); this test reads the strings the sheet references after
 * the quote, whatever their names.
 */
class AiTopupSaysItCreditsAtTheArrivalPriceTest {
    @Test
    fun `the top-up sheet says near the quote that the credit uses the ZEC price at arrival`() {
        val en = strings("values")
        val es = strings("values-es")
        val src = PolSourceFiles.main("screen/ai/AiTopupSheet.kt").readText()
        val quote = src.indexOf("R.string.ai_tier_zec")
        assertTrue("fixture: the top-up sheet no longer shows its quote (R.string.ai_tier_zec)", quote >= 0)
        val shown =
            Regex("""R\.string\.(\w+)""")
                .findAll(src.substring(quote))
                .map { it.groupValues[1] }
                .toSet()

        val told = shown.filter { key -> en[key]?.let { PRICE_EN.containsMatchIn(it) && ARRIVAL_EN.containsMatchIn(it) } == true }
        assertTrue(
            "no text of the top-up sheet near the quote says the credit uses the ZEC price when the payment arrives " +
                "(a \$1 quote was credited \$0.998987, ZC-2357, W-219). Strings looked at: ${shown.sorted()}",
            told.isNotEmpty(),
        )
        val untranslated =
            told.filterNot { key -> es[key]?.let { PRICE_ES.containsMatchIn(it) && ARRIVAL_ES.containsMatchIn(it) } == true }
        assertEquals("the arrival-price note has no Spanish text that says precio and llegada", emptyList<String>(), untranslated)
    }

    private fun strings(folder: String): Map<String, String> =
        Regex("""<string\s+name="([^"]+)"[^>]*>(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
            .findAll(PolSourceFiles.res("common/$folder/ai_strings.xml").readText())
            .associate { it.groupValues[1] to it.groupValues[2].replace("\\'", "'") }

    private companion object {
        val PRICE_EN = Regex("""\bprice\b|\brate\b""", RegexOption.IGNORE_CASE)
        val ARRIVAL_EN = Regex("""\barriv(e|es|al)\b|\blands?\b|\bis received\b""", RegexOption.IGNORE_CASE)
        val PRICE_ES = Regex("""\bprecio\b|\btasa\b|\bcotizaci[óo]n\b""", RegexOption.IGNORE_CASE)
        val ARRIVAL_ES = Regex("""\bllegu?e\b|\bllega(da)?\b|\bse reciba\b|\brecib""", RegexOption.IGNORE_CASE)
    }
}
