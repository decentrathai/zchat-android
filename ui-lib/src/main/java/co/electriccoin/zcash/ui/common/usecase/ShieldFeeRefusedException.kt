package co.electriccoin.zcash.ui.common.usecase

import cash.z.ecc.android.sdk.model.Zatoshi

/**
 * ZC-2997: ShieldFundsUseCase built a shielding proposal it will not submit. Nothing was signed or sent; the
 * error sheet tells the user the real fee so they can open Shield again and confirm it.
 */
sealed class ShieldFeeRefusedException(
    message: String,
) : IllegalStateException(message) {
    /** The proposal charges [fee], more than the [shown] fee the user confirmed. */
    class AboveShownFee(
        val shown: Zatoshi,
        val fee: Zatoshi,
    ) : ShieldFeeRefusedException(
            "shield refused: the proposal fee ${fee.value} zat is above the shown fee ${shown.value} zat"
        )

    /** The proposal's [fee] is at or above the [transparent] amount: too small to shield. */
    class TooSmall(
        val transparent: Zatoshi,
        val fee: Zatoshi,
    ) : ShieldFeeRefusedException(
            "shield refused: the proposal fee ${fee.value} zat is not below the transparent ${transparent.value} zat"
        )
}
