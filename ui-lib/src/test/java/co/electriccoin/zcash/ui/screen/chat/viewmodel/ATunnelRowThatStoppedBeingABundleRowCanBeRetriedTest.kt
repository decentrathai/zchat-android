package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.model.ChatSendCopy
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ZC-2376 (medium; Fable re-review of 6df26db8d). A first contact accepted in Tunnel (New Chat asks it as on-chain and
 * writes its row with `acceptedMode = TUNNEL`, ZC-1306) that stopped being a bundle row at its resuming block
 * (`stopBundleRowForDecision` nulls `acceptedMode` with the plan) cannot be retried when its Retry finds no plan:
 * `retryBundleRow` -> `retryFormerBundleRow` -> `refusedFormerBundleRetry` reads `acceptedMode` (null) against the chat's
 * mode (Tunnel, unchanged) and always answers RETRY_MODE_CHANGED: a text about a mode change that did not happen, and a
 * stuck row (the only way out is to delete it and type it again).
 *
 * The row is the one New Chat leaves (a K waiting row accepted in Tunnel); the relay key is gone at the resuming block
 * (KZ now), the row stops; our relay identity went out meanwhile, so its Retry has no plan. The Retry must not be
 * refused with the mode-changed text and must pay nothing before a price question. Over [BundleChat]. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ATunnelRowThatStoppedBeingABundleRowCanBeRetriedTest {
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
    fun `a Tunnel row that stopped being a bundle row, Retry with no plan - not refused as a mode change`() =
        runBlocking {
            val world = BundleChat(PEER, relayKeyKnown = true)
            world.plan = "WaitForFunds"
            val vm = world.screen()
            world.type(vm)
            assertEquals("fixture: the first message was not asked as one transaction", BundleSeams.PAID_ACTION, world.questionAction(vm))
            vm.confirmPaidAction()
            HandshakeHarness.awaitIdle(vm)
            val waiting = world.row() ?: throw AssertionError("fixture: the accepted first contact was not saved as a waiting row")
            assertEquals("fixture: the waiting row is not a K bundle row", "K", BundleSeams.shapeOf(waiting))
            // As New Chat writes a first contact accepted in Tunnel (ZC-1306), and the chat is in Tunnel.
            world.chat.prefs.commitPendingMessage(waiting.copy(acceptedMode = ConversationMode.TUNNEL.name))
            world.chat.fixture.mode = ConversationMode.TUNNEL

            // The relay key is gone at the resuming block: KZ now, the row stops for the user's decision.
            world.store.peerRelayKey = null
            NostrChatBridge.unregisterPublisher()
            world.plan = "Fundable"
            repeat(2) { world.block(vm) }
            world.settled()
            assertEquals("fixture: the row whose plan changed paid at the block", 0, world.funds.submits.get())
            val stopped = world.row() ?: throw AssertionError("fixture: the stopped row is gone")
            assertNull("fixture: the row whose plan changed is still a bundle row", BundleSeams.shapeOf(stopped))
            assertEquals("fixture: the row did not stop FAILED", MessageStatus.FAILED.name, stopped.status)
            assertEquals("fixture: the row did not stop for its plan", ChatSendCopy.FAILED_BUNDLE_PLAN_CHANGED, stopped.failureReason)
            if (world.question(vm) != null) vm.dismissPaidAction()
            HandshakeHarness.awaitIdle(vm)

            // Our relay identity went out meanwhile (another screen): the Retry finds no one-transaction plan.
            world.store.ownBootSent[PEER] = true
            PaymentHarness.loadPendingMessagesFromPrefs(vm)
            vm.retryMessage(PEER, stopped.id)
            HandshakeHarness.awaitIdle(vm)
            world.settled()

            val state = HandshakeHarness.sendMessageState(vm)
            assertNotEquals(
                "the Retry of a Tunnel row whose mode never changed was refused with the mode-changed text: $state",
                ChatSendCopy.RETRY_MODE_CHANGED,
                (state as? SendMessageState.Error)?.message,
            )
            assertEquals("the Retry paid before any price question", 0, world.funds.submits.get())
            assertTrue(
                "the Retry neither asked a price nor took the row: $state (row ${world.row()?.status})",
                world.question(vm) != null || world.row()?.status != MessageStatus.FAILED.name,
            )
        }

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 237601)
    }
}
