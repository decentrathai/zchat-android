package co.electriccoin.zcash.ui.screen.ai

import cash.z.ecc.android.sdk.ext.convertZatoshiToZecString
import cash.z.ecc.android.sdk.model.Zatoshi
import co.electriccoin.zcash.ui.regression.PolSourceFiles
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * ZC-2423 (device QA 21 Nov 2026, 2.13.1 train APK, HONOR at app locale es): the AI top-up sheet shows its quote as
 * "$5 USD ≈ 0.0070029 ZEC" with a decimal point, while the AI tab around it shows dollars with the Spanish decimal
 * comma ($0,2000, $0,58/$1,72). AiTopupSheet.kt builds the quote's ZEC with `amountZec.stripTrailingZeros()
 * .toPlainString()` and the USD with `tier.toString()`: neither goes through a locale, so the line ignores the app
 * language.
 *
 * The app's convention for ZEC on screen is the locale's decimal mark: `StringResource.ByZatoshi` formats with
 * `convertZatoshiToZecString(locale = <preferred format locale>, maxDecimals = 8)` (ui-design-lib StringResource.kt),
 * and app-texts `references/es.md` says a Spanish amount uses the decimal comma («0,00001 ZEC»).
 *
 * Wanted: both numbers of the quote line (`R.string.ai_tier_zec`) come from a locale-aware formatter (the sheet already
 * holds `formatLocale = rememberDesiredFormatLocale()`), so es shows "0,00699447" and en "0.00699447", like the rest of
 * the app. Display only (money-path rule 5): the ZIP-321 request keeps the exact BigDecimal `amountZec`, never the
 * localized text.
 */
class AiTopupSheetFormatsUsdAndZecWithOneLocaleRuleTest {
    private val source by lazy { PolSourceFiles.main("screen/ai/AiTopupSheet.kt").readText() }

    @Test
    fun `the app formats a ZEC amount with the decimal comma in es and the point in en`() {
        // The convention the sheet must follow: the same call StringResource.ByZatoshi makes.
        val zat = Zatoshi(699_447L)
        assertEquals("0,00699447", zat.convertZatoshiToZecString(locale = Locale.forLanguageTag("es"), maxDecimals = 8))
        assertEquals("0.00699447", zat.convertZatoshiToZecString(locale = Locale.forLanguageTag("en"), maxDecimals = 8))
    }

    @Test
    fun `both numbers of the top-up quote go through the app language`() {
        val args = quoteArguments()
        assertEquals(2, args.size, "fixture: R.string.ai_tier_zec takes the USD amount and the ZEC estimate, got $args")
        val (usd, zec) = args
        val localeFree = listOf(usd, zec).filterNot(::isLocaleAware)
        assertTrue(
            localeFree.isEmpty(),
            "ZC-2423: the top-up quote line formats numbers without the app language, so es shows " +
                "\"0.00699447 ZEC\" beside \"\$0,2000\": $localeFree. Format both with the sheet's formatLocale " +
                "(as StringResource.ByZatoshi: convertZatoshiToZecString(locale, maxDecimals = 8)), never " +
                "toPlainString()/toString().",
        )
    }

    @Test
    fun `the payment request keeps the exact ZEC amount, not the localized text`() {
        // money-path rule 5: the localized text is display only; the ZIP-321 amount stays the 8-decimal BigDecimal.
        assertTrue(
            Regex("""buildZip321Uri\(\s*address\s*,\s*amountZec\s*,\s*memo\s*\)""").containsMatchIn(source),
            "the ZIP-321 request must still be built from amountZec (BigDecimal), not from a formatted string",
        )
    }

    private fun isLocaleAware(expr: String): Boolean {
        if (Regex("""\.(toPlainString|toString)\(\)\s*$""").containsMatchIn(expr)) return false
        return Regex("""[Ll]ocale|stringRes\w*\(|getValue\(\)|convertZatoshiToZecString|toZecStringFull\(""")
            .containsMatchIn(expr)
    }

    /** The argument expressions after `R.string.ai_tier_zec` in its `stringResource(...)` call, split at top level. */
    private fun quoteArguments(): List<String> {
        val key = Regex("""R\.string\.ai_tier_zec\b(?!_)""").find(source)
        checkNotNull(key) { "fixture: AiTopupSheet.kt no longer shows R.string.ai_tier_zec" }
        val args = mutableListOf<String>()
        val current = StringBuilder()
        var depth = 0
        var i = key.range.last + 1
        while (i < source.length) {
            val c = source[i]
            when {
                c == '(' || c == '[' || c == '{' -> {
                    depth++
                    current.append(c)
                }
                (c == ')' || c == ']' || c == '}') && depth == 0 -> break
                c == ')' || c == ']' || c == '}' -> {
                    depth--
                    current.append(c)
                }
                c == ',' && depth == 0 -> {
                    current
                        .toString()
                        .trim()
                        .takeIf { it.isNotEmpty() }
                        ?.let(args::add)
                    current.clear()
                }
                else -> current.append(c)
            }
            i++
        }
        current
            .toString()
            .trim()
            .takeIf { it.isNotEmpty() }
            ?.let(args::add)
        return args
    }
}
