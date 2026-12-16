package co.electriccoin.zcash.ui.screen.request.ext

import android.content.Context
import android.icu.text.DecimalFormat
import android.icu.text.NumberFormat
import cash.z.ecc.android.sdk.model.FRACTION_DIGITS
import co.electriccoin.zcash.ui.design.util.getPreferredLocale
import java.math.BigDecimal
import java.math.BigInteger
import java.text.ParseException

private fun requestNumberFormat(context: Context): NumberFormat =
    DecimalFormat
        .getInstance(
            context.resources.configuration.getPreferredLocale(),
            NumberFormat.NUMBERSTYLE
        ).apply {
            roundingMode = android.icu.math.BigDecimal.ROUND_HALF_EVEN // aka Bankers rounding
            maximumFractionDigits = FRACTION_DIGITS
            minimumFractionDigits = FRACTION_DIGITS
        }

internal fun String.convertToDouble(context: Context): Double? =
    try {
        requestNumberFormat(context).parse(this).toDouble()
    } catch (e: ParseException) {
        null
    }

/**
 * ZC-2311: the same locale-aware parse as [convertToDouble], but exact: the number never passes through a Double,
 * so 0.00000001 stays 1 zatoshi (a Double gives 1.0E-8, scale 9, which ZIP-321's NonNegativeAmount refuses).
 * Returns null when the text cannot be read as a finite number.
 */
internal fun String.convertToBigDecimal(context: Context): BigDecimal? {
    val parsed =
        try {
            requestNumberFormat(context)
                .apply { (this as? DecimalFormat)?.isParseBigDecimal = true }
                .parse(this)
        } catch (e: ParseException) {
            null
        }
    return when (parsed) {
        is BigDecimal -> parsed
        is android.icu.math.BigDecimal -> parsed.toBigDecimal()
        is BigInteger -> BigDecimal(parsed)
        is Long, is Int, is Short, is Byte -> BigDecimal.valueOf(parsed.toLong())
        // A Double (NaN, infinity, or a format that is not a DecimalFormat) is not an exact amount
        else -> null
    }
}
