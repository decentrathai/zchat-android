package co.electriccoin.zcash.ui.common.usecase

import cash.z.ecc.android.sdk.fixture.AccountFixture
import cash.z.ecc.android.sdk.model.Account
import cash.z.ecc.android.sdk.model.WalletAddress
import cash.z.ecc.android.sdk.model.WalletBalance
import cash.z.ecc.android.sdk.model.Zatoshi
import co.electriccoin.zcash.ui.NavigationCommand
import co.electriccoin.zcash.ui.NavigationRouter
import co.electriccoin.zcash.ui.common.datasource.AccountDataSource
import co.electriccoin.zcash.ui.common.datasource.InsufficientFundsException
import co.electriccoin.zcash.ui.common.datasource.Zip321Payment
import co.electriccoin.zcash.ui.common.model.KeystoneAccount
import co.electriccoin.zcash.ui.common.model.TransparentInfo
import co.electriccoin.zcash.ui.common.model.UnifiedInfo
import co.electriccoin.zcash.ui.common.model.WalletAccount
import co.electriccoin.zcash.ui.common.model.ZashiAccount
import co.electriccoin.zcash.ui.common.repository.KeystoneProposalRepository
import co.electriccoin.zcash.ui.common.repository.ZashiProposalRepository
import co.electriccoin.zcash.ui.common.usecase.Zip321ParseUriValidationUseCase.Zip321ParseUriValidation
import co.electriccoin.zcash.ui.screen.error.NavigateToErrorUseCase
import co.electriccoin.zcash.ui.screen.scan.ScanArgs
import co.electriccoin.zcash.ui.screen.scan.ScanFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.Collections
import kotlin.reflect.KClass
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * ZC-2266 (2) (2.13.1 camera retest, 19 Nov, HONOR, Play app io.zchat and foss debug, a wallet with 0 zatoshi):
 * Wallet > Send > Scan of a payment request that asks for more than the wallet can send shows the
 * "Not enough to send" sheet over the live scanner and never opens the Send form. The user never sees whom the
 * request pays or how much, and after OK the scanner is dead (part 1, Zc2266ScannerScansAgainAfterASheetTest).
 *
 * At HEAD, OnZip321ScannedUseCase.sendFlow catches InsufficientFundsException from the proposal builder and calls
 * navigationRouter.forward(InsufficientFundsArgs(PAYMENT)): the sheet goes on top of the scanner.
 *
 * Wanted, for Zashi and Keystone accounts: the Send form opens (the scanner goes back to it) prefilled with the
 * scanned recipient and exactly the requested zatoshi, no fee attached (money-path rule 5: the form shows the net
 * amount the payee asked for, every zatoshi). The Send form's own amount check (SendView: peerSpendableBalance below
 * amount + minimum fee shows send_amount_insufficient_balance) then shows the shortfall where the user can read and
 * change the request. The scan itself sends nothing and leaves no proposal: no submit call, no Review screen, and a
 * proposal builder that was asked is cleared.
 *
 * Harness: org.zecdev.zip321 is Java 21 bytecode and cannot load on the Java 17 test JVM, so the scan result is
 * allocated without its PaymentRequest (as in ScannedMultiPaymentRefusalTest). What the request asks for therefore
 * reaches the use case through a seam the fix adds next to `paymentCountOf`:
 *
 *     internal var scannedPaymentOf: (Zip321ParseUriValidation.Valid) -> Zip321Payment?
 *
 * (default: the first payment of `it.payment`, recipient and `convertZecToZatoshi()` amount, as
 * ProposalDataSource.readZip321Payments reads it). This test sets it by reflection when it exists, so the file
 * compiles at HEAD; at HEAD it fails on the sheet route, before the seam matters. All values are synthetic.
 */
class Zc2266ScannedRequestOverBalanceOpensSendFormTest {
    @Test
    fun a_scanned_request_over_the_balance_opens_the_prefilled_send_form_not_a_sheet_over_the_scanner() =
        runBlocking {
            for (account in listOf(zashi(), keystone())) {
                val case = account.javaClass.simpleName
                val harness = Harness(account)

                val prefilled =
                    async(Dispatchers.Default) {
                        // The prefill bus is a rendezvous channel: the Send screen listens before the scan answers.
                        withTimeoutOrNull(PREFILL_TIMEOUT_MS) { harness.prefill().first() }
                    }
                yield()
                val outcome =
                    runCatching {
                        harness.useCase(scan(), ScanArgs(flow = ScanFlow.SEND, isScanZip321Enabled = true))
                    }
                val routes = harness.router.snapshot()

                assertTrue(
                    routes.none { it.contains("InsufficientFunds") },
                    "$case: the scan put the \"Not enough to send\" sheet over the scanner instead of opening the " +
                        "Send form with the request: routes=$routes outcome=$outcome",
                )
                assertTrue(
                    routes.any { it == "back()" || it.startsWith("backTo(Send") || (it.startsWith("replace(") && "Send" in it) },
                    "$case: the scanner must go back to the Send form: routes=$routes outcome=$outcome",
                )
                assertTrue(routes.none { it.contains("Review") }, "$case: an unpayable scan reached Review: $routes")

                val sent =
                    assertIs<PrefillSendData.All>(
                        prefilled.await(),
                        "$case: the Send form was not prefilled with the scanned request (outcome=$outcome)",
                    )
                assertEquals(RECIPIENT, sent.address, "$case: the Send form must show whom the request pays")
                assertEquals(REQUEST_ZATOSHI, sent.amount.value, "$case: the prefilled amount must be the exact request")
                assertNull(sent.fee, "$case: a scanned request's amount is net; a fee would be subtracted by the form")
                assertEquals(
                    REQUEST_ZATOSHI,
                    sent.sendFormAmount.value,
                    "$case: the Send form must show exactly the requested zatoshi",
                )

                val calls = harness.calls.toList()
                assertTrue(calls.none { it.contains("submit", ignoreCase = true) }, "$case: the scan submitted: $calls")
                for (repo in listOf("zashi", "keystone")) {
                    val asked = calls.indexOfLast { it == "$repo.createZip321Proposal" }
                    if (asked >= 0) {
                        assertTrue(
                            calls.drop(asked + 1).contains("$repo.clear"),
                            "$case: the $repo proposal builder was asked and not cleared, a proposal is left: $calls",
                        )
                    }
                }
            }
        }

