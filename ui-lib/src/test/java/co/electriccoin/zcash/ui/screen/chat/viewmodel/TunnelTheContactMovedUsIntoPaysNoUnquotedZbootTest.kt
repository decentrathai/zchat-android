package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EKeyPair
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ChatListState
import co.electriccoin.zcash.ui.screen.chat.model.ChatMessage
import co.electriccoin.zcash.ui.screen.chat.model.ChatNoteCopy
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.ZMSGProtocol
import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ClaimMarkChat.Companion.relayKey
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ClaimMarkChat.Companion.v3Boot
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.awaitIdle
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.handleKexMemo
import co.electriccoin.zcash.ui.screen.chat.viewmodel.RealModeStorePhone.Companion.invoke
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap

/**
 * ZC-2834 (high, money-path rule 1; Fable final review of acceptquote 06d4d42d2, finding 1; W-122 "adoption never
 * spends") — this phone started the chat (our key exchange went out, `isOwnBootSent` true) and the CONTACT moved it into
 * Tunnel. No question priced our relay identity (ZBOOT), so it may go over the relays or not at all. The sender's
 * automatic rule reads only `unpricedTunnelZboot` (true only when we answered their key exchange, or after the Tunnel
 * offer's Accept), so with the standing consent given and the relays unreachable it pays our ZBOOT on-chain, 17,000 zat
 * no question quoted:
 *
 * - (a) the contact's mode change (ZMODE) adopted with the moved-by-the-contact mark: the reply to the contact's ZBOOT
 *   (a1) and a late KEXACK's receipt (a2) never read that mark;
 * - (b) the contact's ZBOOT adopts Tunnel for an un-pinned Shielded chat (`routeIncomingBoot`) and writes no mark: the
 *   reply, every block retry and a chat open fall to the standing consent;
 * - control: a Tunnel the user picked whose ZBOOT a confirmed question quoted (its allowance stands) still pays our ZBOOT
 *   on a chat open. Until ZC-2856/ZC-2860 (Fable decision (c)) it had no allowance and the pin alone let the standing
 *   consent pay; the pin is no price.
 *
 * Fixtures as [AutomaticZbootPaysNoUnquotedOnChainWhicheverTriggerTest] (ZC-2830; [ClaimMarkChat] under a store that
 * keeps the user's pin and the mark) and [IncompleteTunnelAdoptionNeedsItsMarkTest] (ZC-1516: our key exchange out, the
 * contact's switch to Tunnel adopted with its mark, the standing consent given). No relay publisher is registered: the
 * relays are unreachable. Every address, key and id is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TunnelTheContactMovedUsIntoPaysNoUnquotedZbootTest {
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

    // ---- (a1) the contact's ZMODE to Tunnel, then the contact's ZBOOT: our reply ----

    @Test
    fun `a1 - we started the chat, the contact switched it to Tunnel, its ZBOOT comes - relays unreachable - no ZBOOT paid`() =
        runBlocking {
            val setup = ourChat(seed = 28340, mode = ConversationMode.OPEN, contactKeyKnown = true, relayKeyKnown = true)
            contactSwitchesToTunnel(setup)

            setup.chat.route(setup.vm, v3Boot(setup.contact, setup.contactRelayKey))
            awaitIdle(setup.vm)
            blocks(setup)
            assertEquals(
                "a Tunnel the contact moved this chat into paid ${setup.chat.proposals()} transaction(s) no question quoted: " +
                    "the reply to the contact's ZBOOT sent our ZBOOT on-chain under the standing consent (ZC-2834 a)",
                0,
                setup.chat.proposals(),
            )
        }

    // ---- (a2) the contact's ZMODE to Tunnel, then a late KEXACK to our key exchange ----

    @Test
    fun `a2 - we started the chat, the contact switched it to Tunnel, then its late KEXACK - relays unreachable - no ZBOOT paid`() =
        runBlocking {
            val setup = ourChat(seed = 28342, mode = ConversationMode.OPEN, contactKeyKnown = false, relayKeyKnown = true)
            contactSwitchesToTunnel(setup)

            handleKexMemo(setup.vm, kexAckMemo(setup.chat.peer, setup.contact), "synthetic-zc2834-kexack-28342")
            awaitIdle(setup.vm)
            assertEquals(
                "fixture: the late KEXACK stored the contact's key",
                setup.contact.publicKey,
                setup.chat.prefs.e2ePeerKey[setup.chat.peer],
            )
            blocks(setup)
            assertEquals(
                "a Tunnel the contact moved this chat into paid ${setup.chat.proposals()} transaction(s) no question quoted: " +
                    "the late KEXACK's receipt sent our ZBOOT on-chain under the standing consent (ZC-2834 a)",
                0,
                setup.chat.proposals(),
            )
        }

    // ---- (b) the contact's ZBOOT adopts Tunnel for an un-pinned Shielded chat we started ----

    @Test
    fun `b - an un-pinned Shielded chat we started adopts Tunnel from the contact's ZBOOT - relays unreachable - no ZBOOT paid`() =
        runBlocking {
            val setup = ourChat(seed = 28344, mode = ConversationMode.VAULT, contactKeyKnown = true, relayKeyKnown = false)

            setup.chat.route(setup.vm, v3Boot(setup.contact, setup.contactRelayKey))
            awaitIdle(setup.vm)
            assertEquals("fixture: the contact's ZBOOT bound its relay key", setup.contactRelayKey, setup.chat.maps.nostr[setup.chat.peer])
            assertEquals("fixture: the contact's ZBOOT adopted Tunnel", ConversationMode.TUNNEL, setup.chat.maps.modes[setup.chat.peer])
            val afterReply = setup.chat.proposals()

            blocks(setup)
            val afterBlocks = setup.chat.proposals()
            setup.vm.ensureNostrBootstrapSent(setup.chat.peer)
            awaitIdle(setup.vm)
            blocks(setup)
            assertEquals(
                "a Tunnel the contact's ZBOOT moved this Shielded chat into paid no question quoted: $afterReply after the " +
                    "reply, $afterBlocks after three blocks, ${setup.chat.proposals()} after a chat open (ZC-2834 b)",
                0,
                setup.chat.proposals(),
            )
        }

    // ---- control: a Tunnel the user picked, its ZBOOT quoted, pays it on a chat open ----

    @Test
    fun `control - a Tunnel the user picked with a confirmed question's ZBOOT allowance pays our ZBOOT on a chat open`() =
        runBlocking {
            val setup = ourChat(seed = 28346, mode = ConversationMode.TUNNEL, contactKeyKnown = true, relayKeyKnown = true)
            setup.store.explicit += setup.chat.peer
            // ZC-2856/ZC-2860: the pin is no price; the confirmed question's allowance is.
            setup.chat.maps.zbootQuoted += setup.chat.peer

            setup.vm.ensureNostrBootstrapSent(setup.chat.peer)
            awaitIdle(setup.vm)
            blocks(setup)
            assertEquals(
                "the user's own Tunnel: our quoted ZBOOT on-chain under its allowance, paid ${setup.chat.proposals()}",
                1,
                setup.chat.proposals(),
            )
        }

    // ---- fixture ----

    /** [ClaimMarkChat]'s store with the user's pin, the contact's mode-change guard and the moved-by-the-contact mark. */
    private class MarkStore(
        val chat: ClaimMarkChat,
    ) {
        val explicit: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val moved: MutableSet<String> = ConcurrentHashMap.newKeySet()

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
     * A chat this phone started with [ClaimMarkChat.peer] in [mode] (not pinned): our key pair made, our key exchange out
     * (`isOwnBootSent`), our ZBOOT never delivered, the standing consent given, the relays unreachable. [contactKeyKnown]:
     * the contact's key is stored (its answer came); [relayKeyKnown]: its relay key is bound.
     */
    private suspend fun ourChat(
        seed: Int,
        mode: ConversationMode,
        contactKeyKnown: Boolean,
        relayKeyKnown: Boolean,
    ): Setup {
        val chat = ClaimMarkChat(SyntheticUnifiedAddress.mainnet(seed = seed), firstContact = false)
        val store = MarkStore(chat)
        val contact = E2EEncryption.generateKeyPair()
        val contactRelayKey = relayKey(seed % 97)
        chat.maps.modes[chat.peer] = mode
        chat.prefs.ownBootSent = true
        if (contactKeyKnown) chat.prefs.e2ePeerKey[chat.peer] = contact.publicKey
        if (relayKeyKnown) chat.maps.nostr[chat.peer] = contactRelayKey
        val heights = HeightFeed()
        val vm = screen(store, chat.seam, heights)

        assertTrue("fixture: the standing consent is given", chat.prefs.consent)
        assertNull("fixture: our ZBOOT was never delivered", chat.maps.sentNostrBoot[chat.peer])
        assertNull("fixture: we answered no key exchange of the contact's", chat.prefs.sentKexAck[chat.peer])
        assertEquals("fixture: nothing paid yet", 0, chat.proposals())
        return Setup(chat, store, heights, vm, contact, contactRelayKey)
    }

    /** The contact's mode change to Tunnel, adopted with its moved-by-the-contact mark (ZC-1507, ZC-1516). */
    private suspend fun contactSwitchesToTunnel(setup: Setup) {
        val peer = setup.chat.peer
        val change = ZMSGProtocol.createModeChange(ConversationMode.TUNNEL, System.currentTimeMillis(), peer)
        invoke(setup.vm, "handleModeControl", peer, change)
        awaitIdle(setup.vm)
        assertEquals("fixture: the contact's switch to Tunnel is adopted", ConversationMode.TUNNEL, setup.chat.maps.modes[peer])
        assertTrue("fixture: the adopted Tunnel carries the moved-by-the-contact mark", peer in setup.store.moved)
        assertTrue("fixture: the adopted Tunnel is not pinned", peer !in setup.store.explicit)
        assertEquals("fixture: the adoption paid nothing", 0, setup.chat.proposals())
    }

    /** The contact's signed KEXACK carrying [keys]'s public key, under our own conversation id (as ZC-2830's). */
    private fun kexAckMemo(
        peer: String,
        keys: E2EKeyPair,
    ): String =
        ZMSGProtocol.createV4KEXAckMessage(
            HandshakeHarness.CONV_ID,
            peer,
            E2EEncryption.createKEXAckPayload(peer, keys.publicKey, keys.privateKey),
        )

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
