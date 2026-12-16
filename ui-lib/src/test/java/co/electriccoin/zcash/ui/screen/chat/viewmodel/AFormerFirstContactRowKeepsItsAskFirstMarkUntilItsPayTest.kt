package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.model.ChatSendCopy
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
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

/**
 * ZC-2371 (high, money; Fable re-review of 6df26db8d). Money-path rule 1: no payment without the question of its exact price.
 * A first-contact row is asked its price first while it carries one of two marks: its bundle plan (`firstContactBundle`,
 * read by `retryMessage`) or the plan-changed reason (`FAILED_BUNDLE_PLAN_CHANGED`, ZC-2344). At 6df26db8d both marks go
 * before the user answered the question that replaces them, so the next Retry is the classic one, which asks nothing for a
 * one-memo text and pays with no question (at 6df26db8d: the message alone, 17,000 zat, in A and B; our KEX and the
 * message, two transactions, 34,000 zat, in C):
 * - (A) a FAILED bundle row with no set, Retry in Open: `retryBundleRow` -> `endBundleRow` clears the plan, then the Retry
 *   is refused RETRY_MODE_CHANGED; the chat goes back to Shielded and the next Retry pays;
 * - (B) the same row, Retry with no plan any more (our relay identity went out meanwhile): `endBundleRow` clears the plan,
 *   the classic-figure question is shown, the user Cancels; the next Retry pays;
 * - (C) a plan-changed row (K accepted, KZ now), Retry asks the KZ one-transaction price, Pay, and `launchBundleSend`
 *   refuses before it puts the plan back (the ZBOOT in-flight claim is busy): `keepUnsubmittedFailure` overwrites the
 *   plan-changed reason; the next Retry pays.
 * Every case asserts what the user meets: the next Retry submits nothing before a price question is on screen.
 * Over [BundleChat] (a Shielded chat with a new contact, the standing consent granted). Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AFormerFirstContactRowKeepsItsAskFirstMarkUntilItsPayTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        BundleChat.resetProcess()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
        BundleChat.resetProcess()
    }

    @Test(timeout = TEST_TIMEOUT_MS)
    fun `(A) a Retry refused in Open, then the chat back in Shielded - the next Retry asks before it pays`() =
        runBlocking {
            val world = BundleChat(PEER_A)
            val vm = world.screen()
            val row = failedBundleRowWithNoSet(world, vm)
            world.chat.fixture.mode = ConversationMode.OPEN

            retry(world, vm, row)
            assertEquals(
                "fixture: the Retry in Open was not refused with the mode-changed text: ${HandshakeHarness.sendMessageState(vm)}",
                ChatSendCopy.RETRY_MODE_CHANGED,
                (HandshakeHarness.sendMessageState(vm) as? SendMessageState.Error)?.message,
            )
            assertEquals("fixture: the refused Retry paid", 0, world.funds.submits.get())
            idle(vm)

            world.chat.fixture.mode = ConversationMode.VAULT
            retry(world, vm, row)

            asksBeforePaying(world, vm, "(A) Retry refused in Open, chat back in Shielded")
        }

    @Test(timeout = TEST_TIMEOUT_MS)
    fun `(B) Cancel on the classic-figure question of a former bundle row - the next Retry asks again`() =
        runBlocking {
            val world = BundleChat(PEER_B)
            val vm = world.screen()
            val row = failedBundleRowWithNoSet(world, vm)
            // Our relay identity went out meanwhile (another screen): the row has no one-transaction plan any more.
            world.store.ownBootSent[PEER_B] = true

            retry(world, vm, row)
            assertEquals("fixture: the first Retry paid", 0, world.funds.submits.get())
            assertEquals(
                "fixture: the first Retry did not ask the classic figure: ${HandshakeHarness.sendMessageState(vm)}",
                CLASSIC_ACTION,
                world.questionAction(vm),
            )
            vm.dismissPaidAction()
            HandshakeHarness.awaitIdle(vm)
            world.settled()
            assertEquals("fixture: the Cancel paid", 0, world.funds.submits.get())
            idle(vm)

            retry(world, vm, row)

            asksBeforePaying(world, vm, "(B) Retry after a Cancel on the classic-figure question")
        }

    @Test(timeout = TEST_TIMEOUT_MS)
    fun `(C) Pay on a plan-changed row's one-transaction price refused before its plan is back - the next Retry asks`() =
        runBlocking {
            val world = BundleChat(PEER_C, relayKeyKnown = true)
            world.plan = "WaitForFunds"
            val vm = world.screen()
            acceptWaiting(world, vm, "K")
            // The relay key is gone at the resuming block: the plan is KZ now, and the row stops for the user's decision.
            world.store.peerRelayKey = null
            NostrChatBridge.unregisterPublisher()
            resumeAndStop(world, vm)
            val row = world.row() ?: throw AssertionError("fixture: no plan-changed row")
            assertEquals(
                "fixture: the stopped row does not carry the plan-changed reason",
                ChatSendCopy.FAILED_BUNDLE_PLAN_CHANGED,
                row.failureReason,
            )

            retry(world, vm, row.id)
            assertEquals("fixture: the Retry paid before its question", 0, world.funds.submits.get())
            assertEquals(
                "fixture: the plan-changed row's Retry did not ask its one-transaction price: ${HandshakeHarness.sendMessageState(vm)}",
                BundleSeams.PAID_ACTION,
                world.questionAction(vm),
            )
            // Pay, while the contact's ZBOOT in-flight claim is held (a relay repair, another screen): the KZ send refuses
            // before it puts the plan back on the row.
            assertTrue("fixture: the ZBOOT in-flight claim was not free", ChatViewModel.claimBootInFlight(PEER_C))
            try {
                world.pay(vm)
            } finally {
                ChatViewModel.releaseBootInFlight(PEER_C)
            }
            assertEquals("fixture: the refused Pay paid", 0, world.funds.submits.get())
            assertEquals(
                "fixture: the refused Pay left the row other than FAILED",
                MessageStatus.FAILED.name,
                world.row()?.status,
            )
            idle(vm)

            retry(world, vm, row.id)

            asksBeforePaying(world, vm, "(C) Retry after the plan-changed row's Pay was refused before the re-flag")
        }

    private suspend fun retry(
        world: BundleChat,
        vm: ChatViewModel,
        rowId: String,
    ) {
        PaymentHarness.loadPendingMessagesFromPrefs(vm)
        vm.retryMessage(world.peer, rowId)
        HandshakeHarness.awaitIdle(vm)
        world.settled()
    }

    private fun asksBeforePaying(
        world: BundleChat,
        vm: ChatViewModel,
        case: String,
    ) {
        assertEquals(
            "$case: the Retry paid ${world.funds.paidFigures.sum()} zat in ${world.funds.submits.get()} transaction(s) " +
                "(${world.submittedUris().map(Zip321Request::kinds)}) before any price question",
            0,
            world.funds.submits.get(),
        )
        assertNotNull("$case: the Retry asked no price: ${HandshakeHarness.sendMessageState(vm)}", world.questionTotal(vm))
    }

    /**
     * As ZC-2345's fixture: the first message typed, its one-transaction question Paid, the build throws: the row stays
     * FAILED, still a bundle row, with no set.
     */
    private suspend fun failedBundleRowWithNoSet(
        world: BundleChat,
        vm: ChatViewModel,
    ): String {
        world.funds.failBuildsWith = IllegalStateException("synthetic: the build failed")
        world.type(vm)
        assertEquals("fixture: the first message was not asked as one transaction", BundleSeams.PAID_ACTION, world.questionAction(vm))
        world.pay(vm)
        world.funds.failBuildsWith = null
        val row = world.row() ?: throw AssertionError("fixture: the failed first contact left no row")
        assertEquals("fixture: the row is not FAILED: ${row.status}", MessageStatus.FAILED.name, row.status)
        assertTrue("fixture: the row is not a bundle row", BundleSeams.shapeOf(row) != null)
        assertTrue("fixture: the row has a ledger set: ${world.bundleEntries()}", world.bundleEntries().isEmpty())
        assertEquals("fixture: the failed build paid", 0, world.funds.submits.get())
        idle(vm)
        return row.id
    }

    /** As ZC-2344's fixture: typed, asked the one-transaction price, Paid; the wallet cannot pay yet: a waiting row. */
    private suspend fun acceptWaiting(
        world: BundleChat,
        vm: ChatViewModel,
        shape: String,
    ) {
        world.type(vm)
        assertEquals("fixture: the first message was not asked as one transaction", BundleSeams.PAID_ACTION, world.questionAction(vm))
        vm.confirmPaidAction()
        HandshakeHarness.awaitIdle(vm)
        val row = world.row() ?: throw AssertionError("fixture: the accepted first contact was not saved as a waiting row")
        assertEquals("fixture: the waiting row is not a $shape bundle row", shape, BundleSeams.shapeOf(row))
    }

    /** As ZC-2344's fixture: the funds arrive, the resuming block finds another plan, the row stops for the decision. */
    private suspend fun resumeAndStop(
        world: BundleChat,
        vm: ChatViewModel,
    ) {
        world.plan = "Fundable"
        repeat(2) { world.block(vm) }
        world.settled()
        assertEquals("fixture: the row whose plan changed paid at the block", 0, world.funds.submits.get())
        assertNull("fixture: the row whose plan changed is still a bundle row", world.row()?.let(BundleSeams::shapeOf))
        assertEquals("fixture: the row whose plan changed did not stop FAILED", MessageStatus.FAILED.name, world.row()?.status)
        if (world.question(vm) != null) vm.dismissPaidAction()
        HandshakeHarness.awaitIdle(vm)
        idle(vm)
    }

    /** The last message is dismissed before the user goes on. */
    private fun idle(vm: ChatViewModel) {
        @Suppress("UNCHECKED_CAST")
        (
            ChatViewModel::class.java
                .getDeclaredField("_sendMessageState")
                .apply { isAccessible = true }
                .get(vm) as MutableStateFlow<SendMessageState>
        ).value = SendMessageState.Idle
    }

    private companion object {
        const val TEST_TIMEOUT_MS = 120_000L
        const val CLASSIC_ACTION = "FIRST_MESSAGE"
        val PEER_A = SyntheticUnifiedAddress.mainnet(seed = 237101)
        val PEER_B = SyntheticUnifiedAddress.mainnet(seed = 237102)
        val PEER_C = SyntheticUnifiedAddress.mainnet(seed = 237103)
    }
}
