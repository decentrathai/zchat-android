package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.usecase.GetDefaultUnifiedAddressUseCase
import co.electriccoin.zcash.ui.common.usecase.syntheticZashiAccount
import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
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
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicInteger

/**
 * ZC-2374 (medium; Fable re-review of 6df26db8d). W-205/W-212: after a Cancel on the first-contact question, no automatic
 * key exchange is paid for the chat until the user's own send or Pay ends the hold. At 6df26db8d three paths no user tap
 * started end it, after which the automatic KEX may pay under the standing consent although the user cancelled:
 * - (a) `flushTunnelPendingPayloads` (the contact's relay key arrives, or a restored queue is flushed): it publishes the
 *   queued payloads through `publishNostrAndRenderLocal`, which ends the hold as if the user had just sent them;
 * - (b) a block resuming an Accept that waited for the funds (`resumeAcceptsWaitingForFunds` -> `acceptInboundKexRequest`);
 * - (c) "Allow handshake transactions" answering the Accepts that waited for it (`grantHandshakeSpendConsent` ->
 *   `acceptInboundKexRequest`).
 * Each case asserts the stored hold (seam 10) stands after that path ran. The queued payload of (a) and the waiting
 * Accepts of (b) and (c) are put where an earlier tap left them (the stored tunnel-wait row; the stored Accept wait; the
 * process-wide Accepts awaiting the consent), so no user tap of this test touches the hold. Over [BundleChat]. Synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OnlyTheUsersOwnActsEndAFirstContactHoldTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        BundleChat.resetProcess()
        forgetProcessState()
    }

    @After
    fun tearDown() {
        NostrChatBridge.unregisterPublisher()
        sendScopes.close()
        Dispatchers.resetMain()
        BundleChat.resetProcess()
        forgetProcessState()
    }

    @Test
    fun `(a) a flush of the queued Tunnel payloads when the relay key is known does not end the hold`() =
        runBlocking {
            val world = BundleChat(PEER_FLUSH)
            val vm = cancelled(world)
            // A Tunnel payload an earlier tap queued (its tunnel-wait row on disk), the chat in Tunnel, the relay key known.
            val published = AtomicInteger(0)
            world.chat.prefs.commitPendingMessage(
                ZchatPreferences.PendingMessageData(
                    id = "tunnel-wait-${System.nanoTime()}",
                    text = "synthetic queued words for the relays",
                    timestampMillis = System.currentTimeMillis(),
                    peerAddress = PEER_FLUSH,
                ),
            )
            world.chat.fixture.mode = ConversationMode.TUNNEL
            world.store.peerRelayKey = BundleChat.PEER_RELAY_KEY
            NostrChatBridge.registerPublisher { _, _ ->
                published.incrementAndGet()
                NostrChatBridge.PublishResult(1, "synthetic-zc2374-flush")
            }

            PaymentHarness.loadPendingMessagesFromPrefs(vm)
            HandshakeHarness.awaitIdle(vm)
            world.settled()

            assertTrue(
                "fixture: the queued payload was not flushed over the relays",
                PaymentHarness.eventually(FundsConfirmingChat.QUIET_MS) { published.get() > 0 },
            )
            assertEquals(
                "the flush of the queued Tunnel payloads (no user tap) ended the stored first-contact hold",
                true,
                world.store.declinedFirstContacts[PEER_FLUSH],
            )
        }

    @Test
    fun `(b) a block resuming an Accept that waited for the funds does not end the hold`() =
        runBlocking {
            val world = BundleChat(PEER_BLOCK)
            val vm = cancelled(world)
            // The contact's request waits for an answer, and an earlier Accept tap of this account waits for the funds.
            world.store.answers["getInboundKexAwaitingAccept"] = { args -> REQUEST_KEY.takeIf { args[0] == PEER_BLOCK } }
            val account = GetDefaultUnifiedAddressUseCase.accountKeyOf(syntheticZashiAccount())
            val until = System.currentTimeMillis() + WAIT_AHEAD_MS
            world.store.paidRecords[ACCEPT_FUNDS_WAIT_SLOT] = listOf(PEER_BLOCK, REQUEST_KEY, until.toString(), account).joinToString("|")
            val awaitingReads = world.store.called("getInboundKexAwaitingAccept").size

            world.block(vm)
            HandshakeHarness.awaitIdle(vm)
            world.settled()

            assertTrue(
                "fixture: the block did not resume the waiting Accept",
                world.store.called("getInboundKexAwaitingAccept").size > awaitingReads + 1,
            )
            assertEquals(
                "a block resuming a waiting Accept (no user tap) ended the stored first-contact hold",
                true,
                world.store.declinedFirstContacts[PEER_BLOCK],
            )
        }

    @Test
    fun `(c) Allow answering the Accepts that waited for the consent does not end the hold`() =
        runBlocking {
            val world = BundleChat(PEER_ALLOW)
            val vm = cancelled(world)
            world.store.answers["getInboundKexAwaitingAccept"] = { args -> REQUEST_KEY.takeIf { args[0] == PEER_ALLOW } }
            // An earlier Accept of the contact's request whose answer waited for the standing consent (ZC-1047).
            @Suppress("UNCHECKED_CAST")
            val awaiting = staticField("acceptsAwaitingConsent") as java.util.WeakHashMap<ZchatPreferences, HashMap<String, String>>
            synchronized(awaiting) { awaiting.getOrPut(world.store.proxy) { HashMap() }[PEER_ALLOW] = REQUEST_KEY }
            val awaitingReads = world.store.called("getInboundKexAwaitingAccept").size

            vm.grantHandshakeSpendConsent()
            HandshakeHarness.awaitIdle(vm)
            world.settled()

            assertTrue(
                "fixture: Allow did not run the Accept that waited for it",
                world.store.called("getInboundKexAwaitingAccept").size > awaitingReads,
            )
            assertEquals(
                "Allow resuming an Accept (no tap on this chat's question) ended the stored first-contact hold",
                true,
                world.store.declinedFirstContacts[PEER_ALLOW],
            )
        }

    /** The first message typed, its first-contact question Cancelled: the hold on (in this process and stored). */
    private suspend fun cancelled(world: BundleChat): ChatViewModel {
        val vm = world.screen()
        world.type(vm)
        assertEquals("fixture: not the first-contact question", BundleSeams.PAID_ACTION, world.questionAction(vm))
        vm.dismissPaidAction()
        HandshakeHarness.awaitIdle(vm)
        world.settled()
        assertEquals("fixture: the Cancel built a payment", 0, world.funds.proposed.size)
        assertEquals("fixture: the Cancel stored no hold (seam 10)", true, world.store.declinedFirstContacts[world.peer])
        return vm
    }

    private companion object {
        val PEER_FLUSH = SyntheticUnifiedAddress.mainnet(seed = 237401)
        val PEER_BLOCK = SyntheticUnifiedAddress.mainnet(seed = 237402)
        val PEER_ALLOW = SyntheticUnifiedAddress.mainnet(seed = 237403)
        val REQUEST_KEY = "ef".repeat(32)
        const val ACCEPT_FUNDS_WAIT_SLOT = "ACCEPT_FUNDS_WAIT"
        const val WAIT_AHEAD_MS = 600_000L

        fun staticField(name: String): Any? =
            ChatViewModel::class.java.declaredFields
                .first { it.name == name && Modifier.isStatic(it.modifiers) }
                .apply { isAccessible = true }
                .get(null)

        /** Empties the process-wide declined first contacts, Accept waits, Accepts awaiting the consent and Tunnel queue. */
        fun forgetProcessState() {
            ChatViewModel::class.java.declaredFields
                .filter {
                    Modifier.isStatic(it.modifiers) &&
                        (
                            it.name.contains("declin", ignoreCase = true) ||
                                it.name == "acceptsWaitingForFunds" ||
                                it.name == "acceptsAwaitingConsent" ||
                                it.name == "tunnelPendingPayloads"
                        )
                }.forEach { field ->
                    field.isAccessible = true
                    val holder = field.get(null)
                    if (holder is java.util.WeakHashMap<*, *>) synchronized(holder) { holder.clear() }
                    (holder as? MutableCollection<*>)?.clear()
                    (holder as? MutableMap<*, *>)?.clear()
                }
        }
    }
}
