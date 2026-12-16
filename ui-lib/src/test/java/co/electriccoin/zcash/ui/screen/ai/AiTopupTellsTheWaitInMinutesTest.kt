package co.electriccoin.zcash.ui.screen.ai

import co.electriccoin.zcash.ui.regression.PolSourceFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ZC-2358 (owner report 20 Nov 2026, HONOR, $1 AI top-up): a top-up took several minutes and the app said nothing of
 * how long. The view-only watcher sees a payment only once it is mined, waits for 3 confirmations and polls every
 * 120 s, so a credit comes minutes after the send. The top-up sheet says only "Credits land within a few
 * confirmations", and a pending row has no text at all.
 *
 * Wanted (money-path rule 4, app-texts): the top-up sheet, once it shows the amount, or the pending row of Top-up
 * history tells the wait in minutes, in English and Spanish, and no text of either screen promises seconds. The exact
 * copy is the implementer's; this test reads the strings the two screens reference, whatever their names.
 */
class AiTopupTellsTheWaitInMinutesTest {
    @Test
    fun `the top-up sheet or the pending row tells a wait of minutes in English and Spanish`() {
        val en = strings("values")
        val es = strings("values-es")
        val candidates = shownWithTheQuote() + PolSourceFiles.main("screen/ai/AiTopupHistorySheet.kt").readText().stringKeys()
        val waits = candidates.filter { key -> en[key]?.let { MINUTES_EN.containsMatchIn(it) } == true }
        assertTrue(
            "no text of the top-up sheet (with the amount shown) or of Top-up history tells the wait in minutes; " +
                "the watcher sees a payment once mined, waits 3 confirmations and polls every 120 s (ZC-2358). " +
                "Strings looked at: ${candidates.sorted()}",
            waits.isNotEmpty(),
        )
        val untranslated = waits.filterNot { key -> es[key]?.let { MINUTES_ES.containsMatchIn(it) } == true }
        assertEquals("the wait in minutes has no Spanish text that says minutos", emptyList<String>(), untranslated)
    }

    @Test
    fun `no text of the top-up sheet or Top-up history promises seconds`() {
        val en = strings("values")
        val es = strings("values-es")
        val keys =
            PolSourceFiles.main("screen/ai/AiTopupSheet.kt").readText().stringKeys() +
                PolSourceFiles.main("screen/ai/AiTopupHistorySheet.kt").readText().stringKeys()
        val promising =
            keys.filter { key ->
                en[key]?.let { SECONDS_EN.containsMatchIn(it) } == true || es[key]?.let { SECONDS_ES.containsMatchIn(it) } == true
            }
        assertEquals("top-up texts that promise a credit in seconds", emptyList<String>(), promising.sorted())
    }

    // ---------------------------------------------------------------------------------------------- helpers

    /** The keys the top-up sheet references after it shows the amount and its ZEC quote (ai_tier_zec). */
    private fun shownWithTheQuote(): Set<String> {
        val src = PolSourceFiles.main("screen/ai/AiTopupSheet.kt").readText()
        val quote = src.indexOf("R.string.ai_tier_zec")
        assertTrue("fixture: the top-up sheet no longer shows its quote (R.string.ai_tier_zec)", quote >= 0)
        return src.substring(quote).stringKeys()
    }

    private fun String.stringKeys(): Set<String> =
        Regex("""R\.string\.(\w+)""")
            .findAll(this)
            .map { it.groupValues[1] }
            .toSet()

    private fun strings(folder: String): Map<String, String> =
        Regex("""<string\s+name="([^"]+)"[^>]*>(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
            .findAll(PolSourceFiles.res("common/$folder/ai_strings.xml").readText())
            .associate { it.groupValues[1] to it.groupValues[2].replace("\\'", "'") }

    private companion object {
        val MINUTES_EN = Regex("""\bmin(ute)?s?\b""", RegexOption.IGNORE_CASE)
        val MINUTES_ES = Regex("""\bmin(uto)?s?\b""", RegexOption.IGNORE_CASE)
        val SECONDS_EN = Regex("""\bseconds?\b|\binstant(ly)?\b|\bright away\b|\bimmediately\b""", RegexOption.IGNORE_CASE)
        val SECONDS_ES = Regex("""\bsegundos?\b|\binstant[áa]ne|\bde inmediato\b|\binmediatamente\b""", RegexOption.IGNORE_CASE)
    }
}
