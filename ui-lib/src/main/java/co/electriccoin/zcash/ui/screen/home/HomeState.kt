package co.electriccoin.zcash.ui.screen.home

import androidx.compose.runtime.Immutable
import co.electriccoin.zcash.ui.design.component.BigIconButtonState

@Immutable
data class HomeState(
    val firstButton: BigIconButtonState,
    val secondButton: BigIconButtonState,
    /** NEAR Pay; null when swaps are unavailable (Google Play build, ZC-2998). */
    val thirdButton: BigIconButtonState?,
    /** Swap; null when swaps are unavailable (Google Play build, ZC-2998). */
    val fourthButton: BigIconButtonState?,
    val message: HomeMessageState?
)

@Immutable
data object HomeRestoreSuccessDialogState
