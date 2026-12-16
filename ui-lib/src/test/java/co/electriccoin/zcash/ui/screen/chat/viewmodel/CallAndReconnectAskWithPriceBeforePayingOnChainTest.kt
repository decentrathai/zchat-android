package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EKeyPair
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ChatListState
import co.electriccoin.zcash.ui.screen.chat.model.ChatMessage
import co.electriccoin.zcash.ui.screen.chat.model.ChatNoteCopy
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ClaimMarkChat.Companion.relayKey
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
 * ZC-2873 (high, money-path rule 1; owner W-262 "Ask with price each time", the same rule as Rotate, W-261.3) — a Call tap
 * (AndroidChat startCall → ensureNostrBootstrapSent(force = true) → sendNostrBootHandshakeOnTap) or a Reconnect tap
 * (reSendOurIdentity) that would pay our ZBOOT or key exchange on-chain pays it silently under the standing consent
 * (automaticHandshakeSpendAllowed: `underConsent && !asksUnderConsent` returns true). The rule: when such a tap would pay
 * on-chain, a priced question (Pay / Not now, its count and price: SendMessageState.NeedsPaidActionConfirmation) comes
 * first, even with the standing consent on; nothing is paid before Pay, Pay pays exactly the count it quoted, Not now pays
 * nothing. Free relay delivery needs no question.
 *
 * The state: the Tunnel of [ContactBootstrappedTunnelReplyAndRotationPayNoUnquotedZbootTest]'s earlierBuildTunnel (our key
 * exchange out, the contact's key and relay key bound, our ZBOOT never delivered, no allowance, the standing consent given),
 * the relays unreachable (no publisher), so the tap's delivery can only go on-chain.
 *
 * - c1 / k1 the Call / Reconnect tap: a priced question is open and nothing is paid;
 * - c2 / k2 then Pay: exactly the quoted count is paid;
 * - c3 / k3 then Not now: nothing is paid.
 *
 * At 5fb1e11b7 each tap pays one transaction with no question (c1, k1, and c2/k2/c3/k3 at the "question open" step).
 * Every address, key and id is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CallAndReconnectAskWithPriceBeforePayingOnChainTest {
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

    // ---- Call ----

    @Test
    fun `c1 - Call tap - standing consent - relays unreachable - a priced question first and nothing paid`() =
        runBlocking {
            val setup = tunnelWithOurZbootUndelivered(seed = 28730)
            callTap(setup)
            questionFirst(setup, "Call")
            Unit
        }

    @Test
    fun `c2 - Call tap - Pay - exactly the quoted count is paid`() =
        runBlocking {
            val setup = tunnelWithOurZbootUndelivered(seed = 28732)
            callTap(setup)
            val quoted = questionFirst(setup, "Call")
            setup.vm.confirmPaidAction()
            awaitIdle(setup.vm)
            settle(setup)
            assertEquals("Pay on the Call tap's question of $quoted paid ${setup.chat.proposals()}", quoted, setup.chat.proposals())
        }

    @Test
    fun `c3 - Call tap - Not now - nothing paid`() =
        runBlocking {
            val setup = tunnelWithOurZbootUndelivered(seed = 28734)
            callTap(setup)
            questionFirst(setup, "Call")
            setup.vm.dismissPaidAction()
            awaitIdle(setup.vm)
            settle(setup)
            assertEquals("Not now on the Call tap's question paid ${setup.chat.proposals()}", 0, setup.chat.proposals())
        }

    // ---- Reconnect ----

    @Test
    fun `k1 - Reconnect tap - standing consent - relays unreachable - a priced question first and nothing paid`() =
        runBlocking {
            val setup = tunnelWithOurZbootUndelivered(seed = 28736)
            reconnectTap(setup)
            questionFirst(setup, "Reconnect")
            Unit
        }

    @Test
    fun `k2 - Reconnect tap - Pay - exactly the quoted count is paid`() =
        runBlocking {
            val setup = tunnelWithOurZbootUndelivered(seed = 28738)
            reconnectTap(setup)
            val quoted = questionFirst(setup, "Reconnect")
            setup.vm.confirmPaidAction()
            awaitIdle(setup.vm)
            settle(setup)
            assertEquals(
                "Pay on the Reconnect tap's question of $quoted paid ${setup.chat.proposals()}",
                quoted,
                setup.chat.proposals(),
            )
        }

    @Test
    fun `k3 - Reconnect tap - Not now - nothing paid`() =
        runBlocking {
            val setup = tunnelWithOurZbootUndelivered(seed = 28740)
            reconnectTap(setup)
            questionFirst(setup, "Reconnect")
            setup.vm.dismissPaidAction()
            awaitIdle(setup.vm)
            settle(setup)
            assertEquals("Not now on the Reconnect tap's question paid ${setup.chat.proposals()}", 0, setup.chat.proposals())
        }

    // ---- steps ----

    private suspend fun callTap(setup: Setup) {
        setup.vm.ensureNostrBootstrapSent(setup.chat.peer, force = true)
        awaitIdle(setup.vm)
    }

    private suspend fun reconnectTap(setup: Setup) {
        setup.vm.reSendOurIdentity(setup.chat.peer)
        awaitIdle(setup.vm)
    }

    /** After [tap]: nothing paid, a priced question open; returns its on-chain count (at least one). */
    private suspend fun questionFirst(
        setup: Setup,
        tap: String,
    ): Int {
        settle(setup)
        val paid = setup.chat.proposals()
        val state = setup.vm.sendMessageState.value
        assertEquals(
            "the $tap tap paid $paid on-chain transaction(s) under the standing consent before any priced question " +
                "(state $state) (ZC-2873, W-262)",
            0,
            paid,
        )
        val question = (state as? SendMessageState.NeedsPaidActionConfirmation)?.confirmation
        assertNotNull("the $tap tap that can only pay on-chain opened no priced question (state $state) (ZC-2873)", question)
        assertTrue("the $tap question names no on-chain count: $question", question!!.onChainMessages >= 1)
        assertTrue("the $tap question names no price: $question", question.totalCost.value > 0L)
        return question.onChainMessages
    }

    // ---- fixture ----

    /** [ClaimMarkChat]'s store with the pin, the mode-change guard, the moved mark, the rotation index and the chat list. */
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
     * The Tunnel of earlierBuildTunnel: Tunnel, not pinned, our key exchange out, the contact's key and relay key bound, our
     * ZBOOT never delivered, no ZBOOT allowance, the standing consent given, the relays unreachable (no publisher).
     */
    private suspend fun tunnelWithOurZbootUndelivered(seed: Int): Setup {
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
        assertNull("fixture: our ZBOOT was never delivered", chat.maps.sentNostrBoot[chat.peer])
        assertFalse("fixture: no question quoted our ZBOOT", chat.peer in chat.maps.zbootQuoted)
        assertEquals("fixture: nothing paid yet", 0, chat.proposals())
        return Setup(chat, store, heights, vm, contact, contactRelayKey)
    }

    /** Three blocks land (a ZBOOT waiting for a block goes on), then up to [SETTLE_MS] for a payment. */
    private suspend fun settle(setup: Setup) {
        repeat(3) {
            setup.heights.advance()
            awaitIdle(setup.vm)
        }
        withTimeoutOrNull(SETTLE_MS) { while (setup.chat.proposals() < 2) delay(POLL_MS) }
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
        // The question opens on the send state (SendMessageState.NeedsPaidActionConfirmation).
        val sendState = MutableStateFlow<SendMessageState>(SendMessageState.Idle)
        AutoSpendVm.setField(vm, "_sendMessageState", sendState)
        AutoSpendVm.setField(vm, "sendMessageState", sendState)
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
