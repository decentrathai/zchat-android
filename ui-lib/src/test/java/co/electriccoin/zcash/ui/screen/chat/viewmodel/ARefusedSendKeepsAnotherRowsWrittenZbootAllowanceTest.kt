package co.electriccoin.zcash.ui.screen.chat.viewmodel

import androidx.lifecycle.viewModelScope
import cash.z.ecc.android.sdk.model.WalletBalance
import cash.z.ecc.android.sdk.model.Zatoshi
import co.electriccoin.zcash.ui.common.datasource.AccountDataSource
import co.electriccoin.zcash.ui.common.model.WalletAccount
import co.electriccoin.zcash.ui.common.usecase.GetDefaultUnifiedAddressUseCase
import co.electriccoin.zcash.ui.common.usecase.Zc101FakeAccountDataSource
import co.electriccoin.zcash.ui.common.usecase.syntheticZashiAccount
import co.electriccoin.zcash.ui.keystone.KeystoneCloseFixture
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ChatSendCopy
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
import co.electriccoin.zcash.ui.screen.chat.model.PaidAction
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.awaitIdle
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.installClocks
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.priceQuestion
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.state
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong

/**
 * ZC-2635 (medium, money; money-path rule 2; GPT and Fable reviews of round 6, agreed). Send A's first-message question
 * quoted our ZBOOT, A's Pay was given and A's send took it: the allowance is on disk, owned by A's row (A's KEX and message
 * go, or went, out; our ZBOOT goes on-chain when the contact's KEXACK arrives). Another send B of the same contact is then
 * refused, and its refusal withdraws the contact's allowance on disk (`withdrawZbootQuote`, contact-wide), so A's ZBOOT can
 * no longer go on-chain under A's own Pay (under-delivery: A's contact never learns our relay identity):
 *
 * - A: B's fresh first-message Pay (its own question quoted our ZBOOT) is refused before anything is queued, here by the
 *   key-change gate (sendMessage, ~:19613-19616: `if (quote.includesZboot) withdrawZbootQuote(peerAddress)`); A's send
 *   is past its take, waiting for the owed-KEX lock, its row stored.
 * - B: B is a message queued on its screen; the selected account became a Keystone one before the queue ran it
 *   (doSendMessage, ~:22437-22441); A's first message was sent.
 * - C: B is a row waiting for its funds with an accepted price its message cannot fit; a block resumes it and the message
 *   build stops above that price (doSendMessage's failure, ~:23253-23257); A's first message was sent.
 *
 * Wanted: a refused or stopped send withdraws only what is its own; A's allowance stays on disk, owned by A's row. Pinned on
 * the allowance on disk and its owner row (`getZbootQuotedRow`), as the ZC-2622 and ZC-2624 REDs are.
 *
 * World: [ReRoutedFirstMessageChat] (the real ChatViewModel send path, standing consent, relays up, the contact's relay key
 * unknown) with [ZbootOwnerRowStore]; A and B are two chat screens of one process over the same store. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ARefusedSendKeepsAnotherRowsWrittenZbootAllowanceTest {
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
    fun `A - a fresh Pay refused at the key-change gate keeps the allowance another send of the contact took`() =
        runBlocking {
            val two = TwoScreens("usynthetic2635refusedfreshpay")
            two.start()
            val lock: Mutex = ChatViewModel.owedKexLockFor(two.peer)
            lock.lock()
            try {
                // A is paid and its send takes its quoted ZBOOT; it then waits for the owed-KEX lock, its row stored.
                val askedA = two.ask(two.vmA, A_TEXT)
                two.vmA.confirmPaidAction(askedA.questionId)
                assertTrue(
                    "fixture: A's send did not take its allowance and store its row (state ${state(two.vmA)}, owner rows " +
                        "${two.store.ownerRows})",
                    PaymentHarness.eventually(WAIT_MS) { two.peer in two.world.quoted && two.store.rowOnDisk(two.store.ownerRow()) },
                )
                val rowA = two.store.ownerRow()
                assertEquals("fixture: something was paid before the lock", 0, two.world.proposals())

                // B: a first message on the second screen; its question quotes our ZBOOT. The contact's key changes while it
                // is open, so B's Pay is refused before anything is queued.
                val askedB = two.ask(two.vmB, B_TEXT, join = true)
                two.world.chat.fixture.keyChanged = true
                two.vmB.confirmPaidAction(askedB.questionId)
                two.joinScreen(two.vmB)
                assertEquals(
                    "fixture: B's Pay was not refused at the key-change gate (state ${state(two.vmB)})",
                    ChatSendCopy.KEY_CHANGED_VERIFY,
                    FirstMessagePlanChat.error(two.vmB),
                )
                assertEquals("fixture: B's refused Pay paid something", 0, two.world.proposals())

                two.assertAKeepsItsAllowance(rowA, "B's fresh Pay (its own question quoted our ZBOOT) refused at the key-change gate")
            } finally {
                two.world.chat.fixture.keyChanged = false
                lock.unlock()
                awaitIdle(two.vmA, two.vmB)
            }
        }

    @Test
    fun `B - a queued message refused under a Keystone account keeps the allowance of the contact's sent first message`() =
        runBlocking {
            val two = TwoScreens("usynthetic2635keystonequeued")
            two.start()
            val rowA = two.sendA()

            // B: typed on the second screen while that screen was sending, so it is queued (its row stored). The account
            // becomes a Keystone one; the queue then runs it.
            two.sendingState(two.vmB).value = SendMessageState.Sending
            assertTrue("fixture: B was not accepted", two.vmB.sendMessage(two.peer, B_TEXT))
            assertTrue("fixture: B was not queued", two.queued(two.vmB) == 1)
            val keystone = KeystoneCloseFixture.keystone()
            PaymentHarness.setField(two.vmB, "accountDataSource", OneSelected(keystone))
            two.sendingState(two.vmB).value = SendMessageState.Idle
            val paidBefore = two.world.proposals()
            ChatViewModel::class.java
                .getDeclaredMethod("processNextQueuedMessage")
                .apply { isAccessible = true }
                .invoke(two.vmB)
            two.joinScreen(two.vmB)
            assertEquals(
                "fixture: B was not refused under the Keystone account (state ${state(two.vmB)})",
                ChatSendCopy.KEYSTONE_CHATS_CLOSED,
                FirstMessagePlanChat.error(two.vmB),
            )
            assertEquals("fixture: B paid something", paidBefore, two.world.proposals())

            two.assertAKeepsItsAllowance(rowA, "B, a queued message, refused under a Keystone account")
            awaitIdle(two.vmA, two.vmB)
        }

    @Test
    fun `C - a waiting row stopped above its accepted price keeps the allowance of the contact's sent first message`() =
        runBlocking {
            val two = TwoScreens("usynthetic2635abovepricestop")
            two.start()
            val rowA = two.sendA()

            // B: a first message of the contact waiting for its funds, its accepted price below what its message costs. A
            // block resumes it (our key exists now, so no KEX is owed) and its message build stops above that price.
            val accountKey = GetDefaultUnifiedAddressUseCase.accountKeyOf(two.fundedAccount())
            two.world.chat.prefs.commitPendingMessage(
                ZchatPreferences.PendingMessageData(
                    id = ROW_B,
                    text = B_TEXT,
                    timestampMillis = Instant.now().toEpochMilli(),
                    peerAddress = two.peer,
                    isPending = true,
                    status = MessageStatus.SENDING.name,
                    sendAmountZatoshi = ChatViewModel.DEFAULT_MESSAGE_AMOUNT,
                    submitTracked = true,
                    acceptedPriceZatoshi = B_ACCEPTED_BELOW_ONE_LEG,
                    acceptedAccountKey = accountKey,
                ),
            )
            val seam = two.world.chat.fixture.seam
            val submitsBefore = seam.submits.get()
            PaymentHarness.setBlockHeight(two.vmB, HEIGHT)
            two.world.chat.tick(two.vmB, HEIGHT)
            two.joinScreen(two.vmB)
            awaitIdle(two.vmB)
            val stopped = two.world.chat.storedRow(ROW_B)
            assertEquals(
                "fixture: B's message was not stopped above its accepted price (row ${stopped?.status}, " +
                    "${stopped?.failureReason}; state ${state(two.vmB)})",
                ChatSendCopy.FAILED_ABOVE_ACCEPTED_PRICE,
                stopped?.failureReason,
            )
            assertEquals("fixture: B submitted something", submitsBefore, seam.submits.get())

            two.assertAKeepsItsAllowance(rowA, "B, a waiting row, stopped above its accepted price")
            awaitIdle(two.vmA, two.vmB)
        }

    /** Two chat screens of one process on one contact over [store]. */
    private class TwoScreens(
        val peer: String,
    ) {
        val world = ReRoutedFirstMessageChat(peer, consent = true)
        val store = ZbootOwnerRowStore(world)
        val now = AtomicLong(CLOCK_START_MS)
        lateinit var vmA: ChatViewModel
        lateinit var vmB: ChatViewModel

        suspend fun start() {
            world.relaysUp()
            vmA = store.on(world.viewModel())
            vmB = store.on(world.viewModel())
            for (vm in listOf(vmA, vmB)) {
                assertTrue("fixture: ChatViewModel has no paidQuestionClock", installClocks(vm) { now.get() })
            }
        }

        suspend fun fundedAccount(): WalletAccount {
            val base = syntheticZashiAccount()
            return base.copy(
                unified =
                    base.unified.copy(
                        ironwood = WalletBalance(Zatoshi(ReRoutedFirstMessageChat.FUNDED_ZAT), Zatoshi(0), Zatoshi(0)),
                    ),
            )
        }

        /** [text] typed on [vm]: its first-message question, quoting our ZBOOT, after the guard window. */
        suspend fun ask(
            vm: ChatViewModel,
            text: String,
            join: Boolean = false,
        ): SendMessageState.NeedsPaidActionConfirmation {
            vm.saveDraft(peer, text)
            assertTrue("fixture: the message was not accepted", vm.sendMessage(peer, text))
            vm.clearDraft(peer)
            if (join) joinScreen(vm) else awaitIdle(vm)
            val asked = priceQuestion(vm) ?: throw AssertionError("fixture: no price question: ${state(vm)}")
            assertEquals("fixture: not a first-message question", PaidAction.FIRST_MESSAGE, asked.confirmation.action)
            assertTrue("fixture: the question does not quote our ZBOOT", asked.confirmation.includesRelayIdentity)
            now.addAndGet(ChatViewModel.PAID_QUESTION_REPLACE_GUARD_MS + 1)
            return asked
        }

        /** A's first message asked, paid and sent (KEX and message); its allowance on disk. @return A's row. */
        suspend fun sendA(): String {
            val asked = ask(vmA, A_TEXT)
            vmA.confirmPaidAction(asked.questionId)
            awaitIdle(vmA)
            assertTrue("fixture: A was not paid (state ${state(vmA)})", world.proposals() >= 2)
            assertTrue("fixture: A's allowance is not on disk (owner rows ${store.ownerRows})", peer in world.quoted)
            val rowA = store.ownerRow() ?: throw AssertionError("fixture: A's allowance has no owner row")
            assertTrue("fixture: A's row is not on disk", store.rowOnDisk(rowA))
            assertTrue("fixture: our key does not exist after A", world.chat.keyCreated())
            return rowA
        }

        fun assertAKeepsItsAllowance(
            rowA: String?,
            what: String,
        ) {
            assertTrue(
                "$what withdrew the quoted-ZBOOT allowance of send A (row $rowA), whose own question quoted our ZBOOT and " +
                    "whose send took it: A's ZBOOT can no longer go on-chain under A's Pay (allowance on disk: " +
                    "${peer in world.quoted}; owner row now ${store.ownerRow()}; owner rows written ${store.ownerRows})",
                peer in world.quoted && store.ownerRow() == rowA,
            )
        }

        @Suppress("UNCHECKED_CAST")
        fun sendingState(vm: ChatViewModel): MutableStateFlow<SendMessageState> =
            ChatViewModel::class.java
                .getDeclaredField("_sendMessageState")
                .apply { isAccessible = true }
                .get(vm) as MutableStateFlow<SendMessageState>

        fun queued(vm: ChatViewModel): Int =
            (
                ChatViewModel::class.java
                    .getDeclaredField("messageQueue")
                    .apply { isAccessible = true }
                    .get(vm) as List<*>
            ).size

        /** [vm]'s screen jobs only (a held run in the process-wide send scope is not joined). */
        suspend fun joinScreen(vm: ChatViewModel) {
            withTimeout(WAIT_MS) {
                vm.viewModelScope.coroutineContext.job.children
                    .forEach { it.join() }
            }
        }
    }

    /** An account source whose one selected account is [account]. */
    private class OneSelected(
        private val account: WalletAccount,
    ) : AccountDataSource by Zc101FakeAccountDataSource(placeholder()) {
        override val allAccounts: StateFlow<List<WalletAccount>?> = MutableStateFlow(listOf(account))
        override val selectedAccount: Flow<WalletAccount?> = flowOf(account)

        override suspend fun getAllAccounts(): List<WalletAccount> = listOf(account)

        override suspend fun getSelectedAccount(): WalletAccount = account

        private companion object {
            fun placeholder() = runBlocking { syntheticZashiAccount().copy(isSelected = false) }
        }
    }

    private companion object {
        const val CLOCK_START_MS = 1_000_000L
        const val WAIT_MS = 5_000L
        const val HEIGHT = 3_500_100L
        const val B_ACCEPTED_BELOW_ONE_LEG = 1_000L
        const val ROW_B = "pending_2635waitingrowb"
        const val A_TEXT = "synthetic first words from screen A"
        const val B_TEXT = "synthetic words from screen B"
    }
}
