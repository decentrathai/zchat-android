package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptState
import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ZC-1274 test 31 (SPEC draft 3 2.2 "A row whose plan changed"; draft 3.2 2.6 "The set ends only as a set", "States"): a row
 * that stops being a bundle row ends its set under the claims, settle first and then delete, clears `firstContactBundle`
 * and withdraws or converts its mark.
 * - A waiting row whose plan changed (KZ accepted, then the contact's relay key became known: K) stops for the user's
 *   decision, pays nothing and is no longer a bundle row.
 * - Crossed start, then Accept (the exchange completes), then our bundle is proven not sent: the set is settled and deleted,
 *   the row is no longer a bundle row, and its Retry asks the classic price and is not held.
 *
 * Seam 4 (`firstContactBundle`). RED at 33e8269a7: no row is a bundle row, and nothing settles or deletes a set.
 * Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ARowThatStopsBeingABundleRowEndsItsSetTest {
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
    fun `a waiting row whose plan changed stops for a decision, pays nothing and is no longer a bundle row`() =
        runBlocking {
            val world = BundleChat(PEER)
            world.plan = "WaitForFunds"
            val vm = world.screen()
            world.type(vm)
            assertEquals(BundleSeams.PAID_ACTION, world.questionAction(vm))
            vm.confirmPaidAction()
            HandshakeHarness.awaitIdle(vm)
            val row = world.row() ?: throw AssertionError("the accepted first contact was not saved as a waiting row")
            assertEquals("the waiting row is not a KZ bundle row", "KZ", BundleSeams.shapeOf(row))

            world.store.peerRelayKey = BundleChat.PEER_RELAY_KEY
            NostrChatBridge.registerPublisher { _, _ -> NostrChatBridge.PublishResult(1, "synthetic-zc1274-plan") }
            world.plan = "Fundable"
            repeat(2) { world.block(vm) }
            world.settled()

            assertEquals("a waiting row whose plan changed paid without asking", 0, world.funds.submits.get())
            assertNull("the row whose plan changed is still a bundle row", world.row()?.let(BundleSeams::shapeOf))
            assertTrue(
                "the row did not stop for a decision",
                world.row()?.status == co.electriccoin.zcash.ui.screen.chat.model.MessageStatus.FAILED.name ||
                    world.question(vm) != null,
            )
        }

    @Test
    fun `crossed start, Accept, then the bundle proven not sent - the set is settled and deleted, the Retry asks the classic price`() =
        runBlocking {
            LedgerProcess.reset()
            val world = bundleLedgerWorld(PEER, exchangeComplete = true)
            val vm = world.openVm()
            val scene =
                BundleScene(world)
                    .bind(vm)
                    .set(SendAttemptState.NOT_SENT)
                    .markers()
                    .mark()
                    .row(notSent = true)

            world.pass(vm, BundleScene.N + 500)
            world.pass(vm, BundleScene.N + 501)

            val calls = world.ledger.calls.toList()
            assertTrue("the set of a row that stopped being a bundle row was not ended: ${scene.entries()}", scene.entries().isEmpty())
            assertTrue(
                "it was deleted without being settled first: $calls",
                calls.indexOf("markSettledPair") in 0 until calls.indexOf("deletePair"),
            )
            assertNull("the row is still a bundle row", scene.storedRow()?.let(BundleSeams::shapeOf))

            PaymentHarness.loadPendingMessagesFromPrefs(vm)
            vm.retryMessage(PEER, scene.rowId)
            HandshakeHarness.awaitIdle(vm)
            assertTrue(
                "the Retry of a row that is no longer a bundle row was held or asked the bundle price: ${world.question(vm)}",
                world.question(vm) != BundleSeams.PAID_ACTION,
            )
        }

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 127431)
    }
}
