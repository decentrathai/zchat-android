package co.electriccoin.zcash.ui.screen.chat.viewmodel

import cash.z.ecc.android.sdk.model.WalletBalance
import cash.z.ecc.android.sdk.model.Zatoshi
import co.electriccoin.zcash.ui.common.usecase.Zc101FakeAccountDataSource
import co.electriccoin.zcash.ui.common.usecase.syntheticZashiAccount
import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ChatListState
import co.electriccoin.zcash.ui.screen.chat.model.ChatMessage
import co.electriccoin.zcash.ui.screen.chat.model.ChatNoteCopy
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.OpenChatTunnelOffer
import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ClaimMarkChat.Companion.kexFrom
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ClaimMarkChat.Companion.relayKey
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ClaimMarkChat.Companion.v3Boot
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.awaitIdle
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.handleKexMemo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap

/**
 * ZC-2821 (high, money-path rule 1; Fable review of c47232862, findings 1 and 2) — the same unquoted 17,000 zat as
 * ZC-2814, from two more doors.
 *
 * 1. The Open-chat Tunnel offer. An Open chat receives a paid key exchange; the user taps "Accept and pay" on the offer
 *    ("costs about X ZEC once"). The chat becomes Tunnel AND pinned (setConversationModeExplicit) and the one quoted
 *    answer (KEXACK) is paid. Our relay identity was never delivered there. ZC-2814's rule reads a pinned mode as priced,
 *    so the reply to the contact's ZBOOT, a block's ZBOOT retry and a chat open send our ZBOOT under the standing
 *    consent: with no relay taking it, on-chain, beyond the offer's quote.
 * 2. The key-decision resume. In an accepted first-contact Tunnel chat whose ZBOOT is still due (no relay took the reply),
 *    a key-changed flag comes down ("Not their key" or the flag cleared at a ZBOOT) and resumeAfterKeyDecision sends our
 *    ZBOOT under the standing consent, bypassing the relay-only rule: on-chain, unquoted.
 * 3. (lower grade) Re-picking Tunnel in the picker in that chat pins the mode with no question (same mode, nothing to
 *    price) and so switches the relay-only rule off for it.
 *
 * Wanted: each pays exactly the handshake its question quoted (one: the KEXACK). With a relay that takes it, our ZBOOT
 * goes free (control). The store is [ClaimMarkChat]'s, with the user's pin and the offer record kept here (the fixture
 * answers the pin as never set). Every address, key and id is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TunnelOfferAcceptAndKeyDecisionPayNoUnquotedZbootTest {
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

    // ---- 1. The Open-chat Tunnel offer ----

    @Test
    fun `Tunnel offer Accept - relays unreachable - pays its one quoted answer and no on-chain ZBOOT`() =
        runBlocking {
            val chat = offerAcceptedThenSetupRuns(seed = 28210, acks = null)
            assertEquals(
                "the Tunnel offer quoted 1 transaction (the KEXACK) and the chat paid ${chat.chat.proposals()}: our ZBOOT went " +
                    "on-chain unquoted because the offer's pin reads as a price (ZC-2821)",
                1,
                chat.chat.proposals(),
            )
        }

    @Test
    fun `Tunnel offer Accept - no relay takes the ZBOOT - pays its one quoted answer and nothing else`() =
        runBlocking {
            val chat = offerAcceptedThenSetupRuns(seed = 28212, acks = 0)
            assertEquals(
                "the Tunnel offer quoted 1 transaction (the KEXACK) and the chat paid ${chat.chat.proposals()}: a 0-ack relay " +
                    "ZBOOT fell back on-chain unquoted (ZC-2821)",
                1,
                chat.chat.proposals(),
            )
        }

    @Test
    fun `control - Tunnel offer Accept - a relay takes the ZBOOT - it goes free and the answer is the only payment`() =
        runBlocking {
            val chat = offerAcceptedThenSetupRuns(seed = 28214, acks = 1)
            assertEquals("a relay took our ZBOOT and something more was paid", 1, chat.chat.proposals())
            assertTrue(
                "our ZBOOT was not published to the contact's relay key: ${chat.chat.publishes.size} publishes",
                chat.chat.publishes.any { it.startsWith(chat.contactRelayKey) },
            )
        }

    // ---- 2. The key-decision resume ----

    @Test
    fun `key decision resumed in an accepted first-contact Tunnel chat - no relay ready - no unquoted on-chain ZBOOT`() =
        runBlocking {
            val chat = acceptedTunnelFirstContact(seed = 28216, acks = null)
            assertEquals("fixture: ZC-2814 holds, Accept paid only its answer", 1, chat.chat.proposals())
            // The key-changed flag came down ("Not their key", or cleared at a ZBOOT): what waited for it resumes.
            resumeAfterKeyDecision(chat.vm, chat.chat.peer)
            awaitIdle(chat.vm)
            assertEquals(
                "Accept quoted 1 transaction and after the key decision the chat paid ${chat.chat.proposals()}: " +
                    "resumeAfterKeyDecision sent our ZBOOT on-chain under the standing consent (ZC-2821)",
                1,
                chat.chat.proposals(),
            )
        }

    // ---- 3. The picker re-pick (lower grade) ----

    @Test
    fun `re-picking Tunnel in an accepted first-contact Tunnel chat - no relay - a block retry and a chat open pay nothing`() =
        runBlocking {
            val chat = acceptedTunnelFirstContact(seed = 28218, acks = null)
            assertEquals("fixture: ZC-2814 holds, Accept paid only its answer", 1, chat.chat.proposals())
            chat.vm.changeConversationMode(chat.chat.peer, ConversationMode.TUNNEL)
            awaitIdle(chat.vm)
            assertTrue("fixture: the re-pick pinned the mode", chat.store.explicit.contains(chat.chat.peer))
            assertEquals("fixture: the re-pick of the same mode paid nothing", 1, chat.chat.proposals())
            blockRetriesAndChatOpen(chat)
            assertEquals(
                "Accept quoted 1 transaction and after a free re-pick of Tunnel the chat paid ${chat.chat.proposals()}: the pin " +
                    "switched the relay-only rule off and our ZBOOT went on-chain unquoted (ZC-2821)",
                1,
                chat.chat.proposals(),
            )
        }

    // ---- fixture ----

    /** [ClaimMarkChat]'s store with the user's pin and the Open-chat offer record answered here. */
    private class PinStore(
        val chat: ClaimMarkChat,
    ) {
        val explicit: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val offer = ConcurrentHashMap<String, String>()

        val proxy: ZchatPreferences =
            Proxy.newProxyInstance(ZchatPreferences::class.java.classLoader, arrayOf(ZchatPreferences::class.java)) { p, method, args ->
                val a = args ?: emptyArray()
                when (method.name) {
                    "hashCode" -> System.identityHashCode(p)
                    "equals" -> p === a.getOrNull(0)
                    "toString" -> "PinStore"
                    "isConversationModeExplicit" -> a[0] in explicit
                    "setConversationModeExplicit" -> {
                        explicit += a[0] as String
                        typed(method)
                    }
                    "clearConversationModeExplicit" -> {
                        explicit -= a[0] as String
                        typed(method)
                    }
                    "getOpenChatKexOffer" -> offer[a[0] as String]
                    "setOpenChatKexOffer" -> {
                        val value = a[1] as String?
                        if (value == null) offer.remove(a[0] as String) else offer[a[0] as String] = value
                        typed(method)
                    }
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
        val store: PinStore,
        val vm: ChatViewModel,
        val contactRelayKey: String,
    )

    /** A screen over [store] with a wallet that can pay a handshake (the offer's Accept reads it first). */
    private suspend fun screen(store: PinStore): ChatViewModel {
        val funded =
            Zc101FakeAccountDataSource(
                syntheticZashiAccount().let {
                    it.copy(unified = it.unified.copy(ironwood = WalletBalance(Zatoshi(1_000_000L), Zatoshi(0), Zatoshi(0))))
                },
            )
        val vm = HandshakeHarness.chatViewModelWith(store.proxy, store.chat.seam, accountSource = funded)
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

    /**
     * Case 1: an Open chat holds the contact's paid key exchange and offers it as a Tunnel chat; Accept is tapped (Tunnel,
     * pinned, the answer paid); then the contact's ZBOOT comes, a few blocks pass and the chat is opened. [acks] null: no
     * relay publisher (unreachable); else relays acknowledging [acks].
     */
    private suspend fun offerAcceptedThenSetupRuns(
        seed: Int,
        acks: Int?,
    ): Setup {
        val chat = ClaimMarkChat(SyntheticUnifiedAddress.mainnet(seed = seed), firstContact = true)
        if (acks != null) chat.relays(acks)
        val store = PinStore(chat)
        chat.maps.modes[chat.peer] = ConversationMode.OPEN
        val vm = screen(store)
        val contact = E2EEncryption.generateKeyPair()
        val contactRelayKey = relayKey(seed % 97)

        handleKexMemo(vm, kexFrom(chat.peer, contact, "ZC2821K${seed % 10}"), "synthetic-zc2821-kex-$seed")
        awaitIdle(vm)
        assertEquals("fixture: the key exchange waits in the Open chat", contact.publicKey, chat.prefs.awaitingAccept[chat.peer])
        assertEquals("fixture: the chat is Open", ConversationMode.OPEN, chat.maps.modes[chat.peer])
        val stage = vm.openChatTunnelOffer(chat.peer)
        assertEquals("fixture: the held key exchange is offered as Tunnel", OpenChatTunnelOffer.Stage.OFFERED, stage)
        assertEquals("fixture: nothing paid before Accept", 0, chat.proposals())

        vm.acceptOpenChatTunnelOffer(chat.peer)
        awaitIdle(vm)
        assertEquals("fixture: the offer's Accept paid its quoted answer (KEXACK)", 1, chat.proposals())
        assertEquals("fixture: the chat is Tunnel after Accept", ConversationMode.TUNNEL, chat.maps.modes[chat.peer])
        assertTrue("fixture: the offer's Accept pinned the mode", chat.peer in store.explicit)

        // The contact, answered, sends its relay identity; we reply with ours. Then blocks pass and the chat is opened.
        chat.route(vm, v3Boot(contact, contactRelayKey))
        awaitIdle(vm)
        assertEquals("fixture: the contact's relay key is bound", contactRelayKey, chat.maps.nostr[chat.peer])
        val setup = Setup(chat, store, vm, contactRelayKey)
        blockRetriesAndChatOpen(setup)
        return setup
    }

    /** Cases 2 and 3: ZC-2814's fixture, a Tunnel first contact accepted from its banner and adopted by the contact's ZBOOT. */
    private suspend fun acceptedTunnelFirstContact(
        seed: Int,
        acks: Int?,
    ): Setup {
        val chat = ClaimMarkChat(SyntheticUnifiedAddress.mainnet(seed = seed), firstContact = true)
        if (acks != null) chat.relays(acks)
        val store = PinStore(chat)
        val vm = screen(store)
        val contact = E2EEncryption.generateKeyPair()
        val contactRelayKey = relayKey(seed % 97)

        handleKexMemo(vm, kexFrom(chat.peer, contact, "ZC2821F${seed % 10}"), "synthetic-zc2821-kex-$seed")
        awaitIdle(vm)
        assertEquals("fixture: the key waits for Accept", contact.publicKey, chat.prefs.awaitingAccept[chat.peer])
        val boot = v3Boot(contact, contactRelayKey)
        chat.route(vm, boot)
        awaitIdle(vm)
        vm.acceptInboundKexRequest(chat.peer)
        awaitIdle(vm)
        assertEquals("fixture: Accept paid its quoted answer (KEXACK)", 1, chat.proposals())
        chat.route(vm, boot)
        awaitIdle(vm)
        assertEquals("fixture: the chat adopted Tunnel", ConversationMode.TUNNEL, chat.maps.modes[chat.peer])
        assertTrue("fixture: the adoption is not the user's pick", chat.peer !in store.explicit)
        return Setup(chat, store, vm, contactRelayKey)
    }

    /** The block-tick ZBOOT flush (retryPendingTunnelZboots) for three blocks, then the chat-open bootstrap. */
    private suspend fun blockRetriesAndChatOpen(setup: Setup) {
        val method =
            ChatViewModel::class.java.declaredMethods.first { it.name == "retryPendingTunnelZboots" && it.parameterCount == 1 }
        method.isAccessible = true
        for (height in HandshakeHarness.START_HEIGHT + 1..HandshakeHarness.START_HEIGHT + 3) {
            try {
                method.invoke(setup.vm, height)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
            awaitIdle(setup.vm)
        }
        setup.vm.ensureNostrBootstrapSent(setup.chat.peer)
        awaitIdle(setup.vm)
    }

    private fun resumeAfterKeyDecision(
        vm: ChatViewModel,
        peer: String,
    ) {
        val method =
            ChatViewModel::class.java.declaredMethods.first {
                it.name == "resumeAfterKeyDecision" && it.parameterCount == 2 && it.parameterTypes[0] == String::class.java
            }
        method.isAccessible = true
        try {
            method.invoke(vm, peer, true)
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    private companion object {
        val EnglishCopy =
            ChatNoteCopy { id, args ->
                val text = ChatResourceText.english(id)
                if (args.isEmpty()) text else String.format(text, *args)
            }
    }
}
