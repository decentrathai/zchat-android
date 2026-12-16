package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.model.SubmitResult
import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ZC-1274 test 30, the expiry case RetryOfABundleIsABundleTest leaves out (SPEC draft 3.2 sections 2.6 "The settle" and
 * "States": "Proven not sent", "Retry, same shape"; ZC-2279 item 30; money-path rule 3). A first contact handed off with
 * an unknown outcome expires unmined: its set is proven not sent (the same txid on both entries, past its expiry). The row's
 * Retry settles the set first, inside the contact's claims, then asks a new exact price as one transaction and sends ONE
 * bundle: two transactions in all (the expired one and the Retry), never the three of a classic first contact. The row is
 * kept, and a block or a chat open after the Retry pays nothing more.
 *
 * The proof is written as the ledger pass writes it (NOT_SENT at a height past the expiry, the txid kept); the pass-driven
 * proof of a bundle set is in tests 27 and 28. Over [BundleChat]. GUARD at cb0aef535 (the Retry settles and sends one
 * bundle); before b33d7f8bb there was no bundle and the Retry was the classic path. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RetryAfterABundleExpiredIsOneBundleTest {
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
    fun `after its first contact expired unmined, the row's Retry settles the set first and sends one bundle`() =
        runBlocking {
            val world = BundleChat(PEER)
            val vm = world.screen()
            world.funds.outcome = { _, ids -> SubmitResult.GrpcFailure(ids) }
            world.sendFirstContact(vm)
            assertEquals("fixture: the first contact was not handed off once", 1, world.funds.submits.get())
            val handedOff = world.bundleEntries()
            assertEquals("fixture: the first contact did not write a KZ set", listOf("KEX", "ZBOOT"), handedOff.map { it.kind }.sorted())
            assertTrue("fixture: the set carries no txid", handedOff.all { it.txIds.isNotEmpty() })

            // It expired unmined: the set is proven not sent, as the pass writes it.
            val expiry = handedOff.flatMap { it.expiries.values }.maxOrNull() ?: throw AssertionError("fixture: the set has no expiry")
            for (entry in handedOff) {
                world.ledger.remove(entry)
                world.ledger.put(entry.with("state" to SendAttemptState.NOT_SENT, "provenNotSentAtHeight" to expiry + 10))
            }
            world.funds.outcome = { _, ids -> SubmitResult.Success(ids) }
            val id = world.row()?.id ?: throw AssertionError("fixture: no row")
            val callsBefore = world.ledger.calls.size

            vm.retryMessage(PEER, id)
            HandshakeHarness.awaitIdle(vm)
            assertEquals(
                "the Retry of an expired bundle is not asked as one transaction",
                BundleSeams.PAID_ACTION,
                world.questionAction(vm),
            )
            world.pay(vm)
            repeat(2) { world.block(vm) }
            world.chatOpen(vm)
            world.settled()

            assertEquals("an expired bundle and its Retry paid ${world.funds.submits.get()} transactions", 2, world.funds.submits.get())
            assertTrue("the Retry is not the bundle", Zip321Request.isBundle(world.submittedUris().last(), withZboot = true))
            val calls = world.ledger.calls.drop(callsBefore)
            assertTrue(
                "the Retry began its attempt before the expired set was settled: $calls",
                calls.indexOf("markSettledPair") in 0 until calls.indexOf("beginPair"),
            )
            assertEquals("the Retry did not keep the row", id, world.row()?.id)
        }

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 127436)
    }
}
