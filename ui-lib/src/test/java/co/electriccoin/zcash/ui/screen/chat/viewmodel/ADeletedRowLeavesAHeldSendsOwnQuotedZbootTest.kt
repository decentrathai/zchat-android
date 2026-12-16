package co.electriccoin.zcash.ui.screen.chat.viewmodel

import androidx.lifecycle.viewModelScope
import cash.z.ecc.android.sdk.model.WalletBalance
import cash.z.ecc.android.sdk.model.Zatoshi
import co.electriccoin.zcash.ui.common.model.WalletAccount
import co.electriccoin.zcash.ui.common.usecase.GetDefaultUnifiedAddressUseCase
import co.electriccoin.zcash.ui.common.usecase.syntheticZashiAccount
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ChatMessage
import co.electriccoin.zcash.ui.screen.chat.model.ChatSendCopy
import co.electriccoin.zcash.ui.screen.chat.model.FirstMessagePlan
import co.electriccoin.zcash.ui.screen.chat.model.FirstMessagePlanCheck
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.awaitIdle
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.installClocks
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.priceQuestion
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.processWideHolds
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.state
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * ZC-2637 (medium, money; money-path rule 2; GPT and Fable reviews of round 6, agreed). Since ZC-2624 a fresh send's quoted
 * ZBOOT waits in `unsentZbootQuotes` under its own row id from its bind (ChatViewModel ~:22323) to its take (~:22585), and
 * its row reaches the disk only after the take. Two deleted-row paths still clear the CONTACT's whole entry:
 *
 * - A: `stopForDeletedRow` (~:20655, `unsentZbootQuotes.remove(peerAddress)`): send B, the Retry of a stopped row with an
 *   accepted price, is deleted while its plan is checked (ZC-1959).
 * - B: `withdrawKexOwed` (~:25032-25033), reached from the Delete of a row waiting for its funds (ZC-1309).
 *
 * Both are guarded by `anotherUnsentRowNeedsSetup`, which reads the rows on disk; send A, held at its gate, has none yet.
 * So A's entry goes, A's take then finds nothing, and A is sent without the ZBOOT allowance its own question quoted and its
 * Pay gave (under-delivery: our ZBOOT can no longer go on-chain after the contact's KEXACK).
 *
 * Wanted: a deleted row removes only its own entry; A, sent, holds its allowance on disk, owned by A's row. Pinned on the
 * allowance on disk and its owner row (`getZbootQuotedRow`).
 *
 * World: [ReRoutedFirstMessageChat] with [ZbootOwnerRowStore]; A on its screen, held by a plan check that suspends on its
 * second call (its gate), as in OverlappingPaidSendsKeepEachOthersQuotedZbootTest; B on a second screen of the same
 * process and store. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ADeletedRowLeavesAHeldSendsOwnQuotedZbootTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() {
        LiveSenders.resetForTest()
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        ReRoutedFirstMessageChat.resetProcessState()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
        ReRoutedFirstMessageChat.resetProcessState()
        LiveSenders.resetForTest()
    }

    @Test
    fun `A - a Retry deleted while its plan is checked does not erase the quoted ZBOOT of a held send of the contact`() =
        runBlocking {
            val two = TwoScreens("usynthetic2637deletedretry")
            two.start()
            two.seedRetryRowOnB()
            two.payAAndHoldItAtItsGate()

            // B's Retry (accepted price, asks nothing) reaches its plan check; the user deletes B's row right then.
            two.store.relayKey = RELAY_KEY
            val deleting = DeletesItsRowWhileChecked(two.vmB, ROW_B)
            FirstMessagePlanApi.install(two.vmB, deleting)
            assertTrue("fixture: B's Retry was refused (state ${state(two.vmB)})", two.vmB.retryMessage(two.peer, ROW_B))
            two.joinScreen(two.vmB)
            assertTrue("fixture: B's plan was never checked", deleting.calls.get() >= 1)
            assertEquals("fixture: the Delete inside B's plan check threw", null, deleting.failure)
            assertTrue(
                "fixture: B's run did not end (state ${state(two.vmB)})",
                PaymentHarness.eventually(WAIT_MS) { state(two.vmB) !is SendMessageState.Sending },
            )
            assertEquals("fixture: B paid something (it was deleted while checked)", 0, two.world.proposals())
            val stagedAfterB = processWideHolds("unsentZbootQuotes", two.peer)

            two.releaseAndAssertAKeepsItsAllowance("B's Retry, deleted while its plan was checked (stopForDeletedRow)", stagedAfterB)
        }

    @Test
    fun `B - deleting a row waiting for its funds does not erase the quoted ZBOOT of a held send of the contact`() =
        runBlocking {
            val two = TwoScreens("usynthetic2637deletedwaiting")
            two.start()
            two.payAAndHoldItAtItsGate()

            // B: another first message of the contact, waiting for its funds; the user deletes it.
            val accountKey = GetDefaultUnifiedAddressUseCase.accountKeyOf(two.selectedAccount())
            two.world.chat.prefs.commitPendingMessage(
                ZchatPreferences.PendingMessageData(
                    id = ROW_W,
                    text = B_TEXT,
                    timestampMillis = Instant.now().toEpochMilli(),
                    peerAddress = two.peer,
                    isPending = true,
                    status = MessageStatus.SENDING.name,
                    sendAmountZatoshi = ChatViewModel.DEFAULT_MESSAGE_AMOUNT,
                    submitTracked = true,
                    acceptedPriceZatoshi = W_ACCEPTED,
                    acceptedAccountKey = accountKey,
                ),
            )
            val seeded = two.world.chat.storedRow(ROW_W)
            assertTrue("fixture: the waiting row does not wait", seeded?.waitsForFunds() == true)
            two.vmB.hideMessage(ROW_W)
            two.joinScreen(two.vmB)
            assertFalse("fixture: the deleted waiting row is still on disk", two.store.rowOnDisk(ROW_W))
            assertEquals("fixture: the Delete paid something", 0, two.world.proposals())
            val stagedAfterB = processWideHolds("unsentZbootQuotes", two.peer)

            two.releaseAndAssertAKeepsItsAllowance("the Delete of a row waiting for its funds (withdrawKexOwed)", stagedAfterB)
        }

    /** Two chat screens of one process on one contact: A (held at its gate by [held]) and B. */
    private class TwoScreens(
        val peer: String,
    ) {
        val world = ReRoutedFirstMessageChat(peer, consent = true)
        val store = ZbootOwnerRowStore(world)
        val held = HeldAtTheGate()
        val now = AtomicLong(CLOCK_START_MS)
        lateinit var vmA: ChatViewModel
        lateinit var vmB: ChatViewModel

        suspend fun start() {
            world.relaysUp()
            vmA = store.on(world.viewModel())
            vmB = store.on(world.viewModel())
            for (vm in listOf(vmA, vmB)) {
                assertTrue("fixture: ChatViewModel has no paidQuestionClock", installClocks(vm) { now.get() })
                // A constructor-free allocation leaves the screen's hidden set unset; the Delete writes it.
                canHideMessages(vm)
            }
            FirstMessagePlanApi.install(vmA, held)
        }

        suspend fun selectedAccount(): WalletAccount {
            val base = syntheticZashiAccount()
            return base.copy(
                unified =
                    base.unified.copy(
                        ironwood = WalletBalance(Zatoshi(ReRoutedFirstMessageChat.FUNDED_ZAT), Zatoshi(0), Zatoshi(0)),
                    ),
            )
        }

        /** A is typed, asked (quoting our ZBOOT) and paid; its gate's plan check holds it before the take. */
        suspend fun payAAndHoldItAtItsGate() {
            assertTrue("fixture: A was not accepted", world.chat.typeAndSend(vmA, A_TEXT))
            val askedA = priceQuestion(vmA) ?: throw AssertionError("fixture: A asked no price: ${state(vmA)}")
            assertTrue("fixture: A's question does not quote our ZBOOT", askedA.confirmation.includesRelayIdentity)
            now.addAndGet(ChatViewModel.PAID_QUESTION_REPLACE_GUARD_MS + 1)
            vmA.confirmPaidAction(askedA.questionId)
            withTimeout(WAIT_MS) { held.atGate.await() }
            assertTrue("fixture: A's Pay staged no quoted ZBOOT", processWideHolds("unsentZbootQuotes", peer))
            assertFalse("fixture: A wrote its allowance before its gate", peer in world.quoted)
        }

        /** A FAILED first message on B's screen with an accepted price that covers its KEX and message (not its ZBOOT). */
        fun seedRetryRowOnB() {
            val at = Instant.now()
            world.chat.prefs.commitPendingMessage(
                ZchatPreferences.PendingMessageData(
                    id = ROW_B,
                    text = B_TEXT,
                    timestampMillis = at.toEpochMilli(),
                    peerAddress = peer,
                    isPending = false,
                    status = MessageStatus.FAILED.name,
                    sendAmountZatoshi = ChatViewModel.DEFAULT_MESSAGE_AMOUNT,
                    submitTracked = true,
                    failureReason = ChatSendCopy.FIRST_MESSAGE_PLAN_UNCHECKED_ROW,
                    acceptedPriceZatoshi = B_ACCEPTED,
                ),
            )
            PaymentHarness.setField(
                vmB,
                "pendingMessages",
                MutableStateFlow(
                    listOf(
                        ChatMessage(
                            id = ROW_B,
                            txId = null,
                            text = B_TEXT,
                            timestamp = at,
                            isOutgoing = true,
                            peerAddress = peer,
                            isPending = false,
                            status = MessageStatus.FAILED,
                            sendAmountZatoshi = ChatViewModel.DEFAULT_MESSAGE_AMOUNT,
                            failureReason = ChatSendCopy.FIRST_MESSAGE_PLAN_UNCHECKED_ROW,
                        ),
                    ),
                ),
            )
        }

        /** B's screen jobs only (A's held run is in the process-wide send scope). */
        suspend fun joinScreen(vm: ChatViewModel) {
            withTimeout(WAIT_MS) {
                vm.viewModelScope.coroutineContext.job.children
                    .forEach { it.join() }
            }
        }

        /** A's gate answers; A is sent; A must hold the allowance its own question quoted. */
        suspend fun releaseAndAssertAKeepsItsAllowance(
            what: String,
            stagedAfterB: Boolean,
        ) {
            val paidBeforeA = world.proposals()
            held.release.complete(Unit)
            awaitIdle(vmA, vmB)
            assertTrue(
                "fixture: A was not paid after its gate answered (state ${state(vmA)}, error ${FirstMessagePlanChat.error(vmA)})",
                world.proposals() > paidBeforeA,
            )
            val owner = store.ownerRow()
            assertTrue(
                "send A, whose own question quoted our ZBOOT and whose Pay staged it, was sent without its ZBOOT allowance: " +
                    "$what erased the contact's whole entry while A was at its gate (A's entry still staged after B: " +
                    "$stagedAfterB; allowance on disk: ${peer in world.quoted}; owner row $owner, on disk " +
                    "${store.rowOnDisk(owner)}; owner rows written ${store.ownerRows})",
                peer in world.quoted && owner != null && owner != ROW_B && owner != ROW_W && store.rowOnDisk(owner),
            )
        }
    }

    /** The plan check of A's screen: its first call (A's question) answers Fundable; its second (A's gate) waits for [release]. */
    private class HeldAtTheGate : FirstMessagePlanCheck {
        private val calls = AtomicInteger(0)
        val atGate = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        override suspend fun check(
            destination: String,
            messageMemos: Int,
            amountPerOutput: Zatoshi,
        ): FirstMessagePlan {
            if (calls.incrementAndGet() == 2) {
                atGate.complete(Unit)
                release.await()
            }
            return FirstMessagePlan.Fundable
        }
    }

    /** The plan check of B's screen: the user deletes B's row [rowId] while it is checked; the plan itself is fundable. */
    private class DeletesItsRowWhileChecked(
        private val vm: ChatViewModel,
        private val rowId: String,
    ) : FirstMessagePlanCheck {
        val calls = AtomicInteger(0)

        @Volatile var failure: Throwable? = null

        override suspend fun check(
            destination: String,
            messageMemos: Int,
            amountPerOutput: Zatoshi,
        ): FirstMessagePlan {
            if (calls.incrementAndGet() == 1) runCatching { vm.hideMessage(rowId) }.onFailure { failure = it }
            return FirstMessagePlan.Fundable
        }
    }

    private companion object {
        const val CLOCK_START_MS = 1_000_000L
        const val WAIT_MS = 5_000L
        const val B_ACCEPTED = 100_000L
        const val W_ACCEPTED = 100_000L
        const val ROW_B = "pending_2637deletedretryrowb"
        const val ROW_W = "pending_2637deletedwaitingrow"
        const val A_TEXT = "synthetic first words from screen A"
        const val B_TEXT = "synthetic first words from screen B"
        const val RELAY_KEY = "1111111111111111111111111111111111111111111111111111111111111111"
    }
}
