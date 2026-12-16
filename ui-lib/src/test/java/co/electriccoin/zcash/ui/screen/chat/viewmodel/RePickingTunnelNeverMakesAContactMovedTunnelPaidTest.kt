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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap

/**
 * ZC-2856 (high, money-path rule 1; Fable review of acceptquote c44b1e51b, finding 2) — option D (ZC-2842) treats an
 * un-pinned Tunnel that holds the contact's relay key as one the contact moved us into ([contactBootstrappedTunnel]):
 * its automatic ZBOOT goes over the relays or not at all unless a question quoted it. Re-picking Tunnel in the mode
 * picker (switchConversationMode → changeConversationMode, which pins even the current mode) shows no question and
 * prices nothing, yet the pin makes the chat look user-picked: the next automatic trigger pays our ZBOOT on-chain under
 * the standing consent, no question quoted.
 *
 * Stored state (2.13.0 leaves it so, ZC-2842): Tunnel, not pinned, no moved-by-the-contact mark, the contact's key and
 * relay key bound, our key exchange out, our ZBOOT never delivered, no question quoted it, the standing consent given,
 * the relays reachable but taking nothing (0 acks).
 *
 * - 1 (RED) the user applies Tunnel again in the mode picker; then three block ticks, a chat open and three more: 0
 *   on-chain.
 * - control: picking Tunnel from another mode (Shielded → Tunnel, the contact's relay key not yet held) goes through the
 *   switch question, as today; nothing is changed or paid before the answer.
 * - 2 (ZC-2859 / ZC-2841) the contact's ZBOOT moves an un-pinned Shielded chat into Tunnel while the store refuses the
 *   moved-by-the-contact mark (the write does not take); its reply, three blocks and a chat open pay nothing unquoted.
 *   Expected to pass at c44b1e51b (option D covers it by construction); here so it is pinned.
 * - 3 (RED, Fable design memo ZC-2856/ZC-2860 decision (c), finding 3) the same chat already pinned on disk (an earlier
 *   re-pick, a free switch, an offer's Accept or an earlier build wrote the pin; nothing re-picks in this process): the
 *   pin is no price, so three block ticks, a chat open and three more pay 0 on-chain. Tells decision (c) (the pin is not
 *   read) from a fix that only stops this process's re-pick from pinning.
 *
 * Fixtures as [TunnelWithNoMarkFromAnEarlierBuildPaysNoUnquotedZbootTest] and
 * [ContactBootstrappedTunnelReplyAndRotationPayNoUnquotedZbootTest]. Every address, key and id is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RePickingTunnelNeverMakesAContactMovedTunnelPaidTest {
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

    // ---- 1 (RED) re-picking Tunnel ----

    @Test
    fun `1 - an un-pinned contact-moved Tunnel with no mark - Tunnel re-picked - blocks and a chat open - 0 acks - no ZBOOT paid`() =
        runBlocking {
            val setup = ourChat(seed = 28560, mode = ConversationMode.TUNNEL, relayKeyBound = true)
            setup.chat.relays(acks = 0)

            setup.vm.switchConversationMode(setup.chat.peer, ConversationMode.TUNNEL)
            awaitIdle(setup.vm)
            assertNoQuestion(setup.vm)
            assertEquals("fixture: the chat is in Tunnel", ConversationMode.TUNNEL, setup.chat.maps.modes[setup.chat.peer])
            assertEquals("fixture: re-picking the mode paid nothing", 0, setup.chat.proposals())

            blocks(setup)
            val afterBlocks = setup.chat.proposals()
            setup.vm.ensureNostrBootstrapSent(setup.chat.peer)
            awaitIdle(setup.vm)
            blocks(setup)
            assertEquals(
                "a contact-moved Tunnel with no mark, Tunnel re-picked in the mode picker (no question shown, nothing " +
                    "quoted), paid $afterBlocks after three blocks and ${setup.chat.proposals()} after a chat open and three " +
                    "more: our ZBOOT went on-chain under the standing consent (ZC-2856)",
                0,
                setup.chat.proposals(),
            )
        }

    // ---- 3 (RED) a pin already on disk ----

    @Test
    fun `3 - a Tunnel already pinned on disk holding the contact's relay key - blocks and a chat open - 0 acks - no ZBOOT paid`() =
        runBlocking {
            val setup = ourChat(seed = 28566, mode = ConversationMode.TUNNEL, relayKeyBound = true, pinned = true)
            setup.chat.relays(acks = 0)

            blocks(setup)
            val afterBlocks = setup.chat.proposals()
            setup.vm.ensureNostrBootstrapSent(setup.chat.peer)
            awaitIdle(setup.vm)
            blocks(setup)
            assertEquals(
                "a Tunnel pinned on disk (no re-pick in this process) that holds the contact's relay key, our ZBOOT " +
                    "undelivered and no question quoted it, paid $afterBlocks after three blocks and " +
                    "${setup.chat.proposals()} after a chat open and three more: the pin priced our ZBOOT on-chain under " +
                    "the standing consent (ZC-2856 finding 3)",
                0,
                setup.chat.proposals(),
            )
        }

    // ---- control: Shielded → Tunnel asks ----

    // The Shielded chat does not hold the contact's relay key yet: with it bound and the relays reachable the switch
    // prices nothing (modeSwitchPlan: our ZBOOT would go over the relays) and changes the mode at once, as today.
    @Test
    fun `control - the user picks Tunnel in a Shielded chat - the switch question is asked - nothing changed or paid before it`() =
        runBlocking {
            val setup = ourChat(seed = 28562, mode = ConversationMode.VAULT, relayKeyBound = false)
            setup.chat.relays(acks = 0)

            setup.vm.switchConversationMode(setup.chat.peer, ConversationMode.TUNNEL)
            awaitIdle(setup.vm)
            val state = HandshakeHarness.sendMessageState(setup.vm)
            assertEquals(
                "a switch from Shielded to Tunnel goes through the switch question, was $state",
                "NeedsPaidActionConfirmation",
                state.javaClass.simpleName,
            )
            val confirmation = state.javaClass.getMethod("getConfirmation").invoke(state)
            val count = confirmation.javaClass.getMethod("getOnChainMessages").invoke(confirmation) as Int
            assertTrue("the question quotes our on-chain ZBOOT ($count transaction(s))", count >= 1)
            assertEquals("the mode is not changed before the answer", ConversationMode.VAULT, setup.chat.maps.modes[setup.chat.peer])
            assertFalse("the mode is not pinned before the answer", setup.chat.peer in setup.store.explicit)
            assertEquals("nothing paid before the answer", 0, setup.chat.proposals())
        }

    // ---- 2 (ZC-2859 / ZC-2841) the mark write refused during a ZBOOT-driven adoption ----

    @Test
    fun `2 - the contact's ZBOOT moves a Shielded chat into Tunnel - the mark refused - reply blocks and a chat open - no ZBOOT paid`() =
        runBlocking {
            val setup = ourChat(seed = 28564, mode = ConversationMode.VAULT, relayKeyBound = false, refuseMark = true)
            setup.chat.relays(acks = 0)

            val taken = setup.chat.route(setup.vm, v3Boot(setup.contact, setup.contactRelayKey))
            awaitIdle(setup.vm)
            assertTrue("fixture: the contact's verified ZBOOT was taken", taken)
            assertEquals("fixture: the ZBOOT moved the chat into Tunnel", ConversationMode.TUNNEL, setup.chat.maps.modes[setup.chat.peer])
            assertFalse("fixture: the adopted Tunnel is not pinned", setup.chat.peer in setup.store.explicit)
            assertTrue("fixture: the adoption tried to write the mark", setup.store.markRefusals > 0)
            assertFalse("fixture: the store kept no mark", setup.chat.peer in setup.store.moved)

            withTimeoutOrNull(SETTLE_MS) { while (setup.chat.proposals() < 1) delay(POLL_MS) }
            val afterReply = setup.chat.proposals()
            blocks(setup)
            setup.vm.ensureNostrBootstrapSent(setup.chat.peer)
            awaitIdle(setup.vm)
            blocks(setup)
            assertEquals(
                "the contact's ZBOOT moved this chat into Tunnel and the store refused the mark: paid $afterReply on the " +
                    "reply and ${setup.chat.proposals()} after blocks and a chat open, no question quoted (ZC-2859)",
                0,
                setup.chat.proposals(),
            )
        }

    // ---- fixture ----

    /**
     * [ClaimMarkChat]'s store with the user's pin, the contact's mode-change guard and the moved-by-the-contact mark;
     * with [refuseMark] a write of the mark does not take (counted in [markRefusals]).
     */
    private class MarkStore(
        val chat: ClaimMarkChat,
        val refuseMark: Boolean,
    ) {
        val explicit: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val moved: MutableSet<String> = ConcurrentHashMap.newKeySet()

        @Volatile var markRefusals = 0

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
                        when {
                            refuseMark && a[1] as Boolean -> markRefusals++
                            a[1] as Boolean -> moved += a[0] as String
                            else -> moved -= a[0] as String
                        }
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
        val store: MarkStore,
        val heights: HeightFeed,
        val vm: ChatViewModel,
        val contact: E2EKeyPair,
        val contactRelayKey: String,
    )

    /**
     * A chat this phone started with [ClaimMarkChat.peer] in [mode], not pinned (with [pinned]: the pin already stored
     * before the screen exists) and with no moved-by-the-contact mark: our key exchange out (`isOwnBootSent`), the
     * contact's key bound and, with [relayKeyBound], its relay key, our ZBOOT never delivered, no ZBOOT allowance, the
     * standing consent given.
     */
    private suspend fun ourChat(
        seed: Int,
        mode: ConversationMode,
        relayKeyBound: Boolean,
        refuseMark: Boolean = false,
        pinned: Boolean = false,
    ): Setup {
        val chat = ClaimMarkChat(SyntheticUnifiedAddress.mainnet(seed = seed), firstContact = false)
        val store = MarkStore(chat, refuseMark)
        val contact = E2EEncryption.generateKeyPair()
        val contactRelayKey = relayKey(seed % 97)
        chat.maps.modes[chat.peer] = mode
        chat.prefs.ownBootSent = true
        chat.prefs.e2ePeerKey[chat.peer] = contact.publicKey
        if (relayKeyBound) chat.maps.nostr[chat.peer] = contactRelayKey
        if (pinned) store.explicit += chat.peer
        val heights = HeightFeed()
        val vm = screen(store, chat.seam, heights)

        assertTrue("fixture: the standing consent is given", chat.prefs.consent)
        assertEquals("fixture: the chat is pinned only when asked", pinned, chat.peer in store.explicit)
        assertFalse("fixture: no moved-by-the-contact mark is stored", chat.peer in store.moved)
        assertNull("fixture: our ZBOOT was never delivered", chat.maps.sentNostrBoot[chat.peer])
        assertFalse("fixture: no question quoted our ZBOOT", chat.peer in chat.maps.zbootQuoted)
        assertNull("fixture: we answered no key exchange of the contact's", chat.prefs.sentKexAck[chat.peer])
        assertEquals("fixture: nothing paid yet", 0, chat.proposals())
        return Setup(chat, store, heights, vm, contact, contactRelayKey)
    }

    private fun assertNoQuestion(vm: ChatViewModel) {
        val state = HandshakeHarness.sendMessageState(vm)
        assertFalse("fixture: re-picking the chat's mode shows no question, was $state", state.javaClass.simpleName.startsWith("Needs"))
    }

    /** Three blocks: each lands (a ZBOOT waiting for a block goes on) and runs the block-tick ZBOOT flush. */
    private suspend fun blocks(setup: Setup) {
        repeat(3) {
            setup.heights.advance()
            awaitIdle(setup.vm)
            val height = setup.heights.height.value!!
            tick(setup.vm, height.value)
            awaitIdle(setup.vm)
        }
    }

    private fun tick(
        vm: ChatViewModel,
        height: Long,
    ) {
        val method =
            ChatViewModel::class.java.declaredMethods.first { it.name == "retryPendingTunnelZboots" && it.parameterCount == 1 }
        method.isAccessible = true
        try {
            method.invoke(vm, height)
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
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
