package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptState
import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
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
import org.junit.Before
import org.junit.Test

/**
 * ZC-2344 (high, money; Fable review of 95ccbd82d, finding F1). SPEC draft 3 section 2.2: "Retry keeps the row ... re-plans,
 * asks a new exact price ... It never becomes three transactions under an accepted bundle price"; money-path rule 1: no
 * payment without the question of its exact price. At 95ccbd82d a row that stopped being a bundle row loses its flag
 * (`stopBundleRowForDecision` clears `firstContactBundle` and the accepted price; `retryBundleRow` with no plan any more
 * ends the set and calls `retryMessage(peer, row)` with costConfirmed = false), and the classic Retry of a one-memo text
 * asks nothing (R8-fixup F1 asks only above one memo; ZC-1308 only for FAILED_ABOVE_ACCEPTED_PRICE): it pays the classic
 * KEX and the message, two transactions, with no question.
 *
 * Every case: after the row stopped being a bundle row, its Retry submits nothing before a price question is on screen,
 * and what its Pay then pays in total equals that question's total.
 * - KZ accepted and waiting, the contact's relay key becomes known at the resuming block (the plan is now K);
 * - K accepted and waiting, the relay key is gone at the resuming block (the plan is now KZ);
 * - a settled set proven not sent whose row has no plan any more (a crossed start completed the exchange): its Retry asks
 *   a price before anything is built (at 95ccbd82d it goes to the classic send with no question).
 * Over [BundleChat] and [BundleScene] on [LedgerWorld]. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ARetryOfARowThatStoppedBeingABundleRowAsksItsPriceFirstTest {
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

    @Test
    fun `KZ waiting row becomes K at the resuming block - its Retry asks its exact price before it pays`() =
        runBlocking {
            val world = BundleChat(PEER_KZ_TO_K)
            world.plan = "WaitForFunds"
            val vm = world.screen()
            acceptWaiting(world, vm, "KZ")

            world.store.peerRelayKey = BundleChat.PEER_RELAY_KEY
            NostrChatBridge.registerPublisher { _, _ -> NostrChatBridge.PublishResult(1, "synthetic-zc2344-relay") }
            resumeAndStop(world, vm)

            retryAsksBeforePaying(world, vm, "KZ accepted, K at the resuming block")
        }

    @Test
    fun `K waiting row becomes KZ at the resuming block - its Retry asks its exact price before it pays`() =
        runBlocking {
            val world = BundleChat(PEER_K_TO_KZ, relayKeyKnown = true)
            world.plan = "WaitForFunds"
            val vm = world.screen()
            acceptWaiting(world, vm, "K")

            world.store.peerRelayKey = null
            NostrChatBridge.unregisterPublisher()
            resumeAndStop(world, vm)

            retryAsksBeforePaying(world, vm, "K accepted, KZ at the resuming block")
        }

    @Test
    fun `a settled set proven not sent whose row has no plan any more - its Retry asks a price before it builds anything`() =
        runBlocking {
            LedgerProcess.reset()
            val world = bundleLedgerWorld(PEER_SETTLED, exchangeComplete = true)
            val vm = world.openVm()
            val scene =
                BundleScene(world)
                    .bind(vm)
                    .set(SendAttemptState.NOT_SENT, settled = true)
                    .mark()
                    .row(notSent = true)
            // A plain typed first message (the default amount), stopped before its submit, as a bundle row is.
            world.prefs.rows[scene.rowId] =
                scene.storedRow()!!.copy(
                    sendAmountZatoshi = 1_000L,
                    submitStartedAtMillis = null,
                    submittedTxIds = emptyList(),
                    submitAttemptHeight = null,
                )
            // The cost notice was read (a Pay marks it; this store does not keep that flag).
            PaymentHarness.setField(
                vm,
                "zchatPreferences",
                interceptRelayIdentityStore(world.prefs.proxy, mapOf("hasAcknowledgedMessageCost" to { _ -> true })),
            )
            PaymentHarness.setField(
                vm,
                "firstMessagePlanCheck",
                co.electriccoin.zcash.ui.screen.chat.model.FirstMessagePlanCheck { _, _, _ ->
                    co.electriccoin.zcash.ui.screen.chat.model.FirstMessagePlan.Fundable
                },
            )
            PaymentHarness.loadPendingMessagesFromPrefs(vm)

            vm.retryMessage(PEER_SETTLED, scene.rowId)
            HandshakeHarness.awaitIdle(vm)
            PaymentHarness.eventually(FundsConfirmingChat.QUIET_MS) { world.seam.proposals.get() > 0 }

            assertEquals(
                "the Retry of a row with no plan any more built ${world.seam.proposals.get()} payment(s) and paid " +
                    "${world.seam.paidFigures.sum()} zat in ${world.seam.submits.get()} transaction(s) before any price question " +
                    "(state ${HandshakeHarness.sendMessageState(vm)})",
                0 to 0,
                world.seam.proposals.get() to world.seam.submits.get(),
            )
            // The Pay half (what is paid equals the question's total) is pinned by the two BundleChat cases above, where
            // the send builds and pays for real; this world's classic send stops before its build ("Failed to send
            // message", nothing built), so only "a price question comes first" is asserted here.
            val asked =
                (HandshakeHarness.sendMessageState(vm) as? SendMessageState.NeedsPaidActionConfirmation)
                    ?.confirmation
                    ?.totalCost
                    ?.value
            assertNotNull("the Retry of a row with no plan any more asked no price: ${HandshakeHarness.sendMessageState(vm)}", asked)
        }

    /** Types the first message, is asked the one-transaction price, pays; the wallet cannot pay yet: a waiting row of [shape]. */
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

    /** The funds arrive: the resuming block finds another plan, and the row stops for the user's decision. */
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
        // Whatever the stop showed is dismissed before the user taps Retry.
        if (world.question(vm) != null) vm.dismissPaidAction()
        HandshakeHarness.awaitIdle(vm)
    }

    private suspend fun retryAsksBeforePaying(
        world: BundleChat,
        vm: ChatViewModel,
        case: String,
    ) {
        val row = world.row() ?: throw AssertionError("fixture: no row to retry")
        PaymentHarness.loadPendingMessagesFromPrefs(vm)
        vm.retryMessage(world.peer, row.id)
        HandshakeHarness.awaitIdle(vm)
        world.settled()

        assertEquals(
            "$case: the Retry paid ${world.funds.paidFigures.sum()} zat in ${world.funds.submits.get()} transaction(s) " +
                "(${world.submittedUris().map(Zip321Request::kinds)}) before any price question",
            0,
            world.funds.submits.get(),
        )
        val asked = world.questionTotal(vm)
        assertNotNull("$case: the Retry asked no price: ${HandshakeHarness.sendMessageState(vm)}", asked)
        world.pay(vm)
        assertEquals("$case: the Retry's Pay paid other than its question's total", asked, world.funds.paidFigures.sum())
    }

    private companion object {
        val PEER_KZ_TO_K = SyntheticUnifiedAddress.mainnet(seed = 234401)
        val PEER_K_TO_KZ = SyntheticUnifiedAddress.mainnet(seed = 234402)
        val PEER_SETTLED = SyntheticUnifiedAddress.mainnet(seed = 234403)
    }
}
