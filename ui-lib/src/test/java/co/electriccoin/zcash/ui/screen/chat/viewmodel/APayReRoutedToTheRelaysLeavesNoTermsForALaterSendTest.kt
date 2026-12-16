package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.PaidAction
import co.electriccoin.zcash.ui.screen.chat.model.ZMSGProtocol
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.awaitIdle
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.installClocks
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.priceQuestion
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.processWideHolds
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.state
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicLong

/**
 * ZC-2626 (coverage of the ZC-2622 fix, money-path rules 1 and 2). A Pay whose message the relays take instead of the chain
 * (its chat became Tunnel or Open while the question was open) leaves nothing of that question's terms for a later send:
 * `dropTermsOfAReRoutedPay` (ChatViewModel ~:22140, called from sendMessage ~:19387) drops the contact's
 * `acceptedFirstMessages`, `acceptedBundles` and `unsentZbootQuotes` entries.
 *
 * 1. A one-transaction first-contact Pay re-routed to Tunnel: a leftover `acceptedBundles` entry would make the next
 *    Shielded message, which asks nothing, a one-transaction send at the stale total (doSendMessage ~:22240-22256).
 * 2. A first-message Pay re-routed to Open (the relays came up, the contact's relay key is known): no quoted ZBOOT and no
 *    terms stay.
 * 3. A contact-moved-to-Shielded Pay (ZC-1478, its messageOnly terms ~:19652) re-routed to Tunnel: its terms do not stay.
 *
 * Coverage: expected to pass at 25d2040e1 (the ZC-2622 fix covers the shared re-route exit). Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class APayReRoutedToTheRelaysLeavesNoTermsForALaterSendTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() {
        LiveSenders.resetForTest()
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        ReRoutedFirstMessageChat.resetProcessState()
        BundleChat.resetProcess()
        clearAcceptedBundles()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
        ReRoutedFirstMessageChat.resetProcessState()
        BundleChat.resetProcess()
        clearAcceptedBundles()
        LiveSenders.resetForTest()
    }

    @Test
    fun `1 - a one-transaction first-contact Pay re-routed to Tunnel leaves no accepted bundle for the next message`() =
        runBlocking {
            val world = BundleChat(SyntheticUnifiedAddress.mainnet(seed = PEER_SEED))
            NostrChatBridge.registerPublisher { _, _ -> NostrChatBridge.PublishResult(1, "synthetic-2626-rumor") }
            val vm = world.screen()
            val now = AtomicLong(CLOCK_START_MS)
            assertTrue("fixture: ChatViewModel has no paidQuestionClock", installClocks(vm) { now.get() })

            world.type(vm)
            assertEquals("fixture: the first message was not asked as one transaction", BundleSeams.PAID_ACTION, world.questionAction(vm))
            val asked = world.question(vm)!!

            world.chat.fixture.mode = ConversationMode.TUNNEL
            now.addAndGet(ChatViewModel.PAID_QUESTION_REPLACE_GUARD_MS + 1)
            vm.confirmPaidAction(asked.questionId)
            awaitIdle(vm)
            world.settled()
            val bundleEntriesAfterReRoute = world.bundleEntries().size

            assertFalse(
                "the re-routed one-transaction Pay left its accepted bundle (${asked.confirmation.totalCost.value} zat) for " +
                    "the contact's next send",
                processWideHolds("acceptedBundles", world.peer),
            )
            assertFalse("the re-routed Pay left its terms", processWideHolds("acceptedFirstMessages", world.peer))
            assertFalse("the re-routed Pay left its quoted ZBOOT", processWideHolds("unsentZbootQuotes", world.peer))

            // The next Shielded message is no one-transaction send at the stale total.
            world.chat.fixture.mode = ConversationMode.VAULT
            world.type(vm, LATER)
            world.settled()
            assertEquals(
                "the next Shielded message (state ${state(vm)}) was sent as a one-transaction first contact with no question " +
                    "of its own",
                bundleEntriesAfterReRoute,
                world.bundleEntries().size,
            )
        }

    @Test
    fun `2 - a first-message Pay re-routed to Open leaves no quoted ZBOOT and no terms`() =
        runBlocking {
            val peer = "usynthetic2626reroutedopen01"
            val world = ReRoutedFirstMessageChat(peer, consent = true)
            val vm = world.viewModel()
            PaymentHarness.setField(vm, "zchatPreferences", relayKeyKnown(world))
            val now = AtomicLong(CLOCK_START_MS)
            assertTrue("fixture: ChatViewModel has no paidQuestionClock", installClocks(vm) { now.get() })

            // The relays are down: the question quotes our ZBOOT.
            assertTrue("fixture: the first message was not accepted", world.chat.typeAndSend(vm, FIRST))
            val first = priceQuestion(vm) ?: throw AssertionError("fixture: no price question: ${state(vm)}")
            assertTrue("fixture: the question does not quote our ZBOOT", first.confirmation.includesRelayIdentity)

            // The relays come up and the chat becomes Open; Pay after the window.
            world.relaysUp()
            world.mode = ConversationMode.OPEN
            now.addAndGet(ChatViewModel.PAID_QUESTION_REPLACE_GUARD_MS + 1)
            vm.confirmPaidAction(first.questionId)
            awaitIdle(vm)

            assertEquals("fixture: the Open Pay paid on-chain", 0, world.proposals())
            assertTrue("fixture: the relays took nothing", world.published.isNotEmpty())
            assertFalse("the Open re-route left its quoted ZBOOT", processWideHolds("unsentZbootQuotes", peer))
            assertFalse("the Open re-route left its terms", processWideHolds("acceptedFirstMessages", peer))
            assertFalse("the Open re-route wrote a ZBOOT allowance", peer in world.quoted)
        }

    @Test
    fun `3 - a contact-moved-to-Shielded Pay re-routed to Tunnel leaves no terms`() =
        runBlocking {
            val phone =
                RealModeStorePhone(
                    MOVED_PEER,
                    ConversationMode.TUNNEL,
                    consent = true,
                    exchangeComplete = true,
                    relayKey = MOVED_RELAY_KEY,
                )
            phone.real.recordPeerIronwoodCap(MOVED_PEER, true, System.currentTimeMillis() / 1000 - 60)
            phone.relaysUp()
            val vm = phone.viewModel()
            val now = AtomicLong(CLOCK_START_MS)
            assertTrue("fixture: ChatViewModel has no paidQuestionClock", installClocks(vm) { now.get() })
            RealModeStorePhone.invoke(
                vm,
                "handleModeControl",
                MOVED_PEER,
                ZMSGProtocol.createModeChange(ConversationMode.VAULT, System.currentTimeMillis() - 10_000L, MOVED_PEER),
            )
            awaitIdle(vm)
            assertEquals("fixture: the contact's switch to Shielded is adopted", ConversationMode.VAULT, phone.mode())
            phone.published.clear()

            vm.sendMessage(MOVED_PEER, MOVED_TEXT)
            awaitIdle(vm)
            val asked = priceQuestion(vm) ?: throw AssertionError("fixture: no price question: ${state(vm)}")
            assertEquals("fixture: not the contact-moved question", PaidAction.PEER_MOVED_TO_SHIELDED, asked.confirmation.action)

            // Another screen switches the chat to Tunnel while the question is open; Pay after the window.
            phone.real.setConversationMode(MOVED_PEER, ConversationMode.TUNNEL)
            now.addAndGet(ChatViewModel.PAID_QUESTION_REPLACE_GUARD_MS + 1)
            vm.confirmPaidAction(asked.questionId)
            awaitIdle(vm)

            assertEquals("fixture: the re-routed Pay paid on-chain", 0, phone.seam.proposalRequests.get())
            assertTrue("fixture: the relays took nothing", phone.published.isNotEmpty())
            assertNull("fixture: a question is still open: ${state(vm)}", priceQuestion(vm))
            assertFalse(
                "the re-routed contact-moved Pay left its message-only terms (${asked.confirmation.totalCost.value} zat) for " +
                    "the contact's next send",
                processWideHolds("acceptedFirstMessages", MOVED_PEER),
            )
        }

    /** [world]'s store with the contact's relay key known. */
    private fun relayKeyKnown(world: ReRoutedFirstMessageChat): ZchatPreferences {
        val inner = world.prefs
        return Proxy.newProxyInstance(
            ZchatPreferences::class.java.classLoader,
            arrayOf(ZchatPreferences::class.java),
        ) { p, method, args ->
            when {
                method.name == "getPeerNostrPubkey" && args?.firstOrNull() == world.peer -> OPEN_RELAY_KEY
                method.name == "toString" -> "RelayKeyKnown"
                method.name == "hashCode" -> System.identityHashCode(p)
                method.name == "equals" -> p === args?.get(0)
                else ->
                    try {
                        method.invoke(inner, *(args ?: emptyArray()))
                    } catch (e: InvocationTargetException) {
                        throw e.targetException
                    }
            }
        } as ZchatPreferences
    }

    private fun clearAcceptedBundles() {
        ChatViewModel::class.java.declaredFields
            .firstOrNull { it.name == "acceptedBundles" }
            ?.apply { isAccessible = true }
            ?.let { (it.get(null) as? MutableMap<*, *>)?.clear() }
    }

    private companion object {
        const val CLOCK_START_MS = 1_000_000L
        const val PEER_SEED = 26_261
        const val FIRST = "synthetic first words to a new contact"
        const val LATER = "synthetic later words in the Shielded chat"
        const val MOVED_PEER = "usynthetic2626movedreroute"
        const val MOVED_TEXT = "synthetic message after the contact's switch"
        val OPEN_RELAY_KEY: String = "2626".padEnd(64, 'a')
        val MOVED_RELAY_KEY: String = "2626".padEnd(64, 'b')
    }
}
