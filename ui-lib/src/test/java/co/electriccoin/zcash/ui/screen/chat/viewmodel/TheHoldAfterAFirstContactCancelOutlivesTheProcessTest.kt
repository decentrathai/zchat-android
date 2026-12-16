package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.model.PROPOSAL_POOL_SAPLING
import co.electriccoin.zcash.ui.common.model.ProposalChange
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
import java.lang.reflect.Modifier

/**
 * ZC-2316 (high), owner decision W-205 (2026-11-19): "a Cancel on the first-contact question means not now: no automatic
 * key exchange for that chat (bootstrap, chat open, block) until the user sends a message or taps Pay". The ZC-2287 fix
 * (7e11e2720) keeps that hold in a process-wide set only, and sets it only for the one-transaction question, so:
 * - after the app's process ends (a restart, the system killing it in the background), the next chat open pays our KEX
 *   (17,000 zat) under the standing automatic-setup consent, with no question;
 * - a Cancel on the classic FIRST_MESSAGE question (the first-contact question when the one transaction cannot be built
 *   in Ironwood, e.g. a Sapling change; it quotes the same KEX as a setup leg) holds nothing at all.
 * The classic question counts as a first-contact question in W-205's sense: it is the price question of the first
 * message to a new contact, and its quote carries our key exchange (and relay identity) as setup legs, which is exactly
 * the payment ZC-2287 found going out after the Cancel.
 *
 * The hold is stored per contact (seam 10, OneTransactionSenderSeams.kt; compat-2124: a new key that an in-place upgrade
 * reads as absent, which means "no hold", the 2.13.0 behaviour of a chat with no Cancel). The restart here is
 * [BundleChat.restart] (screens gone, process-wide sets gone, the store and the ledger kept) plus the end of every
 * process-wide set of declined first contacts ([forgetProcessHolds]). GUARD: the user's own send after the restart is
 * still asked as one transaction and its Pay sends one bundle, and the stored hold ends there.
 *
 * Over [BundleChat] (a Shielded chat with a new contact, the standing consent granted). RED at bc5175a18: a chat open after
 * the restart builds our KEX (ensureNostrBootstrapSent -> startNostrBootstrap -> sendKexOnce), and the classic Cancel
 * holds nothing even in the same process. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TheHoldAfterAFirstContactCancelOutlivesTheProcessTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        BundleChat.resetProcess()
        forgetProcessHolds()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
        BundleChat.resetProcess()
        forgetProcessHolds()
    }

    @Test
    fun `after a Cancel on the one-transaction question and a restart, no chat open, block or bootstrap pays a key exchange`() =
        runBlocking {
            val world = BundleChat(PEER)
            val vm = world.screen()
            cancel(world, vm, BundleSeams.PAID_ACTION)

            val after = restart(world, vm)
            everyTrigger(world, after)

            assertNothingPaid(world, "after a Cancel on the one-transaction question and a restart")
            assertEquals("the hold of the Cancel is not stored for the contact (seam 10)", true, world.store.declinedFirstContacts[PEER])
        }

    @Test
    fun `after a Cancel on the classic first-message question, no chat open, block or bootstrap pays a key exchange`() =
        runBlocking {
            val world = BundleChat(PEER)
            classicShape(world)
            val vm = world.screen()
            cancel(world, vm, CLASSIC_ACTION)

            everyTrigger(world, vm)

            assertNothingPaid(world, "after a Cancel on the classic first-message question")
        }

    @Test
    fun `after a Cancel on the classic first-message question and a restart, nothing pays a key exchange`() =
        runBlocking {
            val world = BundleChat(PEER)
            classicShape(world)
            val vm = world.screen()
            cancel(world, vm, CLASSIC_ACTION)

            val after = restart(world, vm)
            everyTrigger(world, after)

            assertNothingPaid(world, "after a Cancel on the classic first-message question and a restart")
            assertEquals(
                "the hold of the classic Cancel is not stored for the contact (seam 10)",
                true,
                world.store.declinedFirstContacts[PEER],
            )
        }

    @Test
    fun `after a Cancel and a restart, the user's send is one bundle at its own Pay and ends the stored hold`() =
        runBlocking {
            val world = BundleChat(PEER)
            val vm = world.screen()
            cancel(world, vm, BundleSeams.PAID_ACTION)
            val after = restart(world, vm)
            everyTrigger(world, after)
            assertNothingPaid(world, "after a Cancel and a restart, before the user's send")
            val paidBefore = world.funds.submits.get()

            world.type(after)
            assertEquals("the send after the restart is not asked as one transaction", BundleSeams.PAID_ACTION, world.questionAction(after))
            world.pay(after)
            repeat(2) { world.block(after) }
            world.chatOpen(after)
            world.settled()

            assertEquals("the Pay after the Cancel and the restart did not send one transaction", paidBefore + 1, world.funds.submits.get())
            assertTrue(
                "the Pay after the Cancel and the restart is not the bundle",
                Zip321Request.isBundle(world.submittedUris().last(), withZboot = true),
            )
            assertNull("the Pay did not end the stored hold", world.store.declinedFirstContacts[PEER])
        }

    /** Types the first message, checks it is asked [action], and Cancels it. */
    private suspend fun cancel(
        world: BundleChat,
        vm: ChatViewModel,
        action: String,
    ) {
        world.type(vm)
        assertEquals("fixture: not the expected first-contact question", action, world.questionAction(vm))
        vm.dismissPaidAction()
        HandshakeHarness.awaitIdle(vm)
    }

    /** The process ends and the chat opens again: a new screen over the same store and ledger, no process-wide holds. */
    private suspend fun restart(
        world: BundleChat,
        vm: ChatViewModel,
    ): ChatViewModel {
        val after = world.restart(vm)
        forgetProcessHolds()
        return after
    }

    /** Every automatic trigger of the chat, twice: a chat open, a forced bootstrap, three blocks. */
    private suspend fun everyTrigger(
        world: BundleChat,
        vm: ChatViewModel,
    ) {
        repeat(2) {
            world.chatOpen(vm)
            vm.ensureNostrBootstrapSent(PEER, true)
            HandshakeHarness.awaitIdle(vm)
            repeat(3) { world.block(vm) }
        }
        world.settled()
    }

    /** A shape the one transaction cannot take (a Sapling change), so the first message is asked the classic question. */
    private fun classicShape(world: BundleChat) {
        world.funds.shape = { n -> BundleProposalBytes.ironwood(n) to listOf(ProposalChange(9_000L, PROPOSAL_POOL_SAPLING)) }
    }

    private fun assertNothingPaid(
        world: BundleChat,
        whenText: String,
    ) {
        assertEquals(
            "a key exchange was built $whenText: ${world.funds.proposed.map(Zip321Request::kinds)}",
            0,
            world.funds.proposed.size,
        )
        assertEquals("something was paid $whenText", 0, world.funds.submits.get())
    }

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 127446)
        const val CLASSIC_ACTION = "FIRST_MESSAGE"

        /**
         * The end of the process for a declined first contact: every process-wide (static) set or map of ChatViewModel
         * whose name says it holds declined first contacts (7e11e2720: `declinedFirstContacts`) is emptied. Only the store
         * outlives it.
         */
        fun forgetProcessHolds() {
            ChatViewModel::class.java.declaredFields
                .filter { Modifier.isStatic(it.modifiers) && it.name.contains("declin", ignoreCase = true) }
                .forEach { field ->
                    field.isAccessible = true
                    (field.get(null) as? MutableCollection<*>)?.clear()
                    (field.get(null) as? MutableMap<*, *>)?.clear()
                }
        }
    }
}