    // --------------------------------------------------------------------------------- harness

    private class Harness(
        account: WalletAccount
    ) {
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val router = RouteRecordingRouter()
        val prefill = PrefillSendUseCase()

        val useCase =
            OnZip321ScannedUseCase(
                keystoneProposalRepository = refusing(KeystoneProposalRepository::class.java, "keystone"),
                zashiProposalRepository = refusing(ZashiProposalRepository::class.java, "zashi"),
                accountDataSource = SelectedAccount(account),
                navigationRouter = router,
                prefillSend = prefill,
                navigateToErrorUseCase = NavigateToErrorUseCase(router),
            ).also { setScannedPaymentSeam(it) }

        /** Every proposal request is refused for lack of funds: the wallet holds 0 zatoshi. */
        private fun <T : Any> refusing(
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
                            "clear" -> {
                                calls += "$name.clear"
                                Unit
                            }
                            else -> {
                                calls += "$name.${method.name}"
                                throw InsufficientFundsException(
                                    message = "synthetic",
                                    have = Zatoshi(0),
                                    need = Zatoshi(REQUEST_ZATOSHI + MINIMUM_FEE_ZATOSHI),
                                )
                            }
                        }
                    },
                )
            )
    }

    private class RouteRecordingRouter : NavigationRouter {
        private val routes: MutableList<String> = Collections.synchronizedList(mutableListOf())

        fun snapshot(): List<String> = synchronized(routes) { routes.toList() }

        private fun record(
            command: String,
            vararg route: Any
        ) {
            routes += "$command(${route.joinToString { it.javaClass.simpleName }})"
        }

        override fun forward(vararg routes: Any) = record("forward", *routes)

        override fun replace(vararg routes: Any) = record("replace", *routes)

        override fun replaceAll(vararg routes: Any) = record("replaceAll", *routes)

        override fun back() = record("back")

        override fun backTo(route: KClass<*>) {
            routes += "backTo(${route.simpleName})"
        }

        override fun backToRoot() = record("backToRoot")

        override fun observePipeline(): Flow<NavigationCommand> = emptyFlow()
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

    private companion object {
        const val RECIPIENT = "usynthetic-zc2266-payee"

        /** 1.23456789 ZEC: every zatoshi digit is significant, so any rounding shows. */
        const val REQUEST_ZATOSHI = 123_456_789L
        const val MINIMUM_FEE_ZATOSHI = 10_000L
        const val PREFILL_TIMEOUT_MS = 3_000L

        /**
         * Sets the fix's `scannedPaymentOf` seam (see the class comment) when it exists. Kotlin names an internal
         * setter `setScannedPaymentOf$<module>`, so it is found by its prefix.
         */
        fun setScannedPaymentSeam(useCase: OnZip321ScannedUseCase) {
            val setter =
                OnZip321ScannedUseCase::class.java.declaredMethods.firstOrNull {
                    it.name.startsWith("setScannedPaymentOf") && it.parameterCount == 1
                } ?: return
            setter.isAccessible = true
            val read: (Zip321ParseUriValidation.Valid) -> Zip321Payment? = {
                Zip321Payment(recipient = RECIPIENT, amount = Zatoshi(REQUEST_ZATOSHI), memo = "")
            }
            setter.invoke(useCase, read)
        }

        /** A scan result without its PaymentRequest, allocated without running its constructor (class comment). */
        fun scan(): Zip321ParseUriValidation.Valid {
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
            return unsafeClass
                .getMethod("allocateInstance", Class::class.java)
                .invoke(unsafe, Zip321ParseUriValidation.Valid::class.java) as Zip321ParseUriValidation.Valid
        }

        suspend fun zashi(): WalletAccount = syntheticZashiAccount()

        suspend fun keystone(): WalletAccount {
            val empty = WalletBalance(Zatoshi(0), Zatoshi(0), Zatoshi(0))
            return KeystoneAccount(
                sdkAccount = AccountFixture.new(),
                unified = UnifiedInfo(WalletAddress.Unified.new("usynthetic-keystone"), empty, empty),
                transparent = TransparentInfo(WalletAddress.Transparent.new("tsynthetic-keystone"), Zatoshi(0)),
                isSelected = true,
            )
        }
    }
}
