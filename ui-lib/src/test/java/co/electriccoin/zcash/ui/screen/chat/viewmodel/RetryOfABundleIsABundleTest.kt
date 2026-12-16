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
 * ZC-1274 test 30 (SPEC draft 3 2.2 "Retry"; draft 3.2 2.6 "The set ends only as a set" and "States"; money-path rule 3): the
 * Retry of a bundle row keeps the row, asks a new exact price and sends ONE bundle, never three transactions: after a price
 * change, after a refused write, after a kill that left nothing standing. A row "not sent" at once after a kill, its set
 * LIVE with no txid, is answered "still being checked" and paid nothing. A Retry re-planned from KZ to K deletes the old
 * ZBOOT entry in the commit that begins the new attempt and leaves no entry behind that holds later ZBOOTs.
 *
 * RED at 33e8269a7: the first message and its Retry are the classic path (KEX alone first). Not covered here: the expiry
 * case (a pass-driven NOT_SENT then Retry is in test 28). Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RetryOfABundleIsABundleTest {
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

    private suspend fun retryIsOneBundle(
        label: String,
        spoil: (BundleChat) -> Unit,
        mend: (BundleChat) -> Unit,
    ) {
        BundleChat.resetProcess()
        val world = BundleChat(PEER)
        val vm = world.screen()
        world.type(vm)
        assertEquals("$label: not the one-transaction question", BundleSeams.PAID_ACTION, world.questionAction(vm))
        spoil(world)
        world.pay(vm)
        assertEquals("$label: fixture: the first try paid", 0, world.funds.submits.get())
        mend(world)
        val id = world.row()?.id ?: throw AssertionError("$label: no row to retry")
        vm.retryMessage(PEER, id)
        HandshakeHarness.awaitIdle(vm)
        assertEquals("$label: the Retry is not asked as one transaction", BundleSeams.PAID_ACTION, world.questionAction(vm))
        world.pay(vm)
        repeat(2) { world.block(vm) }
        world.chatOpen(vm)
        world.settled()
        assertEquals("$label: the Retry paid ${world.funds.submits.get()} transactions", 1, world.funds.submits.get())
        assertTrue("$label: the Retry is not the bundle", Zip321Request.isBundle(world.submittedUris().single(), withZboot = true))
        assertEquals("$label: the Retry did not keep the row", id, world.row()?.id)
    }

    @Test
    fun `after a price change the Retry is one bundle`() =
        runBlocking { retryIsOneBundle("price change", { it.funds.feeDelta = 5_000L }, { it.funds.feeDelta = 0L }) }

    @Test
    fun `after a refused write the Retry is one bundle`() =
        runBlocking { retryIsOneBundle("refused write", { it.store.refuseSubmitRecord = true }, { it.store.refuseSubmitRecord = false }) }

    @Test
    fun `a row not sent at once after a kill, its set LIVE with no txid, is still being checked and paid nothing`() =
        runBlocking {
            val world = BundleChat(PEER)
            val vm = world.screen()
            world.type(vm)
            world.ledger.afterMethod("beginPair") { killHere() }
            runCatching { world.pay(vm) }
            world.ledger.clearHooks()
            val again = world.restart(vm)
            val id = world.row()?.id ?: throw AssertionError("the killed first contact left no row")
            again.retryMessage(PEER, id)
            HandshakeHarness.awaitIdle(again)
            assertNull("a Retry over a LIVE set was asked a price", world.question(again))
            world.settled()
            assertEquals("a Retry over a LIVE set paid", 0, world.funds.stored.size)
            assertTrue("the set was dropped", world.bundleEntries().isNotEmpty())
        }

    @Test
    fun `a Retry re-planned from KZ to K deletes the old ZBOOT entry in the commit that begins the new attempt`() =
        runBlocking {
            val world = BundleChat(PEER)
            val vm = world.screen()
            world.funds.outcome = { _, ids ->
                co.electriccoin.zcash.ui.common.model.SubmitResult
                    .GrpcFailure(ids)
            }
            world.sendFirstContact(vm)
            assertEquals("the first contact did not write a KZ set", listOf("KEX", "ZBOOT"), world.bundleEntries().map { it.kind }.sorted())
            // The set is proven not sent and settled; the row is not sent. Then the contact's relay key becomes known.
            for (entry in world.bundleEntries()) {
                world.ledger.remove(entry)
                world.ledger.put(entry.with("state" to SendAttemptState.NOT_SENT, "provenNotSentAtHeight" to SendAttemptHarness.H + 400))
            }
            world.store.peerRelayKey = BundleChat.PEER_RELAY_KEY
            NostrChatBridge.registerPublisher { _, _ -> NostrChatBridge.PublishResult(1, "synthetic-zc1274-k") }
            world.funds.outcome = { _, ids ->
                co.electriccoin.zcash.ui.common.model.SubmitResult
                    .Success(ids)
            }
            val id = world.row()?.id ?: throw AssertionError("no row")
            val writesBefore = world.ledger.writes().size
            vm.retryMessage(PEER, id)
            HandshakeHarness.awaitIdle(vm)
            if (world.question(vm) != null) world.pay(vm)
            assertEquals("the re-planned Retry left the old ZBOOT entry", listOf("KEX"), world.bundleEntries().map { it.kind })
            val writes = world.ledger.writes().drop(writesBefore)
            assertTrue(
                "the old ZBOOT entry was deleted by a separate write, not the commit that began the K attempt: $writes",
                "delete" !in writes,
            )
            assertTrue("the K attempt was not begun: $writes", writes.any { it == "begin" || it == "beginPair" })
        }

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 127430)
    }
}
