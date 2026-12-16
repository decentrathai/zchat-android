package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.PaidAction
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicInteger

/**
 * ZC-2350 (medium; Fable review of 95ccbd82d, F5b). Owner decision W-212 (2026-11-20: follow Fable's recommendation,
 * FABLE_VERIFY_20261120.md "ZC-2350 recommendation"), on top of W-205 ("a Cancel on the first-contact question means not
 * now"). After a Cancel (the hold on), with our keys not exchanged:
 * - (a) a Call tap (`ensureNostrBootstrapSent(peer, force = true)`, AndroidChat's onNeedKeyExchange) builds nothing and
 *   asks the key-exchange price; (b) the same for Reconnect (`reSendOurIdentity`). At 95ccbd82d both are held silently
 *   (`startNostrBootstrap`: `declinedHere`): no question, and the Call screen's toast says "Exchanging secure call keys"
 *   although nothing is exchanged;
 * - a Cancel on that question pays nothing and keeps the hold;
 * - (c) Pay on that question sends one key exchange at the quoted price and ends the hold;
 * - (d) a free relay message the user sends in the chat ends the hold (at 95ccbd82d only the Tunnel "waiting for a secure
 *   connection" route and the paid first-message questions end it; `publishNostrAndRenderLocal` does not);
 * - (e) Delete chat removes the stored hold.
 * Observable behaviour only (what is built and paid, whether a price question is open, the stored hold of seam 10): the
 * question's new texts are not written yet, so no wording and no new question kind is asserted.
 *
 * Over [BundleChat] (a Shielded chat with a new contact, the standing automatic-setup consent granted). GUARDS (green at
 * HEAD): with no Cancel a Call tap builds our key exchange (the tap reaches the KEX sender); after the Cancel a chat open
 * and blocks build nothing (the hold stands). Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AfterAFirstContactCancelCallAndReconnectAskTheKeyExchangePriceTest {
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
        NostrChatBridge.unregisterPublisher()
        sendScopes.close()
        Dispatchers.resetMain()
        BundleChat.resetProcess()
        forgetProcessHolds()
    }

    /** The first message typed, its first-contact question Cancelled: the hold is on, nothing built. */
    private suspend fun cancelled(world: BundleChat): ChatViewModel {
        val vm = world.screen()
        world.type(vm)
        assertEquals("fixture: not the first-contact question", BundleSeams.PAID_ACTION, world.questionAction(vm))
        vm.dismissPaidAction()
        HandshakeHarness.awaitIdle(vm)
        world.settled()
        assertEquals("fixture: the Cancel built a payment", 0, world.funds.proposed.size)
        assertEquals("fixture: the Cancel stored no hold (seam 10)", true, world.store.declinedFirstContacts[PEER])
        return vm
    }

    private suspend fun callTap(
        world: BundleChat,
        vm: ChatViewModel,
    ) {
        vm.ensureNostrBootstrapSent(PEER, true)
        HandshakeHarness.awaitIdle(vm)
        world.settled()
    }

    private suspend fun reconnectTap(
        world: BundleChat,
        vm: ChatViewModel,
    ) {
        vm.reSendOurIdentity(PEER)
        HandshakeHarness.awaitIdle(vm)
        world.settled()
    }

    private fun builtText(world: BundleChat) = "${world.funds.proposed.map(Zip321Request::kinds)}"

    @Test
    fun `GUARD - with no Cancel, a Call tap with our keys not exchanged builds our key exchange`() =
        runBlocking {
            val world = BundleChat(PEER)
            val vm = world.screen()
            callTap(world, vm)
            // ZC-2878 (owner W-262): the tap's own key exchange is asked with its price first, even under the standing consent.
            assertEquals(
                "the Call tap built our key exchange before its priced question: ${builtText(world)}",
                0,
                world.funds.proposed.size,
            )
            assertEquals(
                "the Call tap opened no key-exchange price question (state ${HandshakeHarness.sendMessageState(vm)})",
                PaidAction.KEY_EXCHANGE_ON_TAP.name,
                world.questionAction(vm),
            )
            assertEquals("the question quotes one on-chain message", 1, world.question(vm)!!.confirmation.onChainMessages)
            world.pay(vm)
            assertTrue("fixture: a Call tap reached no key-exchange build: ${builtText(world)}", world.funds.proposed.isNotEmpty())
        }

    @Test
    fun `GUARD - after the Cancel a chat open and blocks build nothing`() =
        runBlocking {
            val world = BundleChat(PEER)
            val vm = cancelled(world)
            world.chatOpen(vm)
            repeat(3) { world.block(vm) }
            world.settled()
            assertEquals("the hold of the Cancel does not stand: ${builtText(world)}", 0, world.funds.proposed.size)
        }

    @Test
    fun `(a) after the Cancel a Call tap builds nothing and asks the key-exchange price`() =
        runBlocking {
            val world = BundleChat(PEER)
            val vm = cancelled(world)

            callTap(world, vm)

            assertEquals("a Call tap after the Cancel built: ${builtText(world)}", 0, world.funds.proposed.size)
            assertNotNull(
                "a Call tap after the Cancel asked no key-exchange price (held silently): ${HandshakeHarness.sendMessageState(vm)}",
                world.question(vm),
            )
        }

    @Test
    fun `(a) Cancel on the Call tap's key-exchange question pays nothing and keeps the hold`() =
        runBlocking {
            val world = BundleChat(PEER)
            val vm = cancelled(world)
            callTap(world, vm)
            assertNotNull(
                "a Call tap after the Cancel asked no key-exchange price (held silently): ${HandshakeHarness.sendMessageState(vm)}",
                world.question(vm),
            )

            vm.dismissPaidAction()
            HandshakeHarness.awaitIdle(vm)
            world.chatOpen(vm)
            repeat(2) { world.block(vm) }
            world.settled()

            assertEquals("a Cancel on the key-exchange question built: ${builtText(world)}", 0, world.funds.proposed.size)
            assertEquals("a Cancel on the key-exchange question ended the hold", true, world.store.declinedFirstContacts[PEER])
        }

    @Test
    fun `(b) after the Cancel a Reconnect tap builds nothing and asks the key-exchange price`() =
        runBlocking {
            val world = BundleChat(PEER)
            val vm = cancelled(world)

            reconnectTap(world, vm)

            assertEquals("a Reconnect tap after the Cancel built: ${builtText(world)}", 0, world.funds.proposed.size)
            assertNotNull(
                "a Reconnect tap after the Cancel asked no key-exchange price (held silently): ${HandshakeHarness.sendMessageState(vm)}",
                world.question(vm),
            )
        }

    @Test
    fun `(c) Pay on the Call tap's key-exchange question sends one key exchange at its quote and ends the hold`() =
        runBlocking {
            val world = BundleChat(PEER)
            val vm = cancelled(world)
            callTap(world, vm)
            val quoted =
                world.questionTotal(vm)
                    ?: throw AssertionError(
                        "a Call tap after the Cancel asked no key-exchange price (held silently): ${HandshakeHarness.sendMessageState(vm)}",
                    )

            world.pay(vm)

            assertEquals("Pay on the key-exchange question did not send one transaction: ${builtText(world)}", 1, world.funds.submits.get())
            assertEquals("Pay sent other than our key exchange", listOf("KEX"), Zip321Request.kinds(world.submittedUris().single()))
            assertTrue(
                "Pay paid ${world.funds.paidFigures.sum()} zat above the quoted $quoted",
                world.funds.paidFigures.sum() <= quoted,
            )
            assertNull("Pay on the key-exchange question did not end the stored hold", world.store.declinedFirstContacts[PEER])
        }

    @Test
    fun `(d) a free relay message the user sends in the chat ends the hold`() =
        runBlocking {
            val world = BundleChat(PEER)
            val vm = cancelled(world)
            // The contact's relay key arrived and the chat is in Tunnel: the user's next message goes over the relays, free.
            val published = AtomicInteger(0)
            world.store.peerRelayKey = BundleChat.PEER_RELAY_KEY
            NostrChatBridge.registerPublisher { _, _ ->
                published.incrementAndGet()
                NostrChatBridge.PublishResult(1, "synthetic-zc2350-relay")
            }
            world.chat.fixture.mode = ConversationMode.TUNNEL

            world.type(vm, "synthetic free words over the relays")
            HandshakeHarness.awaitIdle(vm)
            world.settled()

            assertEquals("fixture: the relay message was paid on-chain: ${builtText(world)}", 0, world.funds.submits.get())
            assertTrue(
                "fixture: the message did not go over the relays: ${HandshakeHarness.sendMessageState(vm)}",
                PaymentHarness.eventually(FundsConfirmingChat.QUIET_MS) { published.get() > 0 },
            )
            assertNull("the user's free relay message did not end the stored hold", world.store.declinedFirstContacts[PEER])
        }

    @Test
    fun `(e) Delete chat removes the stored hold`() =
        runBlocking {
            val world = BundleChat(PEER)
            val vm = cancelled(world)

            vm.hideChat(PEER)
            HandshakeHarness.awaitIdle(vm)

            assertNull("Delete chat left the stored first-contact hold", world.store.declinedFirstContacts[PEER])
            assertTrue("Delete chat left the hold in this process", !heldInProcess(PEER))
        }

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 235001)

        private fun declinedSets() =
            ChatViewModel::class.java.declaredFields
                .filter { Modifier.isStatic(it.modifiers) && it.name.contains("declin", ignoreCase = true) }
                .map { field ->
                    field.isAccessible = true
                    field.get(null)
                }

        /** Whether a process-wide set or map of declined first contacts still holds [peer]. */
        fun heldInProcess(peer: String): Boolean =
            declinedSets().any { (it as? Collection<*>)?.contains(peer) == true || (it as? Map<*, *>)?.containsKey(peer) == true }

        /** Empties every process-wide set of declined first contacts (as TheHoldAfterAFirstContactCancelOutlivesTheProcessTest). */
        fun forgetProcessHolds() {
            declinedSets().forEach { holder ->
                (holder as? MutableCollection<*>)?.clear()
                (holder as? MutableMap<*, *>)?.clear()
            }
        }
    }
}
