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
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.awaitIdle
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

/**
 * ZC-2860 (high, money-path rule 1) — a Shielded chat that already holds the contact's relay key, our ZBOOT not
 * delivered, no quote, the standing consent given. The user picks Tunnel (switchConversationMode): modeSwitchPlan prices
 * nothing (the relays are expected to take our ZBOOT), so no question is shown and the mode is changed and pinned. The
 * pin makes the chat look user-picked, so [contactBootstrappedTunnel] no longer holds; when the relays then take nothing
 * (0 acks), an automatic trigger must still not pay our ZBOOT on-chain: no question priced it.
 *
 * - 1 (RED) the switch asks nothing; 0 acks; three block ticks, a chat open and three more: 0 on-chain.
 * - control: the same switch with the relays taking it (1 ack) delivers our ZBOOT over the relays and pays 0.
 *
 * Fixtures as [RePickingTunnelNeverMakesAContactMovedTunnelPaidTest] (ZC-2856). Every address, key and id is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ShieldedToTunnelSwitchThatAskedNothingPaysNoUnquotedZbootTest {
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

    // ---- 1 (RED) the switch asked nothing, the relays take nothing ----

    @Test
    fun `1 - Shielded with the relay key - Tunnel picked - no question - 0 acks - blocks and a chat open - no ZBOOT paid`() =
        runBlocking {
            val setup = ourChat(seed = 28600)
            setup.chat.relays(acks = 0)

            setup.vm.switchConversationMode(setup.chat.peer, ConversationMode.TUNNEL)
            awaitIdle(setup.vm)
            assertNoQuestion(setup.vm)
            assertEquals("fixture: the switch changed the mode", ConversationMode.TUNNEL, setup.chat.maps.modes[setup.chat.peer])
            assertTrue("fixture: the switch pinned the mode", setup.chat.peer in setup.store.explicit)
            assertFalse("fixture: no question quoted our ZBOOT", setup.chat.peer in setup.chat.maps.zbootQuoted)
            val afterSwitch = setup.chat.proposals()

            blocks(setup)
            val afterBlocks = setup.chat.proposals()
            setup.vm.ensureNostrBootstrapSent(setup.chat.peer)
            awaitIdle(setup.vm)
            blocks(setup)
            assertEquals(
                "a Shielded to Tunnel switch that asked nothing (the relays expected), the relays then taking nothing, paid " +
                    "$afterSwitch on the switch, $afterBlocks after three blocks and ${setup.chat.proposals()} after a chat " +
                    "open and three more: our ZBOOT went on-chain with no question pricing it (ZC-2860)",
                0,
                setup.chat.proposals(),
            )
        }

    // ---- control: the relays take it ----

    @Test
    fun `control - Shielded with the relay key - Tunnel picked - relays take it - our ZBOOT goes over the relays - 0 paid`() =
        runBlocking {
            val setup = ourChat(seed = 28602)
            setup.chat.relays(acks = 1)

            setup.vm.switchConversationMode(setup.chat.peer, ConversationMode.TUNNEL)
            awaitIdle(setup.vm)
            assertNoQuestion(setup.vm)
            assertEquals("the switch changed the mode", ConversationMode.TUNNEL, setup.chat.maps.modes[setup.chat.peer])

            blocks(setup)
            setup.vm.ensureNostrBootstrapSent(setup.chat.peer)
            awaitIdle(setup.vm)
            blocks(setup)
            assertNotNull("our ZBOOT was delivered over the relays", setup.chat.maps.sentNostrBoot[setup.chat.peer])
            assertTrue("something was published to the relays", setup.chat.publishes.isNotEmpty())
            assertEquals("nothing paid on-chain", 0, setup.chat.proposals())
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
     * A Shielded chat this phone started with [ClaimMarkChat.peer], not pinned and with no moved-by-the-contact mark: our
     * key exchange out (`isOwnBootSent`), the contact's key and relay key bound, our ZBOOT never delivered, no ZBOOT
     * allowance, the standing consent given.
     */
    private suspend fun ourChat(seed: Int): Setup {
        val chat = ClaimMarkChat(SyntheticUnifiedAddress.mainnet(seed = seed), firstContact = false)
        val store = MarkStore(chat, refuseMark = false)
        val contact = E2EEncryption.generateKeyPair()
        val contactRelayKey = relayKey(seed % 97)
        chat.maps.modes[chat.peer] = ConversationMode.VAULT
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

    private fun assertNoQuestion(vm: ChatViewModel) {
        val state = HandshakeHarness.sendMessageState(vm)
        assertFalse("fixture: the switch shows no question, was $state", state.javaClass.simpleName.startsWith("Needs"))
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
        val EnglishCopy =
            ChatNoteCopy { id, args ->
                val text = ChatResourceText.english(id)
                if (args.isEmpty()) text else String.format(text, *args)
            }
    }
}
