package co.electriccoin.zcash.ui.screen.chat.viewmodel

import cash.z.ecc.android.sdk.model.WalletBalance
import cash.z.ecc.android.sdk.model.Zatoshi
import co.electriccoin.zcash.ui.common.repository.ZashiProposalRepositoryImpl
import co.electriccoin.zcash.ui.common.usecase.Zc101FakeAccountDataSource
import co.electriccoin.zcash.ui.common.usecase.Zc101FakeKeystoneProposalRepository
import co.electriccoin.zcash.ui.common.usecase.Zc101FakeZashiSpendingKeyDataSource
import co.electriccoin.zcash.ui.common.usecase.Zc101RecordingNavigationRouter
import co.electriccoin.zcash.ui.common.usecase.syntheticZashiAccount
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
import co.electriccoin.zcash.ui.screen.chat.usecase.CreateChunkedMessageProposalUseCase
import co.electriccoin.zcash.ui.screen.chat.usecase.ProbeFirstMessagePlanUseCase
import co.electriccoin.zcash.ui.screen.chat.usecase.sameNoteSeam
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ZC-2962 (owner, 26 Nov, Fold): an accepted first message waiting for its funds turned into "not sent, nothing paid,
 * add ZEC, then Retry" at a later block, while ZEC that pays it was still confirming.
 *
 * At 2458ed222 resumeFundsWaitRowClaimed stops the row for good (stopFundsWaitRow) on any plan that is not Fundable,
 * WaitForFunds or a plain Unchecked; the real plan check answers NotFundable when both legs build from one spendable note
 * and the KEX's change is below the message's minimum, even with 500,000 zat of Ironwood confirming.
 *
 * Must hold: with the real plan check (ProbeFirstMessagePlanUseCase over the one-note probes and that confirming
 * Ironwood), the next block leaves the row waiting: not FAILED, nothing paid, no question on screen.
 * All addresses and txids are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WaitingRowOnOneNoteIsNotStoppedWhileZecConfirmsTest {
    private val sendScopes = SendHarnessScopes()

    private companion object {
        const val PEER = "usyntheticzc2962waitrow01"
        const val TYPED = "synthetic second new chat while a deposit confirms"
        const val NOTE = 30_000L
        const val CONFIRMING = 500_000L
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
    fun `a waiting row whose legs share one note is not stopped at the next block while ZEC that pays it confirms`() =
        runBlocking {
            val world = FundsConfirmingChat(PEER)
            val vm = world.screen()
            val row = world.acceptWhileConfirming(vm, TYPED)
            assertTrue("guard: the accepted row is not waiting", world.isWaiting(row.id))

            FirstMessagePlanApi.install(vm, realCheck())
            world.block(vm)
            world.paymentsSettled()

            val stored = world.row()
            assertFalse(
                "ZC-2962: the next block stopped the waiting row (status ${stored?.status}) while confirming ZEC pays it",
                stored?.status == MessageStatus.FAILED.name,
            )
            assertTrue("ZC-2962: the row no longer waits for its funds", world.isWaiting(row.id))
            assertFalse("ZC-2962: the row asks the user to decide", world.needsDecision(vm, row.id))
            assertEquals("something was paid while the funds confirm", 0, world.seam.submits.get())
        }

    /** The plan check the app uses, over one 30,000 zat spendable note and 500,000 zat of Ironwood confirming. */
    private suspend fun realCheck(): ProbeFirstMessagePlanUseCase {
        val base = syntheticZashiAccount()
        val account =
            base.copy(
                unified = base.unified.copy(ironwood = WalletBalance(Zatoshi(NOTE), Zatoshi(0), Zatoshi(CONFIRMING))),
            )
        val accounts = Zc101FakeAccountDataSource(account)
        return ProbeFirstMessagePlanUseCase(
            CreateChunkedMessageProposalUseCase(
                keystoneProposalRepository = Zc101FakeKeystoneProposalRepository(),
                zashiProposalRepository =
                    ZashiProposalRepositoryImpl(
                        accountDataSource = accounts,
                        proposalDataSource = sameNoteSeam(),
                        zashiSpendingKeyDataSource = Zc101FakeZashiSpendingKeyDataSource(),
                    ).also { SendHarnessScopes.current().own(it) },
                accountDataSource = accounts,
                navigationRouter = Zc101RecordingNavigationRouter(),
                biometricRepository = HandshakeHarness.ApprovingBiometricRepository,
                isOwnAddress = { false },
            ),
        )
    }
}
