package co.electriccoin.zcash.ui.screen.chat.viewmodel

import cash.z.ecc.android.sdk.fixture.AccountFixture
import co.electriccoin.zcash.ui.common.usecase.GetDefaultUnifiedAddressUseCase
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.AutomaticSetupKind
import co.electriccoin.zcash.ui.screen.chat.model.HandshakePaidRecord
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
import co.electriccoin.zcash.ui.screen.chat.model.QuotedChatSetup
import co.electriccoin.zcash.ui.screen.chat.viewmodel.OwnedCoveredLegChat.KEX
import co.electriccoin.zcash.ui.screen.chat.viewmodel.OwnedCoveredLegChat.LEG
import co.electriccoin.zcash.ui.screen.chat.viewmodel.OwnedCoveredLegChat.calledFrom
import co.electriccoin.zcash.ui.screen.chat.viewmodel.OwnedCoveredLegChat.kinds
import co.electriccoin.zcash.ui.screen.chat.viewmodel.OwnedCoveredLegChat.overHook
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ZC-2251 (medium; Fable and GPT follow-up review of 03106e31e) — the covered-KEX stamp uses up only the quote this
 * payment was for, not any record whose KEX leg has the same amount.
 *
 * At 03106e31e the stamp of `sendKexOnce` compares `now.kex != coveredLeg` only. A payment that captured leg K of account
 * A's quote (owner row R1) finds, at its stamp, account B's quote (owner row R2) with the same K: it uses up B's leg and
 * pays A's KEX on it. Wanted (money-path rules 1 and 2): the stamp refuses, nothing is paid, no paid record is stamped,
 * and B's quote is left as it is.
 * Guard (green): the true-price Pay (a covered KEX built above its leg asks again; Pay goes through payHeldOwnSetup, whose
 * payment captures the record's leg, CVM:4373) over a record that still matches pays the KEX once and uses the leg.
 *
 * The replacement lands at the stamp itself, as in [CoveredKexLegGoneAtTheStampPaysNothingTest]. Real ChatViewModel over
 * [OneDecisionWorld] ([OwnedCoveredLegChat]); everything is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CoveredKexStampJudgesTheWholeQuoteTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() {
        LiveSenders.resetForTest()
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        FirstMessagePlanChat.resetOwedKexState()
        OwnedCoveredLegChat.forgetProcessZbootMemory()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
        FirstMessagePlanChat.resetOwedKexState()
        OwnedCoveredLegChat.forgetProcessZbootMemory()
        LiveSenders.resetForTest()
    }

    @Test
    fun `a covered KEX whose quote was replaced by another account's with the same leg pays nothing and leaves it`() =
        runBlocking {
            val (world, vm) = OwnedCoveredLegChat.world(PEER_SEED)
            val a = OwnedCoveredLegChat.selectedKey(world)
            OwnedCoveredLegChat.ownerRowOnDisk(world, a)
            world.store.setQuotedChatSetup(
                world.peer,
                QuotedChatSetup(kex = LEG, account = a, ownerRow = OwnedCoveredLegChat.OWNER_ROW).encode(),
            )
            val b =
                GetDefaultUnifiedAddressUseCase.accountKeyOf(
                    world.accounts.account.value
                        .copy(sdkAccount = AccountFixture.new(accountUuid = UUID.fromString(ACCOUNT_B))),
                )
            world.chat.prefs.addPendingMessage(otherRow(world, b))
            val quoteOfB = QuotedChatSetup(kex = LEG, account = b, ownerRow = OTHER_ROW).encode()
            val replaced = AtomicBoolean(false)
            vm.overHook { name, args, inner ->
                if (name == "getQuotedChatSetup" &&
                    args.firstOrNull() == world.peer &&
                    calledFrom("sendKexOnce\$lambda") &&
                    replaced.compareAndSet(false, true)
                ) {
                    inner.setQuotedChatSetup(world.peer, quoteOfB)
                }
            }
            OwnedCoveredLegChat.openChat(world, vm)
            val paid = kinds(world)
            val record = world.store.getHandshakePaidRecord(HandshakePaidRecord.slot(AutomaticSetupKind.KEX, world.peer))
            val legs = world.store.getQuotedChatSetup(world.peer)
            val state =
                "paid: $paid; paid record stamped: ${record != null}; " +
                    "B's quote on disk as it was: ${legs == quoteOfB}, its KEX leg: ${QuotedChatSetup.decode(legs)?.kex}"
            assertTrue("fixture: the covered KEX never reached its stamp ($state)", replaced.get())
            assertEquals("A's covered KEX was paid on account B's quote of the same leg ($state)", 0, paid.count { it == KEX })
            assertNull("a paid record was stamped for A's covered KEX on B's quote ($state)", record)
            assertEquals("the stamp changed account B's quote ($state)", quoteOfB, legs)
        }

    @Test
    fun `guard - the true-price Pay over a covered leg that still matches pays the KEX once`() =
        runBlocking {
            val (world, vm) = OwnedCoveredLegChat.world(PEER_SEED + 1)
            val a = OwnedCoveredLegChat.selectedKey(world)
            OwnedCoveredLegChat.ownerRowOnDisk(world, a)
            world.store.setQuotedChatSetup(
                world.peer,
                QuotedChatSetup(kex = LEG, account = a, ownerRow = OwnedCoveredLegChat.OWNER_ROW).encode(),
            )
            // The build costs more than the covered leg: nothing is paid and the true price is asked.
            world.fee(FEE_ABOVE_THE_LEG)
            OwnedCoveredLegChat.openChat(world, vm)
            assertEquals("fixture: a KEX above its covered leg was paid (paid: ${kinds(world)})", 0, world.submits())
            assertNotNull("fixture: the true price of the covered KEX was not asked", world.paidQuestion(vm))
            assertEquals(
                "fixture: the covered leg did not stand while the true price was asked",
                LEG,
                QuotedChatSetup.decode(world.store.getQuotedChatSetup(world.peer))?.kex,
            )
            vm.confirmPaidAction()
            HandshakeHarness.awaitIdle(vm)
            world.funds.paymentsSettled()
            val paid = kinds(world)
            assertEquals("Pay on the true price did not pay the covered KEX once (paid: $paid)", listOf(KEX), paid)
            assertNull(
                "Pay on the true price left the covered KEX leg standing (paid: $paid)",
                QuotedChatSetup.decode(world.store.getQuotedChatSetup(world.peer))?.kex,
            )
        }

    private fun otherRow(
        world: OneDecisionWorld,
        accountKey: String,
    ) = ZchatPreferences.PendingMessageData(
        id = OTHER_ROW,
        text = "synthetic words of account B's row",
        timestampMillis = System.currentTimeMillis(),
        peerAddress = world.peer,
        isOutgoing = true,
        isPending = false,
        status = MessageStatus.FAILED.name,
        acceptedAccountKey = accountKey,
    )

    private companion object {
        const val PEER_SEED = 22_510
        const val OTHER_ROW = "pending_synthetic_zc2251_other"
        const val ACCOUNT_B = "22510000-0000-4000-8000-00000000000b"
        const val FEE_ABOVE_THE_LEG = 20_000L
    }
}
