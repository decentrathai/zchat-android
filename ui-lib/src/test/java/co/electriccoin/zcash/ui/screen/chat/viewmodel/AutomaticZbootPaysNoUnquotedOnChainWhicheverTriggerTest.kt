package co.electriccoin.zcash.ui.screen.chat.viewmodel

import androidx.lifecycle.viewModelScope
import cash.z.ecc.android.sdk.model.WalletBalance
import cash.z.ecc.android.sdk.model.Zatoshi
import co.electriccoin.zcash.ui.common.usecase.Zc101FakeAccountDataSource
import co.electriccoin.zcash.ui.common.usecase.syntheticZashiAccount
import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EKeyPair
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ChatListState
import co.electriccoin.zcash.ui.screen.chat.model.ChatMessage
import co.electriccoin.zcash.ui.screen.chat.model.ChatNoteCopy
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.OpenChatTunnelOffer
import co.electriccoin.zcash.ui.screen.chat.model.PaidAction
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import co.electriccoin.zcash.ui.screen.chat.model.ZMSGProtocol
import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ClaimMarkChat.Companion.kexFrom
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ClaimMarkChat.Companion.relayKey
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.awaitIdle
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.awaitTrue
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.handleKexMemo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * ZC-2830 (high, money-path rule 1; Fable re-review of 47411384c, findings 1 and 2) — in a chat whose Tunnel came from the
 * Open-chat Tunnel offer's Accept, which quoted one transaction (the KEXACK), our relay identity (ZBOOT) may go over the
 * relays or not at all unless the user taps for it. Two automatic triggers still pay it on-chain, 17,000 zat beyond the
 * quote:
 *
 * 1. A late KEXACK: the contact answers our earlier own key exchange (same key) after the Accept; the KEXACK receipt sends
 *    our ZBOOT under QUOTED_IN_SHIELDED, which outside Shielded falls to the standing consent; relays unreachable.
 * 2. The rule chosen at start: a chat open while the chat is still Open starts the sender under the standing consent; the
 *    relay publish waits, the user taps Accept meanwhile, the publish ends with 0 acks and the ZBOOT goes on-chain.
 * 3. Control: the user's own Call tap in the same accepted-offer chat still pays our ZBOOT under its own flow.
 *
 * The fixture is [TunnelOfferAcceptPaysNoUnquotedZbootWithEarlierOwnKexTest]'s (ZC-2826). Every address, key and id is
 * synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AutomaticZbootPaysNoUnquotedOnChainWhicheverTriggerTest {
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

    // ---- 1. A late KEXACK answering our earlier own key exchange ----

    @Test
    fun `Tunnel offer Accept then a late KEXACK to our earlier key exchange - relays unreachable - pays no unquoted ZBOOT`() =
        runBlocking {
            val setup = openChatWithHeldKex(seed = 28300, earlierOwnKex = true)
            accept(setup)
            assertEquals("fixture: the offer's Accept paid its quoted answer (KEXACK)", 1, setup.seam.proposalRequests.get())
            handleKexMemo(setup.vm, kexAckMemo(setup.chat.peer, setup.contact), "synthetic-zc2830-kexack-28300")
            awaitIdle(setup.vm)
            assertEquals(
                "fixture: the KEXACK carried the contact's stored key",
                setup.contact.publicKey,
                setup.chat.prefs.e2ePeerKey[setup.chat.peer],
            )
            blocks(setup)
            assertEquals(
                "the Tunnel offer quoted 1 transaction (the KEXACK) and the chat paid ${setup.seam.proposalRequests.get()}: a " +
                    "late KEXACK answering our earlier key exchange sent our ZBOOT on-chain unquoted (ZC-2830)",
                1,
                setup.seam.proposalRequests.get(),
            )
        }

    // ---- 2. The rule is chosen when the sender starts, not when it pays ----

    @Test
    fun `chat open in Open then Accept while the relay publish waits - 0 acks - pays no unquoted ZBOOT`() =
        runBlocking {
            val gate = CompletableDeferred<Unit>()
            val publishes = AtomicInteger(0)
            val result = NostrChatBridge.PublishResult::class.java.constructors.first { it.parameterCount == 3 }
            NostrChatBridge.registerPublisher { _, _ ->
                if (publishes.incrementAndGet() == 1) gate.await()
                result.newInstance(0, "synthetic-zc2830-event", 0) as NostrChatBridge.PublishResult
            }
            val setup = openChatWithHeldKex(seed = 28302, earlierOwnKex = false)
            setup.chat.maps.nostr[setup.chat.peer] = setup.contactRelayKey

            setup.vm.ensureNostrBootstrapSent(setup.chat.peer)
            awaitTrue { publishes.get() >= 1 }
            assertEquals("fixture: nothing paid while the relay publish waits", 0, setup.seam.proposalRequests.get())

            setup.vm.acceptOpenChatTunnelOffer(setup.chat.peer)
            awaitTrue {
                setup.seam.proposalRequests.get() >= 1 && setup.chat.maps.modes[setup.chat.peer] == ConversationMode.TUNNEL
            }
            // The screen's own work only: the waiting ZBOOT sender stays in the process-wide scope until the gate opens.
            withTimeout(10_000) {
                setup.vm.viewModelScope.coroutineContext.job.children
                    .forEach { it.join() }
            }
            assertEquals("fixture: the offer's Accept paid its quoted answer (KEXACK)", 1, setup.seam.proposalRequests.get())
            assertTrue("fixture: the offer's Accept pinned the mode", setup.chat.peer in setup.store.explicit)

            gate.complete(Unit)
            awaitIdle(setup.vm)
            blocks(setup)
            assertEquals(
                "the Tunnel offer quoted 1 transaction (the KEXACK) and the chat paid ${setup.seam.proposalRequests.get()}: a " +
                    "ZBOOT started under the standing consent while the chat was Open paid on-chain after Accept (ZC-2830)",
                1,
                setup.seam.proposalRequests.get(),
            )
        }

    // ---- 3. Control: the user's own Call tap still pays under its own flow ----

    @Test
    fun `control - Tunnel offer Accept then the user taps Call - relays unreachable - the Call pays our ZBOOT on-chain`() =
        runBlocking {
            val setup = openChatWithHeldKex(seed = 28304, earlierOwnKex = false)
            accept(setup)
            assertEquals("fixture: the offer's Accept paid its quoted answer (KEXACK)", 1, setup.seam.proposalRequests.get())
            setup.vm.ensureNostrBootstrapSent(setup.chat.peer, force = true)
            awaitIdle(setup.vm)
            blocks(setup)
            // ZC-2873 (owner W-262): the Call tap's on-chain ZBOOT is asked with its price first, even under the standing
            // consent; nothing beyond the Accept's quoted answer is paid before Pay.
            assertEquals(
                "the Call tap paid ${setup.seam.proposalRequests.get() - 1} on-chain ZBOOT(s) before its priced question",
                1,
                setup.seam.proposalRequests.get(),
            )
            val question = HandshakeHarness.sendMessageState(setup.vm) as? SendMessageState.NeedsPaidActionConfirmation
            assertEquals(
                "the Call tap opened no priced question for its on-chain ZBOOT (state ${HandshakeHarness.sendMessageState(setup.vm)})",
                PaidAction.RELAY_IDENTITY_RESEND,
                question?.confirmation?.action,
            )
            assertEquals("the Call tap's question quotes one on-chain message", 1, question!!.confirmation.onChainMessages)
            setup.vm.confirmPaidAction()
            awaitIdle(setup.vm)
            blocks(setup)
            assertEquals(
                "a user's Call tap in the accepted-offer chat, answered Pay: the answer plus our ZBOOT on-chain, paid " +
                    "${setup.seam.proposalRequests.get()}",
                2,
                setup.seam.proposalRequests.get(),
            )
        }

    // ---- fixture (as ZC-2826's) ----

    /** [ClaimMarkChat]'s store with the user's pin and the offer record answered here. */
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
        val seam: HandshakeSeam,
        val heights: HeightFeed,
        val vm: ChatViewModel,
        val contact: E2EKeyPair,
        val contactRelayKey: String,
    )

    /**
     * An Open chat holding the contact's paid key exchange, offered as Tunnel. [earlierOwnKex]: an own key exchange went to
     * this contact earlier and was never answered (the own-bootstrap marker is set).
     */
    private suspend fun openChatWithHeldKex(
        seed: Int,
        earlierOwnKex: Boolean,
    ): Setup {
        val chat = ClaimMarkChat(SyntheticUnifiedAddress.mainnet(seed = seed), firstContact = true)
        val store = PinStore(chat)
        chat.maps.modes[chat.peer] = ConversationMode.OPEN
        if (earlierOwnKex) chat.prefs.ownBootSent = true
        val seam = HandshakeSeam(chat.peer)
        val heights = HeightFeed()
        val vm = screen(store, seam, heights)
        val contact = E2EEncryption.generateKeyPair()
        val contactRelayKey = relayKey(seed % 97)

        handleKexMemo(vm, kexFrom(chat.peer, contact, "ZC2830K${seed % 10}"), "synthetic-zc2830-kex-$seed")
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

    /** The contact's signed KEXACK carrying [keys]'s public key, under our own conversation id (as KeyChangeAcceptChat.kexAckMemo). */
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
