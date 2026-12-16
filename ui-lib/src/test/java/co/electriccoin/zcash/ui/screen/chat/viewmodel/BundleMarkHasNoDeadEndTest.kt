package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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

/**
 * ZC-1274 test 29 (SPEC draft 3.2 section 2.5 "The owed mark", 2.6 "States"; money-path rules 2 and 3): a `bundle` mark
 * never strands the chat and never pays. The first block after the hand-off keeps it and pays nothing; a mined own KEX of
 * its key read in a later process clears it (answer 3, `Done`) with nothing paid; a mark whose row is tombstoned or
 * missing with no entry standing is adoptable by the next first message, which is one bundle; a row deleted while its
 * outcome is unknown keeps the mark and the set, and nothing is paid for it again.
 *
 * RED at 33e8269a7: no one-transaction first contact exists, a `bundle` reason is unknown (a block pays it as a first
 * message's KEX or leaves it Pending for ever). Not covered here: the build parked before its submit and released by its
 * SendBuildDeadline with a Reset beside it, and the claim's release-once-by-token (internal; reported). Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BundleMarkHasNoDeadEndTest {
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
    fun `the first block after the hand-off keeps the mark and pays nothing`() =
        runBlocking {
            val world = BundleChat(PEER)
            val vm = world.screen()
            val gate = CompletableDeferred<Unit>()
            world.funds.holdSubmits = gate
            world.type(vm)
            assertEquals(BundleSeams.PAID_ACTION, world.questionAction(vm))
            vm.confirmPaidAction()
            withTimeout(HandshakeHarness.TIMEOUT_MS) { world.funds.submitEntered.await() }
            world.block(vm)
            world.block(vm)
            assertTrue("the first block after the hand-off cleared the bundle mark", PEER in world.chat.kexOwed)
            assertEquals("a block paid beside the handed-off bundle", 1, world.funds.stored.size)
            world.funds.holdSubmits = null
            gate.complete(Unit)
            Unit
        }

    @Test
    fun `a mined own KEX read in a later process clears the mark with nothing paid`() =
        runBlocking {
            val world = bundleLedgerWorld(PEER)
            val vm = world.openVm()
            val scene =
                BundleScene(world)
                    .bind(vm)
                    .set(SendAttemptState.LIVE)
                    .markers()
                    .mark()
                    .row(notSent = false)
            world.wallet.txs = listOf(scene.minedOwnKex(BundleScene.N + 3))
            world.restart()
            AutoSpendVm.setHistoryRead(true)
            val again = world.openVm()
            world.pass(again, BundleScene.N + 4)
            world.blockTick(again, BundleScene.N + 5)
            world.chatOpen(again)
            assertFalse("a mined bundle left its mark for ever", PEER in world.prefs.kexOwed)
            assertEquals("clearing the mark paid something", 0, world.seam.stored.size)
        }

    @Test
    fun `a mark whose row is gone and no entry stands is adopted by the next first message, sent as one bundle`() =
        runBlocking {
            val world = BundleChat(PEER)
            world.chat.kexOwed += PEER
            world.store.reasons[PEER] = BundleSeams.owedReason("pending_gone_${System.nanoTime()}")
            val vm = world.screen()
            world.type(vm)
            assertEquals("a tombstoned row's mark held the next first message back", BundleSeams.PAID_ACTION, world.questionAction(vm))
            world.pay(vm)
            assertEquals(1, world.funds.submits.get())
            assertTrue(Zip321Request.isBundle(world.submittedUris().single(), withZboot = true))
        }

    @Test
    fun `a row deleted while its outcome is unknown keeps the mark and the set, and nothing is paid again`() =
        runBlocking {
            val world = BundleChat(PEER)
            val vm = world.screen()
            world.funds.outcome = { _, ids ->
                co.electriccoin.zcash.ui.common.model.SubmitResult
                    .GrpcFailure(ids)
            }
            world.sendFirstContact(vm)
            val id = world.row()?.id ?: throw AssertionError("no row")
            assertTrue("the handed-off first contact left no LIVE BUNDLE set", world.bundleEntries().any { it.state == "LIVE" })
            vm.hideMessage(id)
            HandshakeHarness.awaitIdle(vm)
            assertTrue("Delete of a row whose outcome is unknown dropped the mark", PEER in world.chat.kexOwed)
            assertTrue("Delete of a row whose outcome is unknown dropped the set", world.bundleEntries().size == 2)
            repeat(3) { world.block(vm) }
            world.chatOpen(vm)
            world.type(vm, "synthetic second words")
            if (world.question(vm) != null) vm.confirmPaidAction()
            HandshakeHarness.awaitIdle(vm)
            world.settled()
            assertEquals("something was paid again for a deleted bundle still being checked", 1, world.funds.stored.size)
        }

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 127429)
    }
}
