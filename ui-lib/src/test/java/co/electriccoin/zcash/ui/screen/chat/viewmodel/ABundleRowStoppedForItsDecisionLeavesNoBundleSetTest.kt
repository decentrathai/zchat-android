package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptState
import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.model.FirstMessagePlan
import co.electriccoin.zcash.ui.screen.chat.model.FirstMessagePlanCheck
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ZC-2362 (medium; GPT cross-family pass verified by Fable at 95ccbd82d). A KZ bundle row whose set is settled (proven
 * not sent): the user taps Retry, is asked the one-transaction price, and the contact's relay key becomes known before
 * Pay, so under the claims the plan is K. The send stops for the user's decision (`stopBundleRowForDecision`: the row
 * loses its bundle flag, its mark is withdrawn), but the settled BUNDLE set stays in the ledger. A bundle row it no longer
 * belongs to keeps it standing, the ledger gate then answers Pending for our classic KEX, and no Retry ends it until a
 * Reset (key exchange stuck; the message may go without a KEX).
 *
 * Must hold: once the row stopped being a bundle row, no BUNDLE entry stands for it. GUARD (green at HEAD): the fixture
 * reaches the stop (nothing paid, the row FAILED with no bundle plan). Seeded on [LedgerWorld] by [BundleScene], with the
 * Retry setup of BundleSettleRunsOnceTest. Synthetic only.
 */
class ABundleRowStoppedForItsDecisionLeavesNoBundleSetTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() = LedgerTests.setUp(sendScopes)

    @After
    fun tearDown() {
        NostrChatBridge.unregisterPublisher()
        LedgerTests.tearDown(sendScopes)
    }

    /** A settled KZ set and its FAILED row; Retry is asked as one transaction; the relay key arrives; Pay. */
    private suspend fun stoppedAtPay(): Pair<LedgerWorld, BundleScene> {
        val world = bundleLedgerWorld(PEER)
        world.seam.ironwoodProposals = true
        val vm = world.openVm()
        val scene =
            BundleScene(world)
                .bind(vm)
                .set(SendAttemptState.NOT_SENT, settled = true)
                .mark()
                .row(notSent = true)
        world.prefs.rows[scene.rowId] =
            scene.storedRow()!!.copy(
                sendAmountZatoshi = 1_000L,
                submitStartedAtMillis = null,
                submittedTxIds = emptyList(),
                submitAttemptHeight = null,
            )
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
        // The contact's relay key becomes known before Pay: under the claims the plan is K, not the KZ that was asked.
        world.prefs.peerNostr[PEER] = "ef".repeat(32)
        NostrChatBridge.registerPublisher { _, _ -> NostrChatBridge.PublishResult(1, "synthetic-zc2362-relay") }
        vm.confirmPaidAction()
        HandshakeHarness.awaitIdle(vm)
        PaymentHarness.eventually(FundsConfirmingChat.QUIET_MS) { world.seam.submits.get() > 0 }
        return world to scene
    }

    @Test
    fun `GUARD - a Retry whose plan turned from KZ to K stops for the user's decision and pays nothing`() =
        runBlocking {
            val (world, scene) = stoppedAtPay()
            assertEquals("fixture: the stopped Retry paid", 0, world.seam.submits.get())
            val row = scene.storedRow() ?: throw AssertionError("fixture: the row is gone")
            assertNull("fixture: the row is still a bundle row (no stop)", BundleSeams.shapeOf(row))
            assertEquals("fixture: the stopped row is not FAILED", MessageStatus.FAILED.name, row.status)
        }

    @Test
    fun `after the stop for the user's decision no BUNDLE entry stands for the row`() =
        runBlocking {
            val (world, scene) = stoppedAtPay()
            assertTrue("fixture: the stopped Retry paid", world.seam.submits.get() == 0)
            assertEquals(
                "the row stopped being a bundle row but its settled BUNDLE set still stands (the KEX gate then answers Pending): " +
                    "${scene.entries()}",
                emptyList<EntryView>(),
                scene.entries(),
            )
        }

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 236201)
    }
}
