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
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * ZC-2826 (high, money-path rule 1; Fable re-review of c183dafd6, finding 1) — the Open-chat Tunnel offer's Accept quotes
 * one transaction (the KEXACK, "costs about X ZEC once"), yet ZC-2821's rule ([ChatViewModel] unpricedTunnelZboot) knows
 * that chat only by two markers: our KEXACK sent and our own bootstrap never sent. Wherever either marker reads otherwise,
 * our relay identity (ZBOOT) is sent under the standing consent and, with no relay taking it, paid on-chain: 17,000 zat
 * beyond the quote, the class of ZC-2814 and ZC-2821.
 *
 * 1. Fable's recipe: the chat carries an earlier own key exchange that was never answered (own-bootstrap marker set), so
 *    after the offer's Accept the reply, the block retry and a chat open read it as priced.
 * 2. The build window: the offer sets Tunnel, pins it and clears the hold before the KEXACK is built; a block tick then sees no KEXACK
 *    marker.
 * 3. The not-sent window: an Accept whose answer provably sent nothing without a price refusal clears the KEXACK marker
 *    and leaves the chat Tunnel; a block tick then sees no KEXACK marker.
 * 4. Control: a pinned responder chat with a standing ZBOOT allowance still pays its quoted ZBOOT on-chain when no relay
 *    takes it.
 *
 * The fixture is [TunnelOfferAcceptAndKeyDecisionPayNoUnquotedZbootTest]'s (ZC-2821). Every address, key and id is
 * synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TunnelOfferAcceptPaysNoUnquotedZbootWithEarlierOwnKexTest {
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

    // ---- 1. Fable's recipe: an earlier own key exchange, never answered ----

    @Test
    fun `Tunnel offer Accept with an earlier unanswered own key exchange - relays unreachable - pays only its quoted answer`() =
        runBlocking {
            val setup = openChatWithHeldKex(seed = 28260, earlierOwnKex = true)
            accept(setup)
            assertEquals("fixture: the offer's Accept paid its quoted answer (KEXACK)", 1, setup.seam.proposalRequests.get())
            contactBootThenBlocksAndChatOpen(setup)
            assertEquals(
                "the Tunnel offer quoted 1 transaction (the KEXACK) and the chat paid ${setup.seam.proposalRequests.get()}: " +
                    "the earlier own key exchange's marker made the rule read the chat as priced and our ZBOOT went on-chain " +
                    "unquoted (ZC-2826)",
                1,
                setup.seam.proposalRequests.get(),
            )
        }

    // ---- 2. The build window ----

    @Test
    fun `Tunnel offer Accept - a block tick while the KEXACK is being built - pays no unquoted ZBOOT`() =
        runBlocking {
            val setup = openChatWithHeldKex(seed = 28262, earlierOwnKex = false)
            // The offer makes the chat Tunnel, pins it and clears the hold, and only then builds the answer: a block lands
            // right then. The tick runs on its own thread while the Accept waits, so it reads the chat in that window
            // (Tunnel, pinned, hold cleared, no KEXACK marker yet).
            setup.store.onBuild = {
                val tick = Thread { tick(setup.vm, HandshakeHarness.START_HEIGHT + 1) }
                setup.store.tickThread = tick
                tick.start()
                setup.store.tickReadMarker.await(10, TimeUnit.SECONDS)
                tick.join(10_000)
            }
            accept(setup)
            // A ZBOOT that waits for a block (the single note the answer uses) is paid once blocks pass.
            repeat(3) {
                setup.heights.advance()
                awaitIdle(setup.vm)
            }
            assertTrue("fixture: the block tick read the KEXACK marker inside the build window", setup.store.tickMarkers.isNotEmpty())
            assertEquals(
                "fixture: every KEXACK marker read of the tick found it still empty",
                setup.store.tickMarkers.map { null },
                setup.store.tickMarkers.toList(),
            )
            assertEquals(
                "the Tunnel offer quoted 1 transaction (the KEXACK) and the chat paid ${setup.seam.proposalRequests.get()}: a " +
                    "block tick while the answer was built sent our ZBOOT on-chain unquoted (ZC-2826)",
                1,
                setup.seam.proposalRequests.get(),
            )
        }

    // ---- 3. The not-sent window ----

    @Test
    fun `Tunnel offer Accept whose answer provably sent nothing - a block tick - pays no unquoted ZBOOT`() =
        runBlocking {
            val setup =
                openChatWithHeldKex(
                    seed = 28264,
                    earlierOwnKex = false,
                    failFirstProposal = IllegalStateException("synthetic build failure"),
                )
            accept(setup)
            assertEquals("fixture: the one answer was attempted and failed before any submit", 1, setup.seam.proposalRequests.get())
            assertEquals("fixture: nothing was submitted", 0, setup.seam.submits.get())
            assertEquals("fixture: the KEXACK marker was cleared (sent nothing)", null, setup.chat.prefs.sentKexAck[setup.chat.peer])
            assertEquals(
                "fixture: no price refusal undid the Accept: the chat is Tunnel",
                ConversationMode.TUNNEL,
                setup.chat.maps.modes[setup.chat.peer],
            )
            assertTrue("fixture: the chat stays pinned", setup.chat.peer in setup.store.explicit)
            val before = setup.seam.proposalRequests.get()
            blocks(setup)
            assertEquals(
                "after an Accept whose answer sent nothing, a block tick paid ${setup.seam.proposalRequests.get() - before} more " +
                    "transaction(s): our ZBOOT went on-chain unquoted (ZC-2826)",
                0,
                setup.seam.proposalRequests.get() - before,
            )
        }

    // ---- 4. Control: a standing allowance still pays its quoted ZBOOT ----

    @Test
    fun `control - a pinned responder chat with a standing ZBOOT allowance - no relay takes it - its quoted ZBOOT is paid on-chain`() =
        runBlocking {
            val setup = openChatWithHeldKex(seed = 28266, earlierOwnKex = false, acks = 0)
            accept(setup)
            assertEquals("fixture: the offer's Accept paid its quoted answer (KEXACK)", 1, setup.seam.proposalRequests.get())
            // A confirmed question that counted our ZBOOT left its allowance.
            setup.chat.maps.zbootQuoted += setup.chat.peer
            contactBootThenBlocksAndChatOpen(setup)
            assertEquals(
                "a standing ZBOOT allowance with no relay taking it: the answer plus exactly one quoted ZBOOT on-chain, " +
                    "paid ${setup.seam.proposalRequests.get()}",
                2,
                setup.seam.proposalRequests.get(),
            )
        }

    // ---- fixture ----

    /** [ClaimMarkChat]'s store with the user's pin and the offer record answered here (as in ZC-2821's fixture). */
    private class PinStore(
        val chat: ClaimMarkChat,
    ) {
        val explicit: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val offer = ConcurrentHashMap<String, String>()

        /** Runs once, right after the Accept hold is cleared in a pinned chat (the offer's Accept, before its answer is built). */
        @Volatile var onBuild: (() -> Unit)? = null

        /** The thread of the block tick [onBuild] starts; the KEXACK marker as each of its reads found it. */
        @Volatile var tickThread: Thread? = null
        val tickMarkers: MutableList<String?> = Collections.synchronizedList(mutableListOf())
        val tickReadMarker = CountDownLatch(1)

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
                    else -> {
                        val value =
                            try {
                                method.invoke(chat.store, *a)
                            } catch (e: InvocationTargetException) {
                                throw e.targetException
                            }
                        if (method.name == "setInboundKexAwaitingAccept" && a[1] == null && a[0] in explicit) {
                            onBuild?.let { hook ->
                                onBuild = null
                                hook()
                            }
                        }
                        if (method.name == "getSentKexAckPubkey" && Thread.currentThread() === tickThread) {
                            tickMarkers += value as String?
                            tickReadMarker.countDown()
                        }
                        value
                    }
                }
            } as ZchatPreferences

        private fun typed(method: Method): Any? = if (method.returnType == java.lang.Boolean.TYPE) true else null
    }

    private class Setup(
        val chat: ClaimMarkChat,
        val store: PinStore,
        val seam: HandshakeSeam,
        val heights: HeightFeed,
        val vm: ChatViewModel,
        val contact: co.electriccoin.zcash.ui.screen.chat.crypto.E2EKeyPair,
        val contactRelayKey: String,
    )

    /**
     * An Open chat holding the contact's paid key exchange, offered as Tunnel. [earlierOwnKex]: an own key exchange went to
     * this contact earlier and was never answered (the own-bootstrap marker is set). [acks] null: no relay publisher
     * (unreachable); else relays acknowledging [acks]. [failFirstProposal]: the first proposal (the answer) fails before
     * any submit.
     */
    private suspend fun openChatWithHeldKex(
        seed: Int,
        earlierOwnKex: Boolean,
        acks: Int? = null,
        failFirstProposal: Exception? = null,
    ): Setup {
        val chat = ClaimMarkChat(SyntheticUnifiedAddress.mainnet(seed = seed), firstContact = true)
        if (acks != null) chat.relays(acks)
        val store = PinStore(chat)
        chat.maps.modes[chat.peer] = ConversationMode.OPEN
        if (earlierOwnKex) chat.prefs.ownBootSent = true
        val seam = HandshakeSeam(chat.peer, failFirstProposalWith = failFirstProposal)
        val heights = HeightFeed()
        val vm = screen(store, seam, heights)
        val contact = E2EEncryption.generateKeyPair()
        val contactRelayKey = relayKey(seed % 97)

        handleKexMemo(vm, kexFrom(chat.peer, contact, "ZC2826K${seed % 10}"), "synthetic-zc2826-kex-$seed")
        awaitIdle(vm)
        assertEquals("fixture: the key exchange waits in the Open chat", contact.publicKey, chat.prefs.awaitingAccept[chat.peer])
        assertEquals("fixture: the chat is Open", ConversationMode.OPEN, chat.maps.modes[chat.peer])
        assertEquals("fixture: the earlier own key exchange's marker", earlierOwnKex, chat.prefs.ownBootSent)
        val stage = vm.openChatTunnelOffer(chat.peer)
        assertEquals("fixture: the held key exchange is offered as Tunnel", OpenChatTunnelOffer.Stage.OFFERED, stage)
        assertEquals("fixture: nothing paid before Accept", 0, seam.proposalRequests.get())
        return Setup(chat, store, seam, heights, vm, contact, contactRelayKey)
    }

    private suspend fun accept(setup: Setup) {
        setup.vm.acceptOpenChatTunnelOffer(setup.chat.peer)
        awaitIdle(setup.vm)
        assertEquals("fixture: the chat is Tunnel after Accept", ConversationMode.TUNNEL, setup.chat.maps.modes[setup.chat.peer])
        assertTrue("fixture: the offer's Accept pinned the mode", setup.chat.peer in setup.store.explicit)
    }

    /** The contact, answered, sends its relay identity; then three blocks pass and the chat is opened. */
    private suspend fun contactBootThenBlocksAndChatOpen(setup: Setup) {
        setup.chat.route(setup.vm, v3Boot(setup.contact, setup.contactRelayKey))
        awaitIdle(setup.vm)
        assertEquals("fixture: the contact's relay key is bound", setup.contactRelayKey, setup.chat.maps.nostr[setup.chat.peer])
        blocks(setup)
        setup.vm.ensureNostrBootstrapSent(setup.chat.peer)
        awaitIdle(setup.vm)
    }

    /** The block-tick ZBOOT flush (retryPendingTunnelZboots) for three blocks. */
    private suspend fun blocks(setup: Setup) {
        for (height in HandshakeHarness.START_HEIGHT + 1..HandshakeHarness.START_HEIGHT + 3) {
            tick(setup.vm, height)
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

    /** A screen over [store] and [seam] with a wallet that can pay a handshake (the offer's Accept reads it first). */
    private suspend fun screen(
        store: PinStore,
        seam: HandshakeSeam,
        heights: HeightFeed,
    ): ChatViewModel {
        val funded =
            Zc101FakeAccountDataSource(
                syntheticZashiAccount().let {
                    it.copy(unified = it.unified.copy(ironwood = WalletBalance(Zatoshi(1_000_000L), Zatoshi(0), Zatoshi(0))))
                },
            )
        val vm = HandshakeHarness.chatViewModelWith(store.proxy, seam, heights, accountSource = funded)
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
