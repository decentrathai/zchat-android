package co.electriccoin.zcash.ui.screen.chat.viewmodel

import cash.z.ecc.android.sdk.model.Account
import cash.z.ecc.android.sdk.model.WalletBalance
import cash.z.ecc.android.sdk.model.Zatoshi
import co.electriccoin.zcash.ui.common.datasource.AccountDataSource
import co.electriccoin.zcash.ui.common.model.WalletAccount
import co.electriccoin.zcash.ui.common.model.ZashiAccount
import co.electriccoin.zcash.ui.common.usecase.syntheticZashiAccount
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException

/**
 * ZC-2956 (owner, 26 Nov, Fold): the ZEC was already in the wallet and spendable, yet the waiting chat still showed
 * "checking", then "sending" only later.
 *
 * Cause at 2458ed222: a row waiting for its funds is retried only from onChainTip (ChatViewModel.onChainTip ->
 * resumeFundsWaitRows), which runs on a new network tip, often before the wallet has scanned the block that makes the
 * funds spendable; when the scan then raises the spendable balance nothing retries the row until the next tip.
 *
 * The seam the fix adds, by name: ChatViewModel's private no-argument `observeSpendableFunds()` (started with the other
 * observers in init), which follows the selected account's spendable Ironwood (accountDataSource) and resumes the
 * waiting rows when it rises. The harness allocates the ViewModel without running init, so the test starts it itself.
 *
 * Must hold: a waiting row, the plan now Fundable and the selected account's spendable Ironwood rising from 0 to
 * 600,000 zat, with no new tip, starts the send.
 * All addresses are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WaitingRowStartsWhenSpendableRisesTest {
    private val sendScopes = SendHarnessScopes()

    private companion object {
        const val PEER = "usyntheticzc2956spendable01"
        const val TYPED = "synthetic first words as the deposit becomes spendable"
        const val FUNDS = 600_000L
        const val OBSERVER = "observeSpendableFunds"
    }

    @Before
    fun setUp() {
        LiveSenders.resetForTest()
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        FirstMessagePlanChat.resetOwedKexState()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
        FirstMessagePlanChat.resetOwedKexState()
        LiveSenders.resetForTest()
    }

    @Test
    fun `a waiting row starts its send when the spendable balance rises, with no new tip`() =
        runBlocking {
            val world = FundsConfirmingChat(PEER)
            val vm = world.screen()
            val base = syntheticZashiAccount()
            val wallet = SwitchableAccounts(withIronwood(base, available = 0, pending = FUNDS))
            PaymentHarness.setField(vm, "accountDataSource", wallet)
            val row = world.acceptWhileConfirming(vm, TYPED)
            assertTrue("guard: the accepted row is not waiting", world.isWaiting(row.id))
            startSpendableObserver(vm)

            world.plan = "Fundable"
            wallet.select(withIronwood(base, available = FUNDS, pending = 0))

            assertTrue(
                "ZC-2956: the spendable balance rose with no new tip and the waiting row did not start its send",
                PaymentHarness.eventually(FundsConfirmingChat.SETTLE_MS) { world.seam.submits.get() > 0 },
            )
        }

    /** Starts the fix's observer when the build has it; at 2458ed222 there is none, so nothing follows the balance. */
    private fun startSpendableObserver(vm: ChatViewModel) {
        val observer = ChatViewModel::class.java.declaredMethods.firstOrNull { it.name == OBSERVER && it.parameterCount == 0 } ?: return
        observer.isAccessible = true
        try {
            observer.invoke(vm)
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    private fun withIronwood(
        base: ZashiAccount,
        available: Long,
        pending: Long,
    ): ZashiAccount =
        base.copy(
            unified = base.unified.copy(ironwood = WalletBalance(Zatoshi(available), Zatoshi(0), Zatoshi(pending))),
        )

    /** The selected account, switchable by the test ([select]); every read and flow follows it. */
    private class SwitchableAccounts(
        initial: ZashiAccount,
    ) : AccountDataSource {
        private val selected = MutableStateFlow(initial)
        private val all = MutableStateFlow<List<WalletAccount>?>(listOf(initial))

        fun select(account: ZashiAccount) {
            all.value = listOf(account)
            selected.value = account
        }

        override val allAccounts: StateFlow<List<WalletAccount>?> = all
        override val selectedAccount: Flow<WalletAccount?> = selected
        override val zashiAccount: Flow<ZashiAccount?> = selected.map { it }

        override suspend fun getAllAccounts(): List<WalletAccount> = listOf(selected.value)

        override suspend fun getSelectedAccount(): WalletAccount = selected.value

        override suspend fun getZashiAccount(): ZashiAccount = selected.value

        override suspend fun selectAccount(account: Account) = Unit

        override suspend fun selectAccount(account: WalletAccount) = Unit

        override suspend fun importKeystoneAccount(
            ufvk: String,
            seedFingerprint: String,
            index: Long,
        ): Account = error("not used in this test")

        override suspend fun requestNextShieldedAddress() = Unit
    }
}
