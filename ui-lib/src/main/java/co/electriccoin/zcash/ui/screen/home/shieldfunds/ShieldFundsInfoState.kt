package co.electriccoin.zcash.ui.screen.home.shieldfunds

import cash.z.ecc.android.sdk.model.Zatoshi
import co.electriccoin.zcash.ui.design.component.ButtonState
import co.electriccoin.zcash.ui.design.component.CheckboxState
import co.electriccoin.zcash.ui.design.component.ModalBottomSheetState

data class ShieldFundsInfoState(
    val transparentAmount: Zatoshi,
    /** W-276 (ZC-2986): the ZIP 317 shielding fee of the transparent funds (WalletAccount.shieldingFee). */
    val shieldingFee: Zatoshi,
    override val onBack: () -> Unit,
    val checkbox: CheckboxState,
    val primaryButton: ButtonState,
    val secondaryButton: ButtonState,
) : ModalBottomSheetState
