package co.electriccoin.zcash.ui.screen.chat.viewmodel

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
 * ZC-2287 (high), owner decision W-205 (2026-11-19: "Stop it after Cancel"; money-path rule 2): in a Shielded chat a Cancel
 * on the first-contact price question means "not now". From then on no automatic key exchange is paid for that chat, by a
 * chat open (the owed-KEX retry and the bootstrap, forced or not), a block, or the bootstrap under the standing
 * automatic-setup consent, until the user sends a message or taps Pay. A later send then still works: it is asked its
 * one-transaction price and Pay sends one bundle, never a lone key exchange (GUARD).
 *
 * Over [BundleChat] (a Shielded chat with a new contact, the standing consent granted). RED at b39cceab9 (product as
 * cb0aef535): a chat open after the Cancel builds our KEX through ensureNostrBootstrapSent -> startNostrBootstrap ->
 * sendKexOnce under the standing consent (2.13.0 behaviour). Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NoAutomaticKeyExchangeAfterACancelledFirstContactTest {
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

    /** A first message typed and its price question Cancelled; then every automatic trigger of the chat, twice. */
    private suspend fun cancelledThenEveryTrigger(world: BundleChat): ChatViewModel {
        val vm = world.screen()
        world.type(vm)
        assertEquals("fixture: not the one-transaction question", BundleSeams.PAID_ACTION, world.questionAction(vm))
        vm.dismissPaidAction()
        HandshakeHarness.awaitIdle(vm)
        repeat(2) {
            world.chatOpen(vm)
            vm.ensureNostrBootstrapSent(PEER, true)
            HandshakeHarness.awaitIdle(vm)
            repeat(3) { world.block(vm) }
        }
        world.settled()
        return vm
    }

    @Test
    fun `after a Cancel no chat open, block or bootstrap under the standing consent pays a key exchange`() =
        runBlocking {
            val world = BundleChat(PEER)
            cancelledThenEveryTrigger(world)

            assertEquals(
                "a key exchange was built after the user cancelled the first contact: ${world.funds.proposed.map(Zip321Request::kinds)}",
                0,
                world.funds.proposed.size,
            )
            assertEquals("something was paid after the user cancelled the first contact", 0, world.funds.submits.get())
        }

    @Test
    fun `after a Cancel and the triggers, the user's next send is still one bundle at its own Pay`() =
        runBlocking {
            val world = BundleChat(PEER)
            val vm = cancelledThenEveryTrigger(world)
            val paidBefore = world.funds.submits.get()

            world.type(vm)
            assertEquals("the next send is not asked as one transaction", BundleSeams.PAID_ACTION, world.questionAction(vm))
            world.pay(vm)
            repeat(2) { world.block(vm) }
            world.chatOpen(vm)
            world.settled()

            assertEquals("the Pay after a Cancel did not send one transaction", paidBefore + 1, world.funds.submits.get())
            assertTrue("the Pay after a Cancel is not the bundle", Zip321Request.isBundle(world.submittedUris().last(), withZboot = true))
        }

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 127440)
    }
}
