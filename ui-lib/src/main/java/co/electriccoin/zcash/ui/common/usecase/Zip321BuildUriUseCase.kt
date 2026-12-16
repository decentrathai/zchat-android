package co.electriccoin.zcash.ui.common.usecase

import MemoBytes
import NonNegativeAmount
import Payment
import PaymentRequest
import RecipientAddress
import co.electriccoin.zcash.spackle.Twig
import org.zecdev.zip321.ZIP321
import java.math.BigDecimal

class Zip321BuildUriUseCase {
    operator fun invoke(
        address: String,
        amount: BigDecimal,
        memo: String,
    ) = buildUri(
        address = address,
        amount = amount,
        memo = memo,
    )

    private fun buildUri(
        address: String,
        amount: BigDecimal,
        memo: String,
    ): String {
        // ZC-2311: NonNegativeAmount checks the scale, not the value, so an exact amount in scale 9 or more
        // (1.0E-8 = 1 zatoshi) throws. Drop trailing zeros only; a real digit past the zatoshi is refused, never
        // rounded.
        val exactAmount = amount.stripTrailingZeros()
        require(exactAmount.scale() <= ZEC_FRACTION_DIGITS) {
            "ZIP-321 amount has more than $ZEC_FRACTION_DIGITS decimals (scale ${exactAmount.scale()})"
        }
        val payment =
            Payment(
                recipientAddress = RecipientAddress(address),
                nonNegativeAmount = NonNegativeAmount(exactAmount),
                memo =
                    if (memo.isBlank()) {
                        null
                    } else {
                        MemoBytes(memo)
                    },
                otherParams = null,
                label = null,
                message = null
            )

        val paymentRequest = PaymentRequest(payments = listOf(payment))

        val zip321Uri =
            ZIP321.uriString(
                paymentRequest,
                ZIP321.FormattingOptions.UseEmptyParamIndex(omitAddressLabel = true)
            )

        Twig.debug { "Built Zip321 uri (len=${zip321Uri.length})" }

        return zip321Uri
    }
}

private const val ZEC_FRACTION_DIGITS = 8
