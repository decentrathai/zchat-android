package co.electriccoin.zcash.ui.common.swap

import co.electriccoin.zcash.ui.common.repository.SwapRepository
import co.electriccoin.zcash.ui.common.usecase.NavigateToNearPayUseCase
import co.electriccoin.zcash.ui.screen.chat.view.SourceScan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.InvocationTargetException

/**
 * ZC-2998 (owner W-206): on the Google Play build NEAR Pay is hidden like Swap, not only refused on tap. At HEAD
 * NavigateToNearPayUseCase has no `isAvailable()` (NavigateToSwapUseCase has one, used by WalletTabVM to hide Swap), and
 * HomeVM always builds the Home "Pay" button, so the Play build draws a Pay tile whose tap only shows the "unavailable"
 * notice.
 *
 * Seams the fix adds:
 * - `NavigateToNearPayUseCase.isAvailable(): Boolean` answering the IsSwapAvailableUseCase gate;
 * - HomeVM builds the Pay button only when `navigateToNearPay.isAvailable()` (no tile on Play).
 *
 * Control (green at HEAD, kept so it stays true): SwapBlockchainPickerVM, which the address book opens on Play too,
 * starts no NEAR assets load on open or anywhere else outside the gate.
 */
class NearPayHiddenOnPlayTest {
    @Test
    fun `NEAR Pay use case says it is unavailable on Play and available on foss`() {
        assertEquals("Play: NavigateToNearPayUseCase.isAvailable()", false, nearPayAvailable(isPlayBuild = true))
        assertEquals("foss: NavigateToNearPayUseCase.isAvailable()", true, nearPayAvailable(isPlayBuild = false))
    }

    @Test
    fun `Home builds the Pay button only when NEAR Pay is available`() {
        val vm = SourceScan.stripComments(SwapGateApi.mainSource("ui/screen/home/HomeVM.kt"))
        val at = vm.indexOf("R.string.home_button_pay")
        assertTrue("HomeVM has no Pay button", at > 0)
        assertTrue(
            "ZC-2998: HomeVM builds the Home Pay button without asking navigateToNearPay.isAvailable(), so the Play " +
                "build shows a NEAR Pay tile",
            vm.substring(maxOf(0, at - GATE_WINDOW), at).contains(Regex("""navigateToNearPay\s*\.\s*isAvailable\s*\(\s*\)""")),
        )
    }

    @Test
    fun `control - the blockchain picker starts no NEAR assets load outside the gate`() {
        val src = SourceScan.stripComments(SwapGateApi.mainSource("ui/screen/swap/picker/SwapBlockchainPickerVM.kt"))
        val loads = Regex("""requestRefreshAssets(Once)?\s*\(""").findAll(src).map { it.range.first }.toList()
        val ungated =
            loads.filter { at ->
                val line = src.substring(src.lastIndexOf('\n', at) + 1, at)
                !line.contains(Regex("""if\s*\(\s*isSwapAvailable\s*\(\s*\)\s*\)"""))
            }
        assertEquals("SwapBlockchainPickerVM loads NEAR assets outside `if (isSwapAvailable())`", 0, ungated.size)
    }

    private fun nearPayAvailable(isPlayBuild: Boolean): Boolean {
        val gate = SwapGateApi.isSwapAvailableUseCase(isPlayBuild)
        val useCase =
            SwapGateApi.build(
                NavigateToNearPayUseCase::class.java,
                mapOf(
                    SwapGateApi.NavigationRouterType to SwapGateApi.router(),
                    SwapRepository::class.java to SwapGateApi.RecordingSwapRepository().proxy,
                    gate.javaClass to gate,
                ),
            )
        val method =
            useCase.javaClass.methods.firstOrNull { it.name == "isAvailable" && it.parameterCount == 0 }
                ?: throw AssertionError("missing seam: NavigateToNearPayUseCase.isAvailable(): Boolean (ZC-2998)")
        return try {
            method.invoke(useCase) as Boolean
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    private companion object {
        const val GATE_WINDOW = 400
    }
}
