package co.electriccoin.zcash.ui.common.swap

/**
 * ZC-2282 (owner W-206): may a new swap or NEAR Pay start in this build? The Google Play build (store flavor,
 * `BuildConfig.IS_PLAY_BUILD`) hides Swap and NEAR Pay on every install; the foss build keeps them. The build flag
 * alone decides: no country, account or network value is read.
 *
 * Only the entries that START a swap ask this gate (NavigateToSwapUseCase, NavigateToNearPayUseCase,
 * RequestSwapQuoteUseCase). The status of a swap already started (SwapDetailArgs, the status poll) never asks it.
 */
class IsSwapAvailableUseCase(
    private val isPlayBuild: Boolean,
) {
    operator fun invoke(): Boolean = !isPlayBuild
}
