package co.electriccoin.zcash.ui.common.swap

import co.electriccoin.zcash.ui.common.datasource.NearSwapDataSourceImpl
import co.electriccoin.zcash.ui.common.usecase.GetORSwapQuoteUseCase
import co.electriccoin.zcash.ui.common.usecase.GetSwapStatusUseCase
import co.electriccoin.zcash.ui.screen.chat.view.SourceScan
import co.electriccoin.zcash.ui.screen.swap.detail.SwapDetailVM
import co.electriccoin.zcash.ui.screen.transactionhistory.ActivityHistoryVM
import co.electriccoin.zcash.ui.screen.transactionhistory.widget.ActivityWidgetVM
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ZC-2282 (owners W-203, W-206): a swap the user already started keeps its status where new swaps are hidden. The activity
 * list (ActivityHistoryVM, ActivityWidgetVM) opens SwapDetailArgs(depositAddress); SwapDetailVM reads
 * GetORSwapQuoteUseCase -> GetSwapStatusUseCase, which polls NEAR through SwapRepository.requestRefreshAssetsOnce and
 * SwapDataSource.checkSwapStatus (NearSwapDataSourceImpl) every 30 s until the status is terminal (refund included).
 *
 * Guard (green before the fix and after): none of these asks the Play swap gate, the detail route stays registered,
 * and the asset load the status poll needs is not gated. The gate belongs on the entries that START a swap.
 */
class ExistingSwapStatusStaysVisibleWhereSwapIsHiddenTest {
    @Test
    fun `the swap status path never asks the Play swap gate`() {
        val statusPath =
            listOf(
                ActivityHistoryVM::class.java,
                ActivityWidgetVM::class.java,
                SwapDetailVM::class.java,
                GetORSwapQuoteUseCase::class.java,
                GetSwapStatusUseCase::class.java,
                NearSwapDataSourceImpl::class.java,
            )
        val gated =
            statusPath
                .filter { type ->
                    type.constructors.any { c -> c.parameterTypes.any { it.simpleName in GATE_TYPES } }
                }.map { it.simpleName }
        assertEquals("an earlier swap's status must stay viewable where new swaps are hidden", emptyList<String>(), gated)
    }

    @Test
    fun `the swap detail route stays registered and the activity list still opens it`() {
        val graph = SourceScan.stripComments(SwapGateApi.mainSource("ui/WalletNavGraph.kt"))
        assertTrue("WalletNavGraph must keep composable<SwapDetailArgs>", Regex("""composable<SwapDetailArgs>""").containsMatchIn(graph))
        for (vm in listOf("ui/screen/transactionhistory/ActivityHistoryVM.kt", "ui/screen/transactionhistory/widget/ActivityWidgetVM.kt")) {
            val src = SourceScan.stripComments(SwapGateApi.mainSource(vm))
            assertTrue("$vm must still open SwapDetailArgs", "forward(SwapDetailArgs(" in src)
            assertFalse("$vm must not ask the Play swap gate", GATE_NAMES.any { it in src })
        }
    }

    @Test
    fun `the asset load the status poll needs is not gated`() {
        val repo = SourceScan.stripComments(SwapGateApi.mainSource("ui/common/repository/SwapRepository.kt"))
        val once = SourceScan.braceBlock(repo, "override suspend fun requestRefreshAssetsOnce")
        assertFalse("SwapRepositoryImpl.requestRefreshAssetsOnce must not ask the gate:\n$once", GATE_NAMES.any { it in once })
        val status = SourceScan.stripComments(SwapGateApi.mainSource("ui/common/usecase/GetSwapStatusUseCase.kt"))
        assertFalse("GetSwapStatusUseCase must not ask the gate", GATE_NAMES.any { it in status })
    }

    private companion object {
        val GATE_TYPES = setOf("IsSwapAvailableUseCase")
        val GATE_NAMES = listOf("IsSwapAvailable", "isSwapAvailable", "SwapAvailability")
    }
}
