package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ChatListState
import co.electriccoin.zcash.ui.screen.chat.model.ChatMessage
import co.electriccoin.zcash.ui.screen.chat.model.ChatNoteCopy
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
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

/**
 * ZC-2878 (high, money-path rule 1; owner W-262 "Ask with price each time") — the fix of ZC-2873 (54c5fbc61) asks the price
 * of a Call or Reconnect tap's on-chain ZBOOT only. When the encryption exchange with the contact is incomplete (we hold
 * our key, not the contact's: isE2EKeyExchangeComplete false), the tap's own key exchange is still paid on-chain silently
 * under the standing consent:
 * - Call (AndroidChat startCall → ensureNostrBootstrapSent(force = true) → startNostrBootstrap → sendKEXMessage, no quote);
 * - Reconnect (reSendOurIdentity → the "torn" arm → startNostrBootstrap(force = true, kexEnded) → launchKexReporting).
 *
 * The rule: such a tap opens a priced question first (Pay / Not now: SendMessageState.NeedsPaidActionConfirmation, its
 * count and price), also with the standing consent on.
 * - (a) nothing is paid before an answer;
 * - (b) the question's on-chain count is what the tap would pay: our KEX, one transaction ([TAP_PAYS]); our ZBOOT does not
 *   go in the same tap, as it waits for the contact's key (sendNostrBootHandshake self-gates);
 * - (c) Not now pays nothing, now or after later blocks and a chat open;
 * - (d) Pay pays exactly the quoted count, once (later blocks and a chat open pay nothing more).
 * In a Shielded chat and in a Tunnel chat (no contact relay key, the relays unreachable: no publisher).
 *
 * GUARDS (green at HEAD and after the fix): an Open chat's Call and Reconnect taps ask nothing and pay nothing; our own
 * address pays nothing and is asked nothing; the automatic (non-tap) path is unchanged: a chat open under the standing
 * consent with the exchange incomplete pays our one KEX with no question.
 *
 * The fixture is [CallAndReconnectAskWithPriceBeforePayingOnChainTest]'s ([ClaimMarkChat], its pin store, the height feed),
 * without the contact's key or relay key. Every address, key and id is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ACallOrReconnectTapAsksWithPriceBeforePayingItsOwnKeyExchangeTest {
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

    // ---- Call, Shielded ----

    @Test
    fun `cs-a - Call tap - Shielded - exchange incomplete - nothing paid before an answer`() =
        runBlocking { nothingPaidBeforeAnAnswer(incomplete(ConversationMode.VAULT, 287801), Tap.CALL) }

    @Test
    fun `cs-b - Call tap - Shielded - a priced question quotes what the tap pays`() =
        runBlocking { questionQuotesWhatTheTapPays(incomplete(ConversationMode.VAULT, 287802), Tap.CALL) }

    @Test
    fun `cs-c - Call tap - Shielded - Not now pays nothing, now or after blocks and a chat open`() =
        runBlocking { notNowPaysNothing(incomplete(ConversationMode.VAULT, 287803), Tap.CALL) }

    @Test
    fun `cs-d - Call tap - Shielded - Pay pays exactly the quoted count, once`() =
        runBlocking { payPaysTheQuoteOnce(incomplete(ConversationMode.VAULT, 287804), Tap.CALL) }

    // ---- Call, Tunnel ----

    @Test
    fun `ct-a - Call tap - Tunnel - exchange incomplete - nothing paid before an answer`() =
        runBlocking { nothingPaidBeforeAnAnswer(incomplete(ConversationMode.TUNNEL, 287811), Tap.CALL) }

    @Test
    fun `ct-b - Call tap - Tunnel - a priced question quotes what the tap pays`() =
        runBlocking { questionQuotesWhatTheTapPays(incomplete(ConversationMode.TUNNEL, 287812), Tap.CALL) }

    @Test
    fun `ct-c - Call tap - Tunnel - Not now pays nothing, now or after blocks and a chat open`() =
        runBlocking { notNowPaysNothing(incomplete(ConversationMode.TUNNEL, 287813), Tap.CALL) }

    @Test
    fun `ct-d - Call tap - Tunnel - Pay pays exactly the quoted count, once`() =
        runBlocking { payPaysTheQuoteOnce(incomplete(ConversationMode.TUNNEL, 287814), Tap.CALL) }

    // ---- Reconnect, Shielded ----

    @Test
    fun `ks-a - Reconnect tap - Shielded - exchange incomplete - nothing paid before an answer`() =
        runBlocking { nothingPaidBeforeAnAnswer(incomplete(ConversationMode.VAULT, 287821), Tap.RECONNECT) }

    @Test
    fun `ks-b - Reconnect tap - Shielded - a priced question quotes what the tap pays`() =
        runBlocking { questionQuotesWhatTheTapPays(incomplete(ConversationMode.VAULT, 287822), Tap.RECONNECT) }

    @Test
    fun `ks-c - Reconnect tap - Shielded - Not now pays nothing, now or after blocks and a chat open`() =
        runBlocking { notNowPaysNothing(incomplete(ConversationMode.VAULT, 287823), Tap.RECONNECT) }

    @Test
    fun `ks-d - Reconnect tap - Shielded - Pay pays exactly the quoted count, once`() =
        runBlocking { payPaysTheQuoteOnce(incomplete(ConversationMode.VAULT, 287824), Tap.RECONNECT) }

    // ---- Reconnect, Tunnel ----

    @Test
    fun `kt-a - Reconnect tap - Tunnel - exchange incomplete - nothing paid before an answer`() =
        runBlocking { nothingPaidBeforeAnAnswer(incomplete(ConversationMode.TUNNEL, 287831), Tap.RECONNECT) }

    @Test
    fun `kt-b - Reconnect tap - Tunnel - a priced question quotes what the tap pays`() =
        runBlocking { questionQuotesWhatTheTapPays(incomplete(ConversationMode.TUNNEL, 287832), Tap.RECONNECT) }

    @Test
    fun `kt-c - Reconnect tap - Tunnel - Not now pays nothing, now or after blocks and a chat open`() =
        runBlocking { notNowPaysNothing(incomplete(ConversationMode.TUNNEL, 287833), Tap.RECONNECT) }

    @Test
    fun `kt-d - Reconnect tap - Tunnel - Pay pays exactly the quoted count, once`() =
        runBlocking { payPaysTheQuoteOnce(incomplete(ConversationMode.TUNNEL, 287834), Tap.RECONNECT) }

    // ---- GUARDS ----

    @Test
    fun `GUARD - Open chat - Call tap asks nothing and pays nothing`() =
        runBlocking { asksNothingPaysNothing(incomplete(ConversationMode.OPEN, 287841), Tap.CALL, "an Open chat") }

    @Test
    fun `GUARD - Open chat - Reconnect tap asks nothing and pays nothing`() =
        runBlocking { asksNothingPaysNothing(incomplete(ConversationMode.OPEN, 287842), Tap.RECONNECT, "an Open chat") }

    @Test
    fun `GUARD - own address - Call tap asks nothing and pays nothing`() =
        runBlocking { asksNothingPaysNothing(incomplete(ConversationMode.VAULT, 287843, self = true), Tap.CALL, "our own address") }

    @Test
    fun `GUARD - own address - Reconnect tap asks nothing and pays nothing`() =
        runBlocking {
            asksNothingPaysNothing(incomplete(ConversationMode.VAULT, 287844, self = true), Tap.RECONNECT, "our own address")
        }

    @Test
    fun `GUARD - automatic - a chat open under the standing consent pays our one KEX with no question, Shielded`() =
        runBlocking { automaticChatOpenUnchanged(incomplete(ConversationMode.VAULT, 287851)) }

    @Test
    fun `GUARD - automatic - a chat open under the standing consent pays our one KEX with no question, Tunnel`() =
        runBlocking { automaticChatOpenUnchanged(incomplete(ConversationMode.TUNNEL, 287852)) }

    // ---- cases ----

    private enum class Tap(
        val label: String,
    ) {
        CALL("Call"),
        RECONNECT("Reconnect"),
    }

    private suspend fun nothingPaidBeforeAnAnswer(
        setup: Setup,
        tap: Tap,
    ) {
        tap(setup, tap)
        settle(setup)
        val paid = setup.chat.proposals()
        assertEquals(
            "the ${tap.label} tap paid $paid on-chain transaction(s) (its own key exchange) under the standing consent " +
                "before any answer, ${setup.mode} chat, exchange incomplete (state ${state(setup)}) (ZC-2878, W-262)",
            0,
            paid,
        )
    }

    private suspend fun questionQuotesWhatTheTapPays(
        setup: Setup,
        tap: Tap,
    ) {
        tap(setup, tap)
        val quoted = questionFirst(setup, tap)
        assertEquals(
            "the ${tap.label} tap's question quotes $quoted on-chain transaction(s); the tap pays $TAP_PAYS (our KEX) " +
                "(ZC-2878)",
            TAP_PAYS,
            quoted,
        )
    }

    private suspend fun notNowPaysNothing(
        setup: Setup,
        tap: Tap,
    ) {
        tap(setup, tap)
        questionFirst(setup, tap)
        setup.vm.dismissPaidAction()
        awaitIdle(setup.vm)
        settle(setup)
        assertEquals("Not now on the ${tap.label} tap's question paid ${setup.chat.proposals()}", 0, setup.chat.proposals())
        chatOpen(setup)
        settle(setup)
        assertEquals(
            "after Not now on the ${tap.label} tap's question, later blocks and a chat open paid ${setup.chat.proposals()}",
            0,
            setup.chat.proposals(),
        )
    }

    private suspend fun payPaysTheQuoteOnce(
        setup: Setup,
        tap: Tap,
    ) {
        tap(setup, tap)
        val quoted = questionFirst(setup, tap)
        setup.vm.confirmPaidAction()
        awaitIdle(setup.vm)
        settle(setup)
        assertEquals(
            "Pay on the ${tap.label} tap's question of $quoted paid ${setup.chat.proposals()}",
            quoted,
            setup.chat.proposals(),
        )
        chatOpen(setup)
        settle(setup)
        assertEquals(
            "after Pay on the ${tap.label} tap's question of $quoted, later blocks and a chat open paid " +
                "${setup.chat.proposals()} in all",
            quoted,
            setup.chat.proposals(),
        )
    }

    private suspend fun asksNothingPaysNothing(
        setup: Setup,
        tap: Tap,
        what: String,
    ) {
        tap(setup, tap)
        settle(setup)
        assertEquals("the ${tap.label} tap to $what paid ${setup.chat.proposals()}", 0, setup.chat.proposals())
        assertFalse(
            "the ${tap.label} tap to $what opened a price question (state ${state(setup)})",
            state(setup) is SendMessageState.NeedsPaidActionConfirmation,
        )
    }

    private suspend fun automaticChatOpenUnchanged(setup: Setup) {
        chatOpen(setup)
        settle(setup)
        assertFalse(
            "a chat open (automatic, under the standing consent) opened a price question (state ${state(setup)})",
            state(setup) is SendMessageState.NeedsPaidActionConfirmation,
        )
        assertEquals(
            "a chat open under the standing consent with the exchange incomplete paid ${setup.chat.proposals()}, not our one KEX",
            1,
            setup.chat.proposals(),
        )
    }

    // ---- steps ----

    private suspend fun tap(
        setup: Setup,
        tap: Tap,
    ) {
        when (tap) {
            Tap.CALL -> setup.vm.ensureNostrBootstrapSent(setup.chat.peer, force = true)
            Tap.RECONNECT -> setup.vm.reSendOurIdentity(setup.chat.peer)
        }
        awaitIdle(setup.vm)
    }

    /** The chat opens (AndroidChatDetail's LaunchedEffect: the bootstrap, not forced). */
    private suspend fun chatOpen(setup: Setup) {
        setup.vm.ensureNostrBootstrapSent(setup.chat.peer)
        awaitIdle(setup.vm)
    }

    private fun state(setup: Setup): SendMessageState = setup.vm.sendMessageState.value

    /** After a tap: nothing paid, a priced question open; returns its on-chain count (at least one). */
    private suspend fun questionFirst(
        setup: Setup,
        tap: Tap,
    ): Int {
        settle(setup)
        val paid = setup.chat.proposals()
        assertEquals(
            "the ${tap.label} tap paid $paid on-chain transaction(s) (its own key exchange) under the standing consent " +
                "before any priced question, ${setup.mode} chat, exchange incomplete (state ${state(setup)}) (ZC-2878, W-262)",
            0,
            paid,
        )
        val question = (state(setup) as? SendMessageState.NeedsPaidActionConfirmation)?.confirmation
        assertNotNull(
            "the ${tap.label} tap whose key exchange can only go on-chain opened no priced question (state ${state(setup)}) " +
                "(ZC-2878)",
            question,
        )
        assertTrue("the ${tap.label} question names no on-chain count: $question", question!!.onChainMessages >= 1)
        assertTrue("the ${tap.label} question names no price: $question", question.totalCost.value > 0L)
        return question.onChainMessages
    }

    // ---- fixture ----

    /** [ClaimMarkChat]'s store with the pin, the mode-change guard, the moved mark and the chat list (as ZC-2873's test). */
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
        val mode: ConversationMode,
    )

    /**
     * A chat in [mode], not pinned, with our E2E key for the contact and not theirs (the exchange incomplete: no KEX of ours
     * sent, no KEXACK settled), no contact relay key, the standing consent given, the relays unreachable (no publisher).
     * [self]: the address is one of our own.
     */
    private suspend fun incomplete(
        mode: ConversationMode,
        seed: Int,
        self: Boolean = false,
    ): Setup {
        val chat = ClaimMarkChat(SyntheticUnifiedAddress.mainnet(seed = seed), firstContact = false)
        val store = MarkStore(chat)
        chat.maps.modes[chat.peer] = mode
        if (self) chat.prefs.selfAddresses += chat.peer
        val heights = HeightFeed()
        val vm = screen(store, chat.seam, heights)

        assertTrue("fixture: the standing consent is given", chat.prefs.consent)
        assertFalse("fixture: the chat is not pinned", chat.peer in store.explicit)
        assertNotNull("fixture: we hold our E2E key for the contact", chat.prefs.ourKeyStore[chat.peer])
        assertNull("fixture: we hold no key of the contact (exchange incomplete)", chat.prefs.e2ePeerKey[chat.peer])
        assertFalse("fixture: our KEX was not sent", chat.prefs.ownBootSent)
        assertNull("fixture: no contact relay key", chat.maps.nostr[chat.peer])
        assertEquals("fixture: nothing paid yet", 0, chat.proposals())
        return Setup(chat, store, heights, vm, mode)
    }

    /** Three blocks land (a send waiting for a block goes on), then up to [SETTLE_MS] for a payment. */
    private suspend fun settle(setup: Setup) {
        repeat(3) {
            setup.heights.advance()
            awaitIdle(setup.vm)
        }
        withTimeoutOrNull(SETTLE_MS) { while (setup.chat.proposals() < 2) delay(POLL_MS) }
        awaitIdle(setup.vm)
    }

    /** A screen over [store] and [seam] with the bootstrap paths' fields wired (as ClaimMarkChat.viewModel). */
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
        /** What a tap with the exchange incomplete pays: our KEX (our ZBOOT waits for the contact's key). */
        const val TAP_PAYS = 1
        const val SETTLE_MS = 2_000L
        const val POLL_MS = 10L

        val EnglishCopy =
            ChatNoteCopy { id, args ->
                val text = ChatResourceText.english(id)
                if (args.isEmpty()) text else String.format(text, *args)
            }
    }
}
