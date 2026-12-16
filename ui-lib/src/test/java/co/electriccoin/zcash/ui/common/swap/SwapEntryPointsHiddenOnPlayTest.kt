package co.electriccoin.zcash.ui.common.swap

import co.electriccoin.zcash.ui.common.datasource.AccountDataSource
import co.electriccoin.zcash.ui.common.datasource.WalletSnapshotDataSource
import co.electriccoin.zcash.ui.common.model.WalletSnapshot
import co.electriccoin.zcash.ui.common.repository.SwapRepository
import co.electriccoin.zcash.ui.common.usecase.GetWalletAccountsUseCase
import co.electriccoin.zcash.ui.common.usecase.NavigateToNearPayUseCase
import co.electriccoin.zcash.ui.common.usecase.NavigateToSwapUseCase
import co.electriccoin.zcash.ui.common.usecase.ObserveSelectedWalletAccountUseCase
import co.electriccoin.zcash.ui.keystone.RouteRecordingNavigationRouter
import co.electriccoin.zcash.ui.keystone.TwoAccountDataSource
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.view.SourceScan
import co.electriccoin.zcash.ui.screen.wallettab.WalletTabVM
import co.electriccoin.zcash.ui.screen.whatsnew.upgrade.PostUpgradeNotice
import co.electriccoin.zcash.ui.screen.whatsnew.upgrade.PostUpgradeRules
import co.electriccoin.zcash.ui.screen.whatsnew.upgrade.PostUpgradeState
import co.electriccoin.zcash.ui.screen.whatsnew.upgrade.PostUpgradeStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy

