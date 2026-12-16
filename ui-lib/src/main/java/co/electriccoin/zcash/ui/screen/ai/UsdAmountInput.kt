package co.electriccoin.zcash.ui.screen.ai

import co.electriccoin.zcash.ui.design.component.AmountUnit
import co.electriccoin.zcash.ui.design.util.AmountEditResult
import co.electriccoin.zcash.ui.design.util.AmountFieldState
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

/** Cents: a custom USD top-up keeps at most two decimals. */
internal const val MAX_USD_DECIMALS = 2

/**
 * The AI top-up custom USD field's next state after a keystroke or a paste ([raw] is what Compose proposes).
 *
 * F1 (fix-all 2.13.0): the shared amount reader. A typed comma, point or Arabic decimal separator (U+066B) is the
 * decimal point, so "12,50" typed on a Spanish or Serbian keyboard is $12.50 (C8, round 7 review finding 25: the comma
 * used to be dropped and "12,50" became "1250"); a second mark or a third decimal typed is ignored, so a mark never
 * makes the whole-dollar part bigger. A paste is read by its structure: "1,000.50" and "1.000,50" are $1000.50, a
 * pasted "$12" is $12, and a paste that reads two ways ("1,000") asks which one was meant. A pasted "5 ZEC" is refused,
 * never billed as $5 (T1 fixup, X-F1-1). The amount that counts is [AmountFieldState.settled] ('.' decimal point), ""
 * while a question is open, so no tier is offered until a tap. [selectionBefore] is the field's selection before the edit
 * (QA2 m4, ZC-1759), null when it is not known.
 */
@JvmOverloads
internal fun acceptUsdAmountInput(
    field: AmountFieldState,
    raw: String,
    locale: Locale,
    selectionBefore: IntRange? = null
): AmountFieldState = acceptUsdAmountInputResult(field, raw, locale, selectionBefore).state

/** QA2 m8 (ZC-1780): [acceptUsdAmountInput] and whether the machine took the edit (false: [field] stays as it is). */
internal fun acceptUsdAmountInputResult(
    field: AmountFieldState,
    raw: String,
    locale: Locale,
    selectionBefore: IntRange?
): AmountEditResult<AmountFieldState> =
    field.editResult(raw, locale, AmountUnit.USD.maxDecimals, AmountUnit.USD, true, selectionBefore)

/**
 * The largest custom top-up the app quotes, in whole USD: the owner's starting maximum of $1,000 per top-up (ZC-2556,
 * W-230.1). The server also applies a per-account daily limit of $1,000 (W-231). The limit stays well under the
 * server's per-deposit credit cap of $10,000 (backend ADMIN_CREDIT_MAX_MICRO_USD), so a quoted deposit valued at a ZEC
 * price up to 25% off the quote's (ZC-2540) is never above that cap.
 * Server tiers above this limit are not offered either (AiApiClient.topupAddress).
 * (AiApiClient.MAX_USD is a different bound: it sanitizes USD values the server sends back.)
 */
internal const val MAX_CUSTOM_TOPUP_USD = 1_000L

/**
 * The whole-dollar top-up for the custom field [text] (its settled '.' text), or null when there is none.
 *
 * Downstream tiers are whole USD (Int). Require >= $1.00 and round DOWN to the whole dollar (F1: $1000.50 bills $1000,
 * never more than was typed; the sheet shows the billed "$1000 USD" before paying). Never silently coerce a sub-dollar
 * amount to $1: sub-$1 input shows a hint instead.
 */
internal fun customUsdTier(text: String): Int? {
    val whole = customWholeUsd(text) ?: return null
    return when {
        whole < BigDecimal.ONE -> null
        // ZC-2540: above the server's credit limit there is no quote (the sheet shows ai_max_topup), never a silent
        // clamp to a different amount. Checked on the whole-dollar BigDecimal BEFORE narrowing to Int, so a huge
        // fat-fingered amount (> 2^31) never wraps to a bogus or negative tier.
        whole > BigDecimal.valueOf(MAX_CUSTOM_TOPUP_USD) -> null
        else -> whole.toInt()
    }
}

/** ZC-2540: true when the custom field [text] (its settled '.' text) asks for more than [MAX_CUSTOM_TOPUP_USD]. */
internal fun customUsdOverLimit(text: String): Boolean =
    customWholeUsd(text)?.let { it > BigDecimal.valueOf(MAX_CUSTOM_TOPUP_USD) } == true

/** The whole-dollar value of [text], rounded DOWN (F1), or null when it is not a number. */
private fun customWholeUsd(text: String): BigDecimal? =
    text
        .takeIf { it.any(Char::isDigit) }
        ?.toBigDecimalOrNull()
        ?.setScale(0, RoundingMode.DOWN)
