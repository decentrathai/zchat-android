package co.electriccoin.zcash.ui.screen.transactionhistory.widget

import co.electriccoin.zcash.ui.common.usecase.ActivityData

/**
 * ZC-2800: what wallet home's Activity shows. A swap's status refreshes only while its row is displayed, so in-progress
 * swaps (any status that is not SwapStatus.isTerminal) are pinned first, newest first, at most [MAX_PINNED_SWAPS];
 * the newest other items fill the list to [MAX_SHOWN]. A swap is an into-ZEC swap (BySwap) or a ZEC send with swap
 * metadata (ByTransaction).
 */
object HomeActivitySelection {
    const val MAX_SHOWN = 5
    const val MAX_PINNED_SWAPS = 2

    /** [activities] newest first, as GetActivitiesUseCase emits them. */
    fun select(activities: List<ActivityData>): List<ActivityData> {
        val pinned =
            activities.indices
                .filter { isInProgressSwap(activities[it]) }
                .take(MAX_PINNED_SWAPS)
                .toSet()
        val rest =
            activities
                .filterIndexed { index, _ -> index !in pinned }
                .take(MAX_SHOWN - pinned.size)
        return pinned.sorted().map { activities[it] } + rest
    }

    private fun isInProgressSwap(activity: ActivityData): Boolean {
        val status =
            when (activity) {
                is ActivityData.BySwap -> activity.swap.status
                is ActivityData.ByTransaction -> activity.metadata.swapMetadata?.status
            }
        return status != null && !status.isTerminal
    }
}
