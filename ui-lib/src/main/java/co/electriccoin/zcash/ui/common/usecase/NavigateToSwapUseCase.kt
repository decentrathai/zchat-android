package co.electriccoin.zcash.ui.common.usecase

import co.electriccoin.zcash.ui.NavigationRouter
import co.electriccoin.zcash.ui.common.repository.SwapRepository
import co.electriccoin.zcash.ui.common.swap.IsSwapAvailableUseCase
import co.electriccoin.zcash.ui.screen.swap.SwapArgs
import co.electriccoin.zcash.ui.screen.swap.unavailable.SwapUnavailableArgs

class NavigateToSwapUseCase(
    private val swapRepository: SwapRepository,
    private val navigationRouter: NavigationRouter,
    // ZC-2282 (W-206): the Google Play build opens no new swap; it shows the neutral notice instead.
    private val isSwapAvailable: IsSwapAvailableUseCase,
    // private val ephemeralAddressRepository: EphemeralAddressRepository,
    // private val isEphemeralAddressLocked: IsEphemeralAddressLockedUseCase,
    // private val createIncreaseEphemeralGapLimitProposal: CreateIncreaseEphemeralGapLimitProposalUseCase,
    // private val navigateToError: NavigateToErrorUseCase
) {
    /** False in the Google Play build: its Swap entries are not shown (ZC-2282, W-206). */
    fun isAvailable(): Boolean = isSwapAvailable()

    operator fun invoke() {
        if (!isSwapAvailable()) {
            // No asset load, no NEAR call: nothing about a swap starts.
            navigationRouter.forward(SwapUnavailableArgs)
            return
        }
        swapRepository.requestRefreshAssets()
        navigationRouter.forward(SwapArgs)
        // try {
        //     if (ephemeralAddressRepository.get() == null) {
        //         ephemeralAddressRepository.create()
        //     }
        //     when (isEphemeralAddressLocked()) {
        //         EphemeralLockState.LOCKED -> {
        //             createIncreaseEphemeralGapLimitProposal()
        //             navigationRouter.forward(SwapArgs, EphemeralLockArgs)
        //         }
        //         EphemeralLockState.UNLOCKING,
        //         EphemeralLockState.UNLOCKED -> navigationRouter.forward(SwapArgs)
        //     }
        // } catch (e: Exception) {
        //     navigateToError(ErrorArgs.General(e))
        // }
    }
}