/**
 * ZC-2282 (owner W-206): in the Google Play build every Swap and NEAR Pay entry is hidden and unreachable, on every
 * install (no country decides):
 *
 * - Wallet tab Swap button (WalletTabView -> WalletTabVM.onSwap -> NavigateToSwapUseCase -> SwapArgs);
 * - onboarding "Get ZEC" -> "Use In-App Swap" (OnboardingGetZecView -> OnboardingGuideVM.completeOnboardingAndShowSwap,
 *   which today falls back to a direct forward(SwapArgs));
 * - Home Swap and Pay buttons (HomeVM -> NavigateToSwapUseCase / NavigateToNearPayUseCase -> PayArgs, the NEAR 1Click
 *   cross-chain pay flow);
 * - any route into swap (a deep link included) goes through the gated use case, which refuses with the neutral
 *   SwapUnavailableArgs notice (text R.string.swap_unavailable_region) instead of opening the screen.
 *
 * On foss every entry works as today (controls). The refusal never starts the asset load (no NEAR call).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SwapEntryPointsHiddenOnPlayTest {
    private lateinit var collector: CoroutineScope

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        collector = CoroutineScope(Dispatchers.Main)
    }

    @After
    fun tearDown() {
        collector.cancel()
        runBlocking { withTimeoutOrNull(5_000L) { collector.coroutineContext[kotlinx.coroutines.Job]?.join() } }
        Dispatchers.resetMain()
    }

    // ------------------------------------------------------------------------------------------- the two use cases

    @Test
    fun `Swap use case on Play opens no swap screen, loads no assets and shows the neutral notice`() =
        runBlocking {
            SwapGateApi.requireGateParameter(NavigateToSwapUseCase::class.java)
            val (router, repo) = runEntry(NavigateToSwapUseCase::class.java, isPlayBuild = true)
            assertFalse("Play must not open the swap screen: ${router.commands}", "forward(SwapArgs)" in router.commands)
            assertEquals("Play must not start the NEAR asset load", emptyList<String>(), repo.calls)
            assertEquals(listOf("forward(SwapUnavailableArgs)"), router.commands)
        }

    @Test
    fun `control - Swap use case opens Swap on foss`() =
        runBlocking {
            SwapGateApi.requireGateParameter(NavigateToSwapUseCase::class.java)
            val (router, repo) = runEntry(NavigateToSwapUseCase::class.java, isPlayBuild = false)
            assertEquals("foss", listOf("forward(SwapArgs)"), router.commands)
            assertEquals("foss", listOf("requestRefreshAssets"), repo.calls)
        }

    @Test
    fun `NEAR Pay use case on Play opens no pay screen and shows the neutral notice`() =
        runBlocking {
            SwapGateApi.requireGateParameter(NavigateToNearPayUseCase::class.java)
            val (router, repo) = runEntry(NavigateToNearPayUseCase::class.java, isPlayBuild = true)
            assertFalse("Play must not open NEAR Pay: ${router.commands}", "forward(PayArgs)" in router.commands)
            assertEquals(emptyList<String>(), repo.calls)
            assertEquals(listOf("forward(SwapUnavailableArgs)"), router.commands)
        }

    @Test
    fun `control - NEAR Pay use case opens Pay on foss`() =
        runBlocking {
            SwapGateApi.requireGateParameter(NavigateToNearPayUseCase::class.java)
            val (router, _) = runEntry(NavigateToNearPayUseCase::class.java, isPlayBuild = false)
            assertEquals("foss", listOf("forward(PayArgs)"), router.commands)
        }

    // ------------------------------------------------------------------------------------------- Wallet tab

    @Test
    fun `Wallet tab hides its Swap button on Play and its tap opens nothing`() =
        runBlocking {
            val router = SwapGateApi.router()
            val vm = walletTab(router, isPlayBuild = true)
            val visible = swapAvailable(vm)
            delay(200)
            assertFalse("Play: WalletTabVM.isSwapAvailable must be false", visible.value)
            vm.onSwap()
            delay(100)
            assertFalse("Play: onSwap must not open Swap: ${router.commands}", "forward(SwapArgs)" in router.commands)
        }

    @Test
    fun `control - Wallet tab shows Swap on foss`() =
        runBlocking {
            val vm = walletTab(SwapGateApi.router(), isPlayBuild = false)
            val visible = swapAvailable(vm)
            assertTrue("foss: Swap must show", withTimeout(2_000L) { visible.first { it } })
        }

    @Test
    fun `Wallet tab view draws the Swap button only when it is available`() {
        val view = SourceScan.stripComments(SwapGateApi.mainSource("ui/screen/wallettab/WalletTabView.kt"))
        assertTrue(
            "WalletTabView must take onSwap: (() -> Unit)? (null = no Swap button)",
            Regex("""onSwap:\s*\(\(\)\s*->\s*Unit\)\?""").containsMatchIn(view),
        )
        val at = view.indexOf("R.string.home_button_swap")
        assertTrue("WalletTabView has no Swap button", at > 0)
        assertTrue(
            "the Swap button must sit inside `if (onSwap != null)`",
            view.substring(maxOf(0, at - 400), at).contains(Regex("""if\s*\(\s*onSwap\s*!=\s*null\s*\)""")),
        )
        val screen = SourceScan.stripComments(SwapGateApi.mainSource("ui/screen/wallettab/AndroidWalletTab.kt"))
        assertTrue("AndroidWalletTab must pass onSwap from WalletTabVM.isSwapAvailable", "isSwapAvailable" in screen)
    }

    // ------------------------------------------------------------------------------------------- onboarding, routes

    @Test
    fun `onboarding Get ZEC shows In-App Swap only when it is available`() {
        val view = SourceScan.stripComments(SwapGateApi.mainSource("ui/screen/onboarding/view/OnboardingGetZecView.kt"))
        assertTrue(
            "OnboardingGetZecView must take onInAppSwap: (() -> Unit)? (null = no In-App Swap option)",
            Regex("""onInAppSwap:\s*\(\(\)\s*->\s*Unit\)\?""").containsMatchIn(view),
        )
        val at = view.indexOf("R.string.onboarding_getzec_swap_title")
        assertTrue("OnboardingGetZecView has no In-App Swap option", at > 0)
        assertTrue(
            "the In-App Swap option must sit inside `if (onInAppSwap != null)`",
            view.substring(maxOf(0, at - 400), at).contains(Regex("""if\s*\(\s*onInAppSwap\s*!=\s*null\s*\)""")),
        )
        val screen = SourceScan.stripComments(SwapGateApi.mainSource("ui/screen/onboarding/AndroidOnboardingGetZec.kt"))
        assertTrue("AndroidOnboardingGetZec must pass onInAppSwap from OnboardingGuideVM.isSwapAvailable", "isSwapAvailable" in screen)
    }

    @Test
    fun `only the gated use cases open Swap or NEAR Pay`() {
        val main = File(SwapGateApi.repoRoot(), "ui-lib/src/main/java")
        val opens = Regex("""(forward|replace|replaceAll)\(\s*(SwapArgs|PayArgs)\b""")
        val allowed = setOf("NavigateToSwapUseCase.kt", "NavigateToNearPayUseCase.kt")
        val offenders =
            main
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" && it.name !in allowed }
                .filter { opens.containsMatchIn(SourceScan.stripComments(it.readText())) }
                .map { it.relativeTo(main).path }
                .sorted()
                .toList()
        assertEquals(
            "these files open Swap/Pay around the ZC-2282 gate (a deep link or menu must call the gated use case)",
            emptyList<String>(),
            offenders,
        )
    }

    // ------------------------------------------------------------------------------------------- helpers

    private suspend fun runEntry(
        type: Class<*>,
        isPlayBuild: Boolean,
    ): Pair<RouteRecordingNavigationRouter, SwapGateApi.RecordingSwapRepository> {
        val router = SwapGateApi.router()
        val repo = SwapGateApi.RecordingSwapRepository()
        val gate = SwapGateApi.isSwapAvailableUseCase(isPlayBuild)
        val entry =
            SwapGateApi.build(
                type,
                mapOf(
                    SwapGateApi.NavigationRouterType to router,
                    SwapRepository::class.java to repo.proxy,
                    gate.javaClass to gate,
                ),
            )
        SwapGateApi.invokeEntry(entry!!)
        return router to repo
    }

    private fun swapAvailable(vm: WalletTabVM): StateFlow<Boolean> {
        val getter =
            vm.javaClass.methods.firstOrNull {
                it.parameterCount == 0 && it.name in setOf("isSwapAvailable", "getSwapAvailable", "getIsSwapAvailable")
            } ?: throw AssertionError("missing seam: WalletTabVM.isSwapAvailable: StateFlow<Boolean> (ZC-2282)")

        @Suppress("UNCHECKED_CAST")
        val flow = getter.invoke(vm) as StateFlow<Boolean>
        collector.launch { flow.collect { } }
        return flow
    }

    /** The real WalletTabVM with the real, gated NavigateToSwapUseCase; unused use cases are allocated raw. */
    private suspend fun walletTab(
        router: RouteRecordingNavigationRouter,
        isPlayBuild: Boolean,
    ): WalletTabVM {
        val gate = SwapGateApi.isSwapAvailableUseCase(isPlayBuild)
        val accounts: AccountDataSource = TwoAccountDataSource.zashiOnly()
        val repo = SwapGateApi.RecordingSwapRepository()
        val navigateToSwap =
            SwapGateApi.build(
                NavigateToSwapUseCase::class.java,
                mapOf(SwapGateApi.NavigationRouterType to router, SwapRepository::class.java to repo.proxy, gate.javaClass to gate),
            )
        val constructor = WalletTabVM::class.java.constructors.single()
        val args =
            constructor.parameterTypes.map { type ->
                when {
                    type == SwapGateApi.NavigationRouterType -> router
                    type == NavigateToSwapUseCase::class.java -> navigateToSwap
                    type == gate.javaClass -> gate
                    type == ObserveSelectedWalletAccountUseCase::class.java -> ObserveSelectedWalletAccountUseCase(accounts)
                    type == GetWalletAccountsUseCase::class.java -> GetWalletAccountsUseCase(accounts)
                    type == ZchatPreferences::class.java -> unusedPreferences()
                    type == PostUpgradeNotice::class.java -> noCatchUpNotice()
                    type == WalletSnapshotDataSource::class.java -> noWalletSnapshot()
                    else -> allocate(type)
                }
            }
        return constructor.newInstance(*args.toTypedArray()) as WalletTabVM
    }

    private fun noCatchUpNotice(): PostUpgradeNotice =
        PostUpgradeNotice(
            object : PostUpgradeStore {
                override fun read() = PostUpgradeState()

                override fun write(state: PostUpgradeState) = true
            },
            PostUpgradeRules.NOTICE_VERSION_CODE,
        )

    private fun noWalletSnapshot(): WalletSnapshotDataSource =
        object : WalletSnapshotDataSource {
            override fun observe(): StateFlow<WalletSnapshot?> = MutableStateFlow(null)
        }

    private fun unusedPreferences(): ZchatPreferences =
        Proxy.newProxyInstance(ZchatPreferences::class.java.classLoader, arrayOf(ZchatPreferences::class.java)) { p, method, a ->
            when (method.name) {
                "hashCode" -> System.identityHashCode(p)
                "equals" -> p === a?.get(0)
                "toString" -> "ZC2282UnusedPreferences"
                else -> error("not used in this test: ${method.name}")
            }
        } as ZchatPreferences

    private fun allocate(type: Class<*>): Any {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return checkNotNull(unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, type))
    }
}
