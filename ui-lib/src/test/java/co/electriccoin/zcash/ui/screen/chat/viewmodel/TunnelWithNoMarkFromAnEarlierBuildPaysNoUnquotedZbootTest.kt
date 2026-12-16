package co.electriccoin.zcash.ui.screen.chat.viewmodel

import androidx.lifecycle.viewModelScope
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
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.awaitIdle
import co.electriccoin.zcash.ui.screen.chat.viewmodel.RealModeStorePhone.Companion.invoke
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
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
import java.util.concurrent.atomic.AtomicInteger

/**
 * ZC-2842 (high, money-path rule 1; Fable review of acceptquote a92a500d0, finding 1; also ZC-2843, finding 2) — the
 * moved-by-the-contact mark ZC-2834 reads is written only when a contact's switch is adopted by 2.13.1. A Tunnel the
 * contact moved this chat into on 2.13.0 has no mark: on the update the stored chat is TUNNEL, not pinned, no mark, our
 * key exchange out (we started the chat), the contact's key and relay key bound, our ZBOOT never delivered, no question
 * quoted it, the standing consent given. With the relays unreachable (no publisher, or 0 acks) the block retry, a chat
 * open and the same after a restart pay our ZBOOT on-chain, no question quoted:
 *
 * - 1a the block retry (retryPendingTunnelZboots), 1b a chat open (ensureNostrBootstrapSent), 1c both on a fresh screen
 *   after a process restart over the same store (the fix must read stored state: the screen here is made without its
 *   init, so a backfill written only at start-up would not be seen);
 * - 2 (ZC-2843, pre-existing race) the contact's switch to Tunnel adopted while our automatic ZBOOT's relay publish of an
 *   Open or Shielded chat waits (delivered marker set, so the adoption writes no mark); the publish then returns 0 acks;
 * - c1 (ZC-2856/ZC-2860, Fable decision (c)): the same Tunnel pinned (by a pick, a free switch or an offer's Accept, none
 *   of which prices our ZBOOT) pays nothing unquoted either: the pin is no price. Until decision (c) this was a control
 *   expecting 1 (the pin let the standing consent pay our ZBOOT on-chain, no question quoted);
 * - control c3: the pinned Tunnel with a confirmed question's ZBOOT allowance pays it once;
 * - control c2: New Chat stores its default Tunnel NOT pinned (ZchatComposeVM NEW_CHAT_DEFAULT_MODE = TUNNEL; only
 *   onModeSelect pins). Its question prices our ZBOOT: in one transaction (KZ, the delivered marker set) or as the quoted
 *   allowance (isZbootQuoted). An un-pinned Tunnel whose ZBOOT allowance stands still pays it on the block retry.
 *
 * Fixtures as [TunnelTheContactMovedUsIntoPaysNoUnquotedZbootTest] (ZC-2834) and
 * [AutomaticZbootPaysNoUnquotedOnChainWhicheverTriggerTest] (ZC-2830). Every address, key and id is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TunnelWithNoMarkFromAnEarlierBuildPaysNoUnquotedZbootTest {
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

    // ---- 1a the block retry ----

    @Test
    fun `1a - an un-pinned Tunnel from 2_13_0 with no mark - block retries - relays unreachable - no ZBOOT paid`() =
        runBlocking {
            val setup = earlierBuildTunnel(seed = 28420)

            blocks(setup)
            assertEquals(
                "a Tunnel 2.13.0 adopted from the contact (no mark stored) paid ${setup.chat.proposals()} transaction(s) on " +
                    "three block retries, no question quoted: our ZBOOT went on-chain under the standing consent (ZC-2842 1a)",
                0,
                setup.chat.proposals(),
            )
        }

    // ---- 1b a chat open ----

    @Test
    fun `1b - an un-pinned Tunnel from 2_13_0 with no mark - a chat open - relays unreachable - no ZBOOT paid`() =
        runBlocking {
            val setup = earlierBuildTunnel(seed = 28422)

            setup.vm.ensureNostrBootstrapSent(setup.chat.peer)
            awaitIdle(setup.vm)
            assertEquals(
                "a Tunnel 2.13.0 adopted from the contact (no mark stored) paid ${setup.chat.proposals()} transaction(s) on a " +
                    "chat open, no question quoted: our ZBOOT went on-chain under the standing consent (ZC-2842 1b)",
                0,
                setup.chat.proposals(),
            )
        }

    // ---- 1c after a restart ----

    @Test
    fun `1c - an un-pinned Tunnel from 2_13_0 with no mark - restart then blocks and a chat open - relays unreachable - no ZBOOT paid`() =
        runBlocking {
            val setup = earlierBuildTunnel(seed = 28424)

            // The update: the process ends; a new one starts a fresh screen over the same store.
            restartProcess()
            val vm = screen(setup.store, setup.chat.seam, setup.heights)
            blocks(setup, vm)
            val afterBlocks = setup.chat.proposals()
            vm.ensureNostrBootstrapSent(setup.chat.peer)
            awaitIdle(vm)
            blocks(setup, vm)
            assertEquals(
                "a Tunnel 2.13.0 adopted from the contact (no mark stored) paid no question quoted after a restart: " +
                    "$afterBlocks after three blocks, ${setup.chat.proposals()} after a chat open and three more (ZC-2842 1c)",
                0,
                setup.chat.proposals(),
            )
        }

    // ---- 2 (ZC-2843) the contact's switch adopted while our relay publish waits ----

    @Test
    fun `2 - Open chat - the contact's switch to Tunnel adopted while our ZBOOT relay publish waits - 0 acks - no ZBOOT paid`() =
        runBlocking { switchWhilePublishWaits(seed = 28426, from = ConversationMode.OPEN) }

    @Test
    fun `2 - Shielded chat - the contact's switch to Tunnel adopted while our ZBOOT relay publish waits - 0 acks - no ZBOOT paid`() =
        runBlocking { switchWhilePublishWaits(seed = 28432, from = ConversationMode.VAULT) }

    /** ZC-2843: a chat open in [from] starts our automatic ZBOOT; the contact's switch to Tunnel lands during its publish. */
    private suspend fun switchWhilePublishWaits(
        seed: Int,
        from: ConversationMode,
    ) {
        val gate = CompletableDeferred<Unit>()
        val publishes = AtomicInteger(0)
        val result = NostrChatBridge.PublishResult::class.java.constructors.first { it.parameterCount == 3 }
        NostrChatBridge.registerPublisher { _, _ ->
            if (publishes.incrementAndGet() == 1) gate.await()
            result.newInstance(0, "synthetic-zc2843-event", 0) as NostrChatBridge.PublishResult
        }
        val setup = ourChat(seed = seed, mode = from)
        val peer = setup.chat.peer

        setup.vm.ensureNostrBootstrapSent(peer)
        val published = withTimeoutOrNull(AWAIT_MS) { while (publishes.get() < 1) delay(POLL_MS) } != null
        assertTrue(
            "fixture: a chat open in $from publishes our ZBOOT (publishes ${publishes.get()}, delivered marker " +
                "${setup.chat.maps.sentNostrBoot[peer] != null}, paid ${setup.chat.proposals()})",
            published,
        )
        assertTrue("fixture: our ZBOOT's delivered marker is set while its publish waits", setup.chat.maps.sentNostrBoot[peer] != null)
        assertEquals("fixture: nothing paid while the relay publish waits", 0, setup.chat.proposals())

        val change = ZMSGProtocol.createModeChange(ConversationMode.TUNNEL, System.currentTimeMillis(), peer)
        invoke(setup.vm, "handleModeControl", peer, change)
        // The screen's own work only: the waiting ZBOOT sender stays in the process-wide scope until the gate opens.
        withTimeout(AWAIT_MS) {
            setup.vm.viewModelScope.coroutineContext.job.children
                .forEach { it.join() }
        }
        assertEquals("fixture: the contact's switch to Tunnel is adopted", ConversationMode.TUNNEL, setup.chat.maps.modes[peer])
        assertFalse("fixture: the adopted Tunnel is not pinned", peer in setup.store.explicit)
        val marked = peer in setup.store.moved

        gate.complete(Unit)
        awaitIdle(setup.vm)
        withTimeoutOrNull(SETTLE_MS) { while (setup.chat.proposals() < 1) delay(POLL_MS) }
        val afterPublish = setup.chat.proposals()
        blocks(setup)
        assertEquals(
            "the contact moved this $from chat into Tunnel while our ZBOOT's relay publish waited (mark written: $marked); " +
                "the publish took 0 acks and the chat paid no question quoted: $afterPublish from that ZBOOT, " +
                "${setup.chat.proposals()} after three blocks (ZC-2843)",
            0,
            setup.chat.proposals(),
        )
    }

    // ---- c1 (ZC-2856/ZC-2860) a pinned Tunnel: the pin is no price ----

    @Test
    fun `c1 - a pinned Tunnel holding the contact's relay key with our ZBOOT undelivered and no allowance pays nothing unquoted`() =
        runBlocking {
            val setup = earlierBuildTunnel(seed = 28428)
            setup.store.explicit += setup.chat.peer

            blocks(setup)
            setup.vm.ensureNostrBootstrapSent(setup.chat.peer)
            awaitIdle(setup.vm)
            blocks(setup)
            assertEquals(
                "a pinned Tunnel (a pick, a free switch or an offer's Accept prices nothing) paid ${setup.chat.proposals()} " +
                    "on blocks and a chat open, no question quoted: the pin let our ZBOOT go on-chain (ZC-2856/ZC-2860)",
                0,
                setup.chat.proposals(),
            )
        }

    // ---- control c3: the pinned Tunnel with a confirmed question's allowance ----

    @Test
    fun `control c3 - a pinned Tunnel with a confirmed question's ZBOOT allowance pays it once`() =
        runBlocking {
            val setup = earlierBuildTunnel(seed = 28434)
            setup.store.explicit += setup.chat.peer
            setup.chat.maps.zbootQuoted += setup.chat.peer

            blocks(setup)
            setup.vm.ensureNostrBootstrapSent(setup.chat.peer)
            awaitIdle(setup.vm)
            blocks(setup)
            assertEquals(
                "a pinned Tunnel whose question quoted our ZBOOT: the allowance pays it once, paid ${setup.chat.proposals()}",
                1,
                setup.chat.proposals(),
            )
        }

    // ---- control c2: New Chat's default Tunnel (not pinned) with its quoted ZBOOT allowance ----

    @Test
    fun `control c2 - New Chat's default Tunnel (not pinned) with its quoted ZBOOT allowance pays it once on the block retry`() =
        runBlocking {
            val setup = earlierBuildTunnel(seed = 28430)
            setup.chat.maps.zbootQuoted += setup.chat.peer

            blocks(setup)
            assertEquals(
                "New Chat's default Tunnel is not pinned and its question quoted our ZBOOT: the allowance pays it, paid " +
                    "${setup.chat.proposals()}",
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
    )

    /** The stored state a 2.13.0 phone leaves for a Tunnel the contact moved this chat into: as [ourChat], in Tunnel. */
    private suspend fun earlierBuildTunnel(seed: Int): Setup = ourChat(seed, ConversationMode.TUNNEL)

    /**
     * A chat this phone started with [ClaimMarkChat.peer] in [mode], not pinned and with no moved-by-the-contact mark:
     * our key pair made, our key exchange out (`isOwnBootSent`), the contact's key and relay key bound, our ZBOOT never
     * delivered, no ZBOOT allowance, the standing consent given, the relays unreachable (no publisher registered).
     */
    private suspend fun ourChat(
        seed: Int,
        mode: ConversationMode,
    ): Setup {
        val chat = ClaimMarkChat(SyntheticUnifiedAddress.mainnet(seed = seed), firstContact = false)
        val store = MarkStore(chat)
        val contact = E2EEncryption.generateKeyPair()
        chat.maps.modes[chat.peer] = mode
        chat.prefs.ownBootSent = true
        chat.prefs.e2ePeerKey[chat.peer] = contact.publicKey
        chat.maps.nostr[chat.peer] = relayKey(seed % 97)
        val heights = HeightFeed()
        val vm = screen(store, chat.seam, heights)

        assertTrue("fixture: the standing consent is given", chat.prefs.consent)
        assertFalse("fixture: the chat is not pinned", chat.peer in store.explicit)
        assertFalse("fixture: no moved-by-the-contact mark is stored", chat.peer in store.moved)
        assertNull("fixture: our ZBOOT was never delivered", chat.maps.sentNostrBoot[chat.peer])
        assertFalse("fixture: no question quoted our ZBOOT", chat.peer in chat.maps.zbootQuoted)
        assertNull("fixture: we answered no key exchange of the contact's", chat.prefs.sentKexAck[chat.peer])
        assertEquals("fixture: nothing paid yet", 0, chat.proposals())
        return Setup(chat, store, heights, vm, contact)
    }

    /** A process restart: the process-wide claims and queues are gone; the store stays. */
    private fun restartProcess() {
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        ClaimMarkChat.clearTunnelQueue()
    }

    /** Three blocks: each lands (a ZBOOT waiting for a block goes on) and runs the block-tick ZBOOT flush. */
    private suspend fun blocks(
        setup: Setup,
        vm: ChatViewModel = setup.vm,
    ) {
        repeat(3) {
            setup.heights.advance()
            awaitIdle(vm)
            val height = setup.heights.height.value!!
            tick(vm, height.value)
            awaitIdle(vm)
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
        const val AWAIT_MS = 10_000L
        const val SETTLE_MS = 2_000L
        const val POLL_MS = 10L

        val EnglishCopy =
            ChatNoteCopy { id, args ->
                val text = ChatResourceText.english(id)
                if (args.isEmpty()) text else String.format(text, *args)
            }
    }
}
