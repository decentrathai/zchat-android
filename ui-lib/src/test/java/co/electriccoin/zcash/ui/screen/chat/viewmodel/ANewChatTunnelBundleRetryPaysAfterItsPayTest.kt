package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptState
import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.model.ChatSendCopy
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.FirstMessagePlan
import co.electriccoin.zcash.ui.screen.chat.model.FirstMessagePlanCheck
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ZC-2346 (medium; Fable review of 95ccbd82d, finding F3). SPEC draft 3 section 2.2: "Retry keeps the row ... re-plans,
 * asks a new exact price and sends one bundle". New Chat writes its bundle row with no `acceptedMode` (ZchatComposeVM's
 * onSubmitStarting, ZC-2284); in a Tunnel chat, once that bundle is proven not sent, the row's Retry asks its exact price,
 * and its Pay comes back to `retryMessage(costConfirmed = true)`, which skips the bundle branch and meets the classic gate
 * "a pending_ row in a relay mode not accepted in it": RETRY_MODE_CHANGED. The Retry never works for that row.
 *
 * Here: a New Chat Tunnel KZ bundle row (as New Chat writes it: no accepted mode, price or account) proven not sent, its set
 * NOT_SENT; Retry -> the one-transaction question -> Pay actually retries (the settle, a new attempt, one build) and is not
 * refused with RETRY_MODE_CHANGED. Over [BundleScene] on [LedgerWorld] (the template of BundleSettleRunsOnceTest's Retry
 * case). Synthetic only.
 */
class ANewChatTunnelBundleRetryPaysAfterItsPayTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() = LedgerTests.setUp(sendScopes)

    @After
    fun tearDown() {
        NostrChatBridge.unregisterPublisher()
        LedgerTests.tearDown(sendScopes)
    }

    @Test
    fun `a New Chat Tunnel bundle proven not sent - Retry, its exact price, Pay retries it`() =
        runBlocking {
            val world = bundleLedgerWorld(PEER, mode = ConversationMode.TUNNEL)
            world.seam.ironwoodProposals = true
            val vm = world.openVm()
            val scene =
                BundleScene(world)
                    .bind(vm)
                    .set(SendAttemptState.NOT_SENT)
                    .markers()
                    .mark()
                    .row(notSent = true)
            // The row as New Chat writes it: a plain typed first message at the default amount, no accepted mode.
            val written = scene.storedRow()!!.copy(sendAmountZatoshi = 1_000L)
            assertNull("fixture: a New Chat bundle row carries no accepted mode", written.acceptedMode)
            world.prefs.rows[scene.rowId] = written
            PaymentHarness.setField(
                vm,
                "zchatPreferences",
                interceptRelayIdentityStore(
                    world.prefs.proxy,
                    mapOf(
                        "needsConversationInit" to { _ -> true },
                        "hasAcknowledgedMessageCost" to { _ -> true },
                        "setKexOwedReason" to { a ->
                            val (peer, reason) = a!![0] as String to a[1] as String?
                            if (reason == null) world.prefs.kexOwedReason.remove(peer) else world.prefs.kexOwedReason[peer] = reason
                            true
                        },
                    ),
                ),
            )
            PaymentHarness.setField(vm, "firstMessagePlanCheck", FirstMessagePlanCheck { _, _, _ -> FirstMessagePlan.Fundable })
            PaymentHarness.loadPendingMessagesFromPrefs(vm)

            vm.retryMessage(PEER, scene.rowId)
            HandshakeHarness.awaitIdle(vm)
            assertEquals(
                "fixture: the Retry was not asked as one transaction: ${HandshakeHarness.sendMessageState(vm)}",
                BundleSeams.PAID_ACTION,
                world.question(vm),
            )
            vm.confirmPaidAction()
            HandshakeHarness.awaitIdle(vm)
            PaymentHarness.eventually(FundsConfirmingChat.QUIET_MS) { world.seam.proposals.get() > 0 }

            val state = HandshakeHarness.sendMessageState(vm)
            assertNotEquals(
                "the Pay of the New Chat Tunnel bundle's Retry was refused as a mode change",
                ChatSendCopy.RETRY_MODE_CHANGED,
                (state as? SendMessageState.Error)?.message,
            )
            assertTrue(
                "the Pay of the Retry began no new attempt: ${world.ledger.calls.toList()} ($state)",
                "beginPair" in world.ledger.calls,
            )
            assertEquals("the Pay of the Retry did not build its one transaction ($state)", 1, world.seam.proposals.get())
        }

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 234601)
    }
}
