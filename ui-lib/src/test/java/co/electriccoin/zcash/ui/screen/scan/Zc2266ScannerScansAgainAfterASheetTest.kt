package co.electriccoin.zcash.ui.screen.scan

import androidx.lifecycle.viewModelScope
import cash.z.ecc.android.sdk.model.Account
import cash.z.ecc.android.sdk.model.Zatoshi
import co.electriccoin.zcash.ui.NavigationCommand
import co.electriccoin.zcash.ui.NavigationRouter
import co.electriccoin.zcash.ui.common.datasource.AccountDataSource
import co.electriccoin.zcash.ui.common.datasource.InsufficientFundsException
import co.electriccoin.zcash.ui.common.model.WalletAccount
import co.electriccoin.zcash.ui.common.model.ZashiAccount
import co.electriccoin.zcash.ui.common.provider.SynchronizerProvider
import co.electriccoin.zcash.ui.common.repository.KeystoneProposalRepository
import co.electriccoin.zcash.ui.common.repository.ZashiProposalRepository
import co.electriccoin.zcash.ui.common.usecase.OnAddressScannedUseCase
import co.electriccoin.zcash.ui.common.usecase.OnZip321ScannedUseCase
import co.electriccoin.zcash.ui.common.usecase.PrefillRestoreSeedUseCase
import co.electriccoin.zcash.ui.common.usecase.PrefillSendData
import co.electriccoin.zcash.ui.common.usecase.PrefillSendUseCase
import co.electriccoin.zcash.ui.common.usecase.PrefillZchatUseCase
import co.electriccoin.zcash.ui.common.usecase.Zip321ParseUriValidationUseCase
import co.electriccoin.zcash.ui.common.usecase.Zip321ParseUriValidationUseCase.Zip321ParseUriValidation
import co.electriccoin.zcash.ui.common.usecase.syntheticZashiAccount
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.viewmodel.RelayKeyBinding
import co.electriccoin.zcash.ui.screen.chat.viewmodel.RelayKeyStore
import co.electriccoin.zcash.ui.screen.chat.viewmodel.SyntheticUnifiedAddress
import co.electriccoin.zcash.ui.screen.error.NavigateToErrorUseCase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.Collections
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.reflect.KClass
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * ZC-2266 (1) (2.13.1 camera retest, 19 Nov, HONOR, Play app io.zchat and foss debug, a wallet with 0 zatoshi):
 * Wallet > Send > Scan of a payment request puts a sheet over the live scanner ("Not enough to send", or the error
 * sheet). After OK the scanner is back on screen with the camera live and the code in frame, but nothing is decoded
 * again for 40 to 105 s; Cancel + Scan decodes in about 3 s.
 *
 * At HEAD, ScanZashiAddressVM.onZip321Scanned sets `hasBeenScannedSuccessfully = true` once OnZip321ScannedUseCase
 * returns, whatever the use case did, and onScanned ignores every later result while it is set. The use case leaves
 * the scanner under a sheet in the SEND flow (forward(InsufficientFundsArgs), and navigateToErrorUseCase's
 * forward(ErrorDialog) for a refused request), so once the sheet is dismissed the scanner can never hand on another
 * code. (ScanCameraView's own latches, QrCodeAnalyzer.hasScanned and scanResultState, are re-armed only when the
 * state turns INVALID, and it stays VALID here; that half lives in Compose and CameraX and is checked on the phone.)
 *
 * Wanted: whenever a scanned payment request leaves the scanner on screen (a sheet over it), the next code scanned
 * after the sheet is dismissed reaches the handler. Checked for the two sheets the SEND flow puts over the scanner:
 * the refusal of a two-payment request (ScannedMultiPaymentException) and the shortfall. If a fix takes the user back
 * to the Send form instead (ZC-2266 part 2, Zc2266ScannedRequestOverBalanceOpensSendFormTest), the scanner is gone
 * and that case has nothing more to check here.
 *
 * Harness: org.zecdev.zip321 is Java 21 bytecode and cannot load on the Java 17 test JVM, so the parse in onScanned
 * can never answer Valid here. The first result (the payment request) is therefore handed to the view model's
 * zip321 step, the private suspend `onZip321Scanned(Zip321ParseUriValidation.Valid)`, by reflection, with a scan
 * result allocated without its PaymentRequest. The second result goes through the public onScanned,
 * the same entry the camera uses (a contact code, see SECOND_SCAN); in the SEND flow it prefills Send with that
 * address. All values are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Zc2266ScannerScansAgainAfterASheetTest {
    private val vms = mutableListOf<ScanZashiAddressVM>()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        vms.forEach { it.viewModelScope.cancel() }
        vms.clear()
        Dispatchers.resetMain()
    }

    @Test
    fun the_scanner_takes_the_next_code_after_the_refusal_sheet_is_dismissed() =
        runBlocking { assertScansAgainAfterTheSheet(payments = 2, case = "two-payment refusal") }

    @Test
    fun the_scanner_takes_the_next_code_after_the_not_enough_to_send_sheet_is_dismissed() =
        runBlocking { assertScansAgainAfterTheSheet(payments = 1, case = "not enough to send") }

    /** Control: on a fresh scanner the same second code reaches the handler, so the harness can see it. */
    @Test
    fun a_fresh_scanner_hands_a_plain_address_to_send_harness_control() =
        runBlocking {
            coroutineScope {
                val world = World()
                val vm = world.scanVm()
                val prefilled =
                    async(Dispatchers.Default) { withTimeoutOrNull(SECOND_SCAN_TIMEOUT_MS) { world.prefillSend().first() } }
                yield()
                vm.onScanned(SECOND_SCAN).join()
                val sent =
                    assertIs<PrefillSendData.FromAddressScan>(
                        prefilled.await(),
                        "control: ${world.router.snapshot()} state=${vm.state.value}",
                    )
                assertEquals(SECOND_CODE, sent.address)
                assertEquals(listOf("back()"), world.router.snapshot())
            }
        }

    private suspend fun assertScansAgainAfterTheSheet(
        payments: Int,
        case: String
    ) = coroutineScope {
        val world = World()
        world.zip321.paymentCountOf = { payments }
        val vm = world.scanVm()

        // 1. The camera decodes the payment request.
        handToZip321Step(vm, scan())
        val afterFirst = world.router.snapshot()

        if (!world.router.scannerUnderASheet()) {
            // The scan left the scanner (e.g. back to the Send form): no sheet to dismiss, nothing more to check.
            return@coroutineScope
        }

        // 2. The user taps OK on the sheet (InsufficientFundsVM and the error sheet both call back()).
        world.router.back()
        assertEquals(SCAN, world.router.top(), "$case: the scanner must be on screen again: $afterFirst")

        // 3. The code still in frame is decoded again; the camera hands it to the same handler.
        val prefilled =
            async(Dispatchers.Default) { withTimeoutOrNull(SECOND_SCAN_TIMEOUT_MS) { world.prefillSend().first() } }
        yield()
        vm.onScanned(SECOND_SCAN).join()

        val second = prefilled.await()
        assertIs<PrefillSendData.FromAddressScan>(
            second,
            "$case: after the sheet over the scanner was dismissed, the next scanned code never reached the " +
                "handler (the scanner stays latched on its first result): first=$afterFirst now=${world.router.snapshot()}",
        )
        assertEquals(SECOND_CODE, second.address, "$case: the second scan must prefill the code it read")
    }

    // --------------------------------------------------------------------------------- harness

    private inner class World {
        val router = StackRouter()
        val prefillSend = PrefillSendUseCase()
        val sync = RelayKeyBinding.AnsweringSynchronizerProvider(RelayKeyBinding.SELF)
        val zip321 =
            OnZip321ScannedUseCase(
                keystoneProposalRepository = shortOf(KeystoneProposalRepository::class.java, "keystone"),
                zashiProposalRepository = shortOf(ZashiProposalRepository::class.java, "zashi"),
                accountDataSource = runBlocking { SelectedAccount(syntheticZashiAccount()) },
                navigationRouter = router,
                prefillSend = prefillSend,
                navigateToErrorUseCase = NavigateToErrorUseCase(router),
            )

        fun scanVm(): ScanZashiAddressVM {
            val constructor = ScanZashiAddressVM::class.java.declaredConstructors.single()
            val args =
                constructor.parameterTypes.map { type ->
                    when (type) {
                        ScanArgs::class.java -> ScanArgs(flow = ScanFlow.SEND, isScanZip321Enabled = true)
                        SynchronizerProvider::class.java -> sync
                        Zip321ParseUriValidationUseCase::class.java -> Zip321ParseUriValidationUseCase(sync)
                        OnAddressScannedUseCase::class.java ->
                            OnAddressScannedUseCase(router, prefillSend, PrefillZchatUseCase(), PrefillRestoreSeedUseCase())
                        OnZip321ScannedUseCase::class.java -> zip321
                        PrefillRestoreSeedUseCase::class.java -> PrefillRestoreSeedUseCase()
                        PrefillZchatUseCase::class.java -> PrefillZchatUseCase()
                        PrefillSendUseCase::class.java -> prefillSend
                        NavigationRouter::class.java -> router
                        ZchatPreferences::class.java -> RelayKeyStore().proxy
                        else -> allocate(type)
                    }
                }
            constructor.isAccessible = true
            val vm =
                try {
                    constructor.newInstance(*args.toTypedArray()) as ScanZashiAddressVM
                } catch (e: InvocationTargetException) {
                    throw e.targetException
                }
            vms += vm
            return vm
        }
    }

    /** Every proposal request is refused for lack of funds: the wallet holds 0 zatoshi. */
    private fun <T : Any> shortOf(
        type: Class<T>,
        name: String
    ): T =
        checkNotNull(
            type.cast(
                Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { proxy, method, args ->
                    when (method.name) {
                        "toString" -> name
                        "hashCode" -> System.identityHashCode(proxy)
                        "equals" -> proxy === args!![0]
                        "clear" -> Unit
                        else -> throw InsufficientFundsException("synthetic", have = Zatoshi(0), need = Zatoshi(110_000))
                    }
                },
            )
        )

    /** The back stack as the app holds it: Send, with the scanner on top of it (AndroidSend forwards ScanArgs). */
    private class StackRouter : NavigationRouter {
        private val stack: MutableList<String> = Collections.synchronizedList(mutableListOf(SEND, SCAN))
        private val log: MutableList<String> = Collections.synchronizedList(mutableListOf())

        fun snapshot(): List<String> = synchronized(log) { log.toList() }

        fun top(): String? = synchronized(stack) { stack.lastOrNull() }

        /** The scanner is still composed with something (a dialog destination) on top of it. */
        fun scannerUnderASheet(): Boolean =
            synchronized(stack) { stack.size >= 2 && stack[stack.size - 2] == SCAN && stack.last() != SCAN }

        override fun forward(vararg routes: Any) {
            log += "forward(${names(routes)})"
            routes.forEach { stack += it.javaClass.simpleName }
        }

        override fun replace(vararg routes: Any) {
            log += "replace(${names(routes)})"
            synchronized(stack) { if (stack.isNotEmpty()) stack.removeAt(stack.size - 1) }
            routes.forEach { stack += it.javaClass.simpleName }
        }

        override fun replaceAll(vararg routes: Any) {
            log += "replaceAll(${names(routes)})"
            synchronized(stack) { stack.clear() }
            routes.forEach { stack += it.javaClass.simpleName }
        }

        override fun back() {
            log += "back()"
            synchronized(stack) { if (stack.isNotEmpty()) stack.removeAt(stack.size - 1) }
        }

        override fun backTo(route: KClass<*>) {
            log += "backTo(${route.simpleName})"
            synchronized(stack) {
                while (stack.isNotEmpty() && stack.last() != route.simpleName) stack.removeAt(stack.size - 1)
            }
        }

        override fun backToRoot() {
            log += "backToRoot()"
            synchronized(stack) { while (stack.size > 1) stack.removeAt(stack.size - 1) }
        }

        override fun observePipeline(): Flow<NavigationCommand> = emptyFlow()

        private fun names(routes: Array<out Any>) = routes.joinToString { it.javaClass.simpleName }
    }

    private class SelectedAccount(
        private val account: WalletAccount
    ) : AccountDataSource {
        override val allAccounts: StateFlow<List<WalletAccount>?> = MutableStateFlow(listOf(account))
        override val selectedAccount: Flow<WalletAccount?> = flowOf(account)
        override val zashiAccount: Flow<ZashiAccount?> = flowOf(account as? ZashiAccount)

        override suspend fun getAllAccounts(): List<WalletAccount> = listOf(account)

        override suspend fun getSelectedAccount(): WalletAccount = account

        override suspend fun getZashiAccount(): ZashiAccount = account as ZashiAccount

        override suspend fun selectAccount(account: Account) = Unit

        override suspend fun selectAccount(account: WalletAccount) = Unit

        override suspend fun importKeystoneAccount(
            ufvk: String,
            seedFingerprint: String,
            index: Long,
        ): Account = error("not used in this test")

        override suspend fun requestNextShieldedAddress() = Unit
    }

    /** Hands [valid] to ScanZashiAddressVM's private zip321 step, as onScanned does after a Valid parse. */
    private suspend fun handToZip321Step(
        vm: ScanZashiAddressVM,
        valid: Zip321ParseUriValidation.Valid
    ) {
        val step =
            ScanZashiAddressVM::class.java
                .getDeclaredMethod("onZip321Scanned", Zip321ParseUriValidation.Valid::class.java, Continuation::class.java)
                .apply { isAccessible = true }
        suspendCoroutineUninterceptedOrReturn<Any?> { continuation ->
            try {
                step.invoke(vm, valid, continuation)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        }
    }

    private fun allocate(type: Class<*>): Any {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return checkNotNull(unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, type))
    }

    /** A scan result without its PaymentRequest (class comment). */
    private fun scan(): Zip321ParseUriValidation.Valid =
        allocate(Zip321ParseUriValidation.Valid::class.java) as Zip321ParseUriValidation.Valid

    private companion object {
        const val SEND = "Send"
        const val SCAN = "ScanArgs"
        const val SECOND_SCAN_TIMEOUT_MS = 3_000L
        val SECOND_CODE: String = SyntheticUnifiedAddress.mainnet(2_266)

        /**
         * The second code is a ZCHAT contact code naming [SECOND_CODE]. onScanned reads contact codes before its
         * ZIP 321 parse, which cannot run on the Java 17 test JVM (it ends every other code INVALID here); in the
         * SEND flow a contact code prefills Send with its address, like a plain address.
         */
        val SECOND_SCAN: String = RelayKeyBinding.code(SECOND_CODE, RelayKeyBinding.relayKey(2_266))
    }
}
