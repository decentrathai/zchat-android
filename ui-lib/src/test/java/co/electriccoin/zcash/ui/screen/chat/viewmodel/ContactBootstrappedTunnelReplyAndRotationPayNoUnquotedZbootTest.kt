package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EKeyPair
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ChatListState
import co.electriccoin.zcash.ui.screen.chat.model.ChatMessage
import co.electriccoin.zcash.ui.screen.chat.model.ChatNoteCopy
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ClaimMarkChat.Companion.relayKey
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ClaimMarkChat.Companion.v3Boot
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.awaitIdle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * ZC-2842 (high, money-path rule 1; Fable design memo ZC-2842 option D, "missing RED") — the two automatic ZBOOT triggers
 * [TunnelWithNoMarkFromAnEarlierBuildPaysNoUnquotedZbootTest] does not reach, in the same 2.13.0 stored state: a Tunnel
 * the contact moved this chat into on 2.13.0 (TUNNEL, not pinned, no moved-by-the-contact mark), our key exchange out,
 * the contact's key and relay key bound, our ZBOOT never delivered (no marker), no question quoted it, the standing
 * consent given, the relays unreachable (no publisher registered). No question priced our ZBOOT, so it goes over the
 * relays or not at all:
 *
 * - r1 the reply to the contact's incoming ZBOOT (routeIncomingBoot's reply, `sendNostrBootHandshake(peer, reply)`);
 * - r2 the on-chain fallback of Rotate key (rotateNostrIdentity: the announce over the relays fails, then
 *   `sendNostrBootHandshake(peer)`) for a ZBOOT that had no delivered marker before;
 * - control rc: an established un-pinned Tunnel whose ZBOOT the relays took earlier (the marker set before the rotation)
 *   keeps the rotation's re-delivery on-chain fallback: one transaction when the relays are unreachable. So the fix keys
 *   on "no marker before this frame", not on the chat being an un-pinned Tunnel. ZC-2861 (owner W-261.3): that re-delivery
 *   is paid against the confirmed Rotate quote (`rotateNostrIdentity(quotedTransactions)`), here a quote of one; a Rotate
 *   with no quote pays nothing ([RotateKeyPaysOnlyWhatItsQuestionPricedTest] n1).
 *
 * Fixtures as [TunnelWithNoMarkFromAnEarlierBuildPaysNoUnquotedZbootTest] and
 * [TunnelTheContactMovedUsIntoPaysNoUnquotedZbootTest]; the store also keeps the rotation index and lists the chat (the
 * rotation's reads). Every address, key and id is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ContactBootstrappedTunnelReplyAndRotationPayNoUnquotedZbootTest {
    private val sendScopes = SendHarnessScopes()
    private val scheduler = TestCoroutineScheduler()

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher(scheduler))
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        NostrChatBridge.unregisterPublisher()
        ClaimMarkChat.clearTunnelQueue()
    }

    @After
    fun tearDown() {
        NostrChatBridge.unregisterPublisher()
        ClaimMarkChat.clearTunnelQueue()
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
    }

    // ---- r1 the reply to the contact's ZBOOT ----

    @Test
    fun `r1 - an un-pinned Tunnel from 2_13_0 with no mark - the contact's ZBOOT comes - our reply - relays unreachable - no ZBOOT paid`() =
        runBlocking {
            val setup = earlierBuildTunnel(seed = 28440)

            val taken = setup.chat.route(setup.vm, v3Boot(setup.contact, setup.contactRelayKey))
            awaitIdle(setup.vm)
            assertTrue("fixture: the contact's verified ZBOOT was taken", taken)
            assertEquals("fixture: the chat stays in Tunnel", ConversationMode.TUNNEL, setup.chat.maps.modes[setup.chat.peer])
            assertFalse("fixture: the ZBOOT wrote no moved-by-the-contact mark", setup.chat.peer in setup.store.moved)
            settle(setup)
            assertEquals(
                "a Tunnel 2.13.0 adopted from the contact (no mark stored) paid ${setup.chat.proposals()} transaction(s) on " +
                    "the reply to the contact's ZBOOT, no question quoted: our ZBOOT went on-chain under the standing consent " +
                    "(ZC-2842 r1)",
                0,
                setup.chat.proposals(),
            )
        }

    // ---- r2 the rotation's on-chain fallback for a ZBOOT that had no marker ----

    @Test
    fun `r2 - an un-pinned Tunnel from 2_13_0 with no mark - Rotate key - relays unreachable - no ZBOOT paid`() =
        runBlocking {
            val setup = earlierBuildTunnel(seed = 28442)

            setup.vm.rotateNostrIdentity()
            awaitIdle(setup.vm)
            assertEquals("fixture: the rotation index went up", 1, setup.store.rotation.get())
            settle(setup)
            assertEquals(
                "a Tunnel 2.13.0 adopted from the contact (no mark stored, our ZBOOT never delivered) paid " +
                    "${setup.chat.proposals()} transaction(s) on Rotate key's on-chain fallback, no question quoted (ZC-2842 r2)",
                0,
                setup.chat.proposals(),
            )
        }

    // ---- control rc: an established Tunnel's rotation re-delivery keeps its on-chain fallback ----

    @Test
    fun `control rc - an established un-pinned Tunnel - Rotate key confirmed for one - relays unreachable - pays once`() =
        runBlocking {
            val setup = earlierBuildTunnel(seed = 28444)
            // Earlier: the relays took our ZBOOT (free), so its delivered marker stands before the rotation.
            setup.chat.relays(acks = 1)
            setup.vm.ensureNostrBootstrapSent(setup.chat.peer)
            awaitIdle(setup.vm)
            val delivered = setup.chat.maps.sentNostrBoot[setup.chat.peer]
            assertNotNull("fixture: the relays took our ZBOOT earlier (delivered marker set)", delivered)
            assertEquals("fixture: the earlier relay delivery paid nothing", 0, setup.chat.proposals())
            NostrChatBridge.unregisterPublisher()

            // ZC-2861 (W-261.3): the Rotate confirmation priced one on-chain re-sync and the user confirmed it.
            val quoted =
                runCatching { ChatViewModel::class.java.getMethod("rotateNostrIdentity", Integer.TYPE) }
                    .getOrElse { throw AssertionError("ChatViewModel has no rotateNostrIdentity(quotedTransactions: Int) (ZC-2861)") }
            try {
                quoted.invoke(setup.vm, 1)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
            awaitIdle(setup.vm)
            assertEquals("fixture: the rotation index went up", 1, setup.store.rotation.get())
            settle(setup)
            assertEquals(
                "an established Tunnel's rotation re-delivery the Rotate quote priced keeps its on-chain fallback with the " +
                    "relays unreachable, paid " +
                    setup.chat.proposals(),
                1,
                setup.chat.proposals(),
            )
        }

    // ---- fixture ----

    /**
     * [ClaimMarkChat]'s store with the user's pin, the contact's mode-change guard, the moved-by-the-contact mark, the
     * rotation index and the chat list the rotation walks.
     */
    private class MarkStore(
        val chat: ClaimMarkChat,
    ) {
        val explicit: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val moved: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val rotation = AtomicInteger(0)

        val proxy: ZchatPreferences =
            Proxy.newProxyInstance(ZchatPreferences::class.java.classLoader, arrayOf(ZchatPreferences::class.java)) { p, method, args ->
                val a = args ?: emptyArray()
                when (method.name) {
                    "hashCode" -> System.identityHashCode(p)
                    "equals" -> p === a.getOrNull(0)
                    "toString" -> "MarkStore"
                    "isConversationModeExplicit" -> a[0] in explicit
                    "setConversationModeExplicit" -> {
                        explicit += a[0] as String
                        typed(method)
                    }
                    "clearConversationModeExplicit" -> {
                        explicit -= a[0] as String
                        typed(method)
                    }
                    "advancePeerModeChangeSince" -> true
                    "getModeSwitchRecord" -> ZchatPreferences.ModeSwitchRecord(0L, a[0] in moved)
                    "setModeMovedToPaidByPeer" -> {
                        if (a[1] as Boolean) moved += a[0] as String else moved -= a[0] as String
                        typed(method)
                    }
                    "getNostrRotationIndex" -> rotation.get()
                    "setNostrRotationIndex" -> {
                        rotation.set(a[0] as Int)
                        typed(method)
                    }
                    "getAllPeerToConvIdMappings" -> mapOf(chat.peer to HandshakeHarness.CONV_ID)
                    else ->
                        try {
                            method.invoke(chat.store, *a)
                        } catch (e: InvocationTargetException) {
                            throw e.targetException
                        }
                }
            } as ZchatPreferences

        private fun typed(method: Method): Any? = if (method.returnType == java.lang.Boolean.TYPE) true else null
    }

    private class Setup(
        val chat: ClaimMarkChat,
        val store: MarkStore,
        val heights: HeightFeed,
        val vm: ChatViewModel,
        val contact: E2EKeyPair,
        val contactRelayKey: String,
    )

    /**
     * The stored state a 2.13.0 phone leaves for a Tunnel the contact moved this chat into: this phone started the chat
     * with [ClaimMarkChat.peer], Tunnel, not pinned, no moved-by-the-contact mark, our key exchange out (`isOwnBootSent`),
     * the contact's key and relay key bound, our ZBOOT never delivered, no ZBOOT allowance, the standing consent given,
     * the relays unreachable (no publisher registered).
     */
    private suspend fun earlierBuildTunnel(seed: Int): Setup {
        val chat = ClaimMarkChat(SyntheticUnifiedAddress.mainnet(seed = seed), firstContact = false)
        val store = MarkStore(chat)
        val contact = E2EEncryption.generateKeyPair()
        val contactRelayKey = relayKey(seed % 97)
        chat.maps.modes[chat.peer] = ConversationMode.TUNNEL
        chat.prefs.ownBootSent = true
        chat.prefs.e2ePeerKey[chat.peer] = contact.publicKey
        chat.maps.nostr[chat.peer] = contactRelayKey
        val heights = HeightFeed()
        val vm = screen(store, chat.seam, heights)

        assertTrue("fixture: the standing consent is given", chat.prefs.consent)
        assertFalse("fixture: the chat is not pinned", chat.peer in store.explicit)
        assertFalse("fixture: no moved-by-the-contact mark is stored", chat.peer in store.moved)
        assertNull("fixture: our ZBOOT was never delivered", chat.maps.sentNostrBoot[chat.peer])
        assertFalse("fixture: no question quoted our ZBOOT", chat.peer in chat.maps.zbootQuoted)
        assertNull("fixture: we answered no key exchange of the contact's", chat.prefs.sentKexAck[chat.peer])
        assertEquals("fixture: nothing paid yet", 0, chat.proposals())
        return Setup(chat, store, heights, vm, contact, contactRelayKey)
    }

    /**
     * Three blocks land (a ZBOOT waiting for a block goes on), without the block-tick ZBOOT flush (that trigger is
     * [TunnelWithNoMarkFromAnEarlierBuildPaysNoUnquotedZbootTest]'s 1a), then up to [SETTLE_MS] for a payment.
     */
    private suspend fun settle(setup: Setup) {
        repeat(3) {
            setup.heights.advance()
            awaitIdle(setup.vm)
        }
        withTimeoutOrNull(SETTLE_MS) { while (setup.chat.proposals() < 1) delay(POLL_MS) }
        awaitIdle(setup.vm)
    }

    /** A screen over [store] and [seam] with the ZBOOT paths' fields wired (as ClaimMarkChat.viewModel). */
    private suspend fun screen(
        store: MarkStore,
        seam: HandshakeSeam,
        heights: HeightFeed,
    ): ChatViewModel {
        val vm = HandshakeHarness.chatViewModelWith(store.proxy, seam, heights)
        AutoSpendVm.wireBootstrapFields(vm)
        AutoSpendVm.setField(vm, "noteCopy", EnglishCopy)
        AutoSpendVm.setField(vm, "pendingMessages", MutableStateFlow(emptyList<ChatMessage>()))
        AutoSpendVm.setField(vm, "messageProcessors", ConcurrentHashMap<String, Any>())
        AutoSpendVm.setField(vm, "decryptedTextCache", ConcurrentHashMap<String, String>())
        AutoSpendVm.setField(vm, "messageQueue", mutableListOf<Any?>())
        AutoSpendVm.setField(vm, "_chatListState", MutableStateFlow<ChatListState>(ChatListState.Loading))
        AutoSpendVm.setField(vm, "_showCostDisclaimer", MutableStateFlow(false))
        AutoSpendVm.setField(vm, "_blockHeight", MutableStateFlow<Long?>(null))
        AutoSpendVm.setField(vm, "replyRefSentinel", '\u0001')
        AutoSpendVm.setField(vm, "replyRefPrefix", "\u0001RPL:")
        AutoSpendVm.setField(vm, "replyPreviewSep", '\u001f')
        return vm
    }

    private companion object {
        const val SETTLE_MS = 2_000L
        const val POLL_MS = 10L

        val EnglishCopy =
            ChatNoteCopy { id, args ->
                val text = ChatResourceText.english(id)
                if (args.isEmpty()) text else String.format(text, *args)
            }
    }
}
