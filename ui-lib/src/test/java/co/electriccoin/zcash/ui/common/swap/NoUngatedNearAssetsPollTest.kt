package co.electriccoin.zcash.ui.common.swap

import co.electriccoin.zcash.ui.screen.chat.view.SourceScan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * ZC-2333 (owner W-206, Fable review of ZC-2282): on the Google Play build the address book's Add / Edit contact chain
 * field (AddGenericABContactVM, UpdateGenericABContactVM -> NavigateToSelectSwapBlockchainUseCase) opens
 * SwapBlockchainPickerVM, whose "Try again" calls SwapRepository.requestRefreshAssets(): an endless NEAR 1click
 * tokens poll every 30 s, started outside the W-206 gate.
 *
 * Rule pinned here (comment-stripped main sources): no ungated caller of requestRefreshAssets(). A call is gated when
 * - SwapRepositoryImpl.requestRefreshAssets itself asks the gate (one choke point covers every caller), or
 * - the calling file asks the gate (IsSwapAvailableUseCase / isSwapAvailable), or
 * - the calling file is a swap-screen view model reachable only through a gated entry (SWAP_SCREEN_ONLY); the second
 *   test keeps that list honest: SwapArgs and PayArgs are forwarded only from files that ask the gate, and
 *   SwapAssetPickerArgs is built only by SwapVM and PayVM.
 * requestRefreshAssetsOnce (the status poll of a swap already started) is a different function and stays ungated
 * (ExistingSwapStatusStaysVisibleWhereSwapIsHiddenTest).
 */
class NoUngatedNearAssetsPollTest {
    private val root = SwapGateApi.repoRoot()
    private val mainJava = File(root, "ui-lib/src/main/java")

    @Test
    fun `no main source starts the NEAR assets poll without the swap gate`() {
        val repo = SourceScan.stripComments(SwapGateApi.mainSource("ui/common/repository/SwapRepository.kt"))
        val pollBody = SourceScan.braceBlock(repo, "override fun requestRefreshAssets()")
        if (GATE_NAMES.any { it in pollBody }) return // the repository refuses the poll itself on Play

        val ungated =
            mainKotlin()
                .filter { (_, src) -> CALL.containsMatchIn(src) }
                .filter { (file, src) -> GATE_NAMES.none { it in src } && file.name !in SWAP_SCREEN_ONLY }
                .map { (file, _) -> file.relativeTo(mainJava).path }
                .sorted()
        assertEquals(
            "ZC-2333 (W-206): these start SwapRepository.requestRefreshAssets() (NEAR tokens poll every 30 s) without " +
                "asking IsSwapAvailableUseCase; on the Play build the address-book chain picker reaches them",
            emptyList<String>(),
            ungated,
        )
    }

    @Test
    fun `the swap screens that poll are reachable only through gated entries`() {
        val sources = mainKotlin()
        for (route in listOf("SwapArgs", "PayArgs")) {
            val forward = Regex("""\bforward\(\s*$route\b""")
            val openers = sources.filter { (_, src) -> forward.containsMatchIn(src) }
            assertTrue("no main source forwards $route", openers.isNotEmpty())
            val ungated = openers.filter { (_, src) -> GATE_NAMES.none { it in src } }.map { it.first.name }
            assertEquals("$route must be opened only by entries that ask the swap gate", emptyList<String>(), ungated)
        }
        val pickerBuilders =
            sources
                .filter { (file, src) -> file.name != "SwapAssetPickerScreen.kt" && "SwapAssetPickerArgs(" in src }
                .map { it.first.name }
                .toSet()
        assertEquals(
            "SwapAssetPickerArgs may be opened only from the gated swap screens",
            emptySet<String>(),
            pickerBuilders - setOf("SwapVM.kt", "PayVM.kt"),
        )
    }

    private fun mainKotlin(): List<Pair<File, String>> =
        mainJava
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .map { it to SourceScan.stripComments(it.readText()) }
            .toList()

    private companion object {
        val GATE_NAMES = listOf("IsSwapAvailableUseCase", "isSwapAvailable")

        /** A call of requestRefreshAssets() (not its declaration, not requestRefreshAssetsOnce). */
        val CALL = Regex("""(?<!fun )\brequestRefreshAssets\s*\(\s*\)""")

        /** View models of screens opened only from SwapArgs / PayArgs (checked by the second test). */
        val SWAP_SCREEN_ONLY = setOf("SwapVM.kt", "PayVM.kt", "SwapAssetPickerVM.kt")
    }
}
