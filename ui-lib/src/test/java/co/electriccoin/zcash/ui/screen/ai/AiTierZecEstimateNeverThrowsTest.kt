package co.electriccoin.zcash.ui.screen.ai

import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * ZC-2521: AiTopupSheet.kt formats the ZEC estimate of a top-up tier inside composition as
 * `Zatoshi(amountZec.movePointRight(8).setScale(0, RoundingMode.HALF_UP).longValueExact())`. Both inputs come
 * unbounded from the server (AiApiClient reads the tiers with `getInt`, the price is only checked `> 0`):
 * - an absurdly small price (1e-12 USD/ZEC) makes the zatoshi count exceed Long.MAX, so `longValueExact()` throws
 *   ArithmeticException;
 * - a negative tier makes `Zatoshi(...)` throw IllegalArgumentException.
 * Either crash happens while the sheet is drawn.
 *
 * Wanted: the arithmetic moves into a pure function in package `co.electriccoin.zcash.ui.screen.ai` (AiTopupSheet.kt
 * or UsdAmountInput.kt):
 *
 * ```
 * internal fun aiTierZecEstimateZatoshi(tierUsd: Int, zecUsdPrice: Double): Long?
 * ```
 *
 * It returns the exact zatoshi count of `tierUsd / zecUsdPrice` rounded HALF_UP to 8 decimals (the same value the
 * ZIP-321 request uses), and `null` for a negative tier, a non-finite or non-positive price, or a result that does not
 * fit a Long. The sheet shows `R.string.ai_tier_zec_unavailable` on `null`.
 */
class AiTierZecEstimateNeverThrowsTest {
    private fun expectedZatoshi(
        tierUsd: Int,
        zecUsdPrice: Double
    ): Long =
        BigDecimal(tierUsd)
            .divide(BigDecimal.valueOf(zecUsdPrice), 8, RoundingMode.HALF_UP)
            .movePointRight(8)
            .longValueExact()

    @Test
    fun `a normal tier and price give the exact zatoshi count`() {
        assertEquals(expectedZatoshi(5, 714.86), aiTierZecEstimateZatoshi(5, 714.86))
    }

    @Test
    fun `a large tier at a normal price gives the exact zatoshi count`() {
        assertEquals(expectedZatoshi(1_000_000, 714.86), aiTierZecEstimateZatoshi(1_000_000, 714.86))
    }

    @Test
    fun `an absurdly small server price gives null instead of an overflow`() {
        assertNull(aiTierZecEstimateZatoshi(5, 1e-12))
    }

    @Test
    fun `a negative server tier gives null`() {
        assertNull(aiTierZecEstimateZatoshi(-5, 714.86))
    }

    @Test
    fun `a non-finite or non-positive price gives null`() {
        assertNull(aiTierZecEstimateZatoshi(5, Double.NaN))
        assertNull(aiTierZecEstimateZatoshi(5, Double.POSITIVE_INFINITY))
        assertNull(aiTierZecEstimateZatoshi(5, 0.0))
        assertNull(aiTierZecEstimateZatoshi(5, -714.86))
    }
}
