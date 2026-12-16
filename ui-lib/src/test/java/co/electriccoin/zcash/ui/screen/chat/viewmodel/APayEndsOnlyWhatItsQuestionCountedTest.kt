package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.AutomaticSetupKind
import co.electriccoin.zcash.ui.screen.chat.model.AutomaticSetupQueue
import co.electriccoin.zcash.ui.screen.chat.model.ChatListState
import co.electriccoin.zcash.ui.screen.chat.model.ChatMessage
import co.electriccoin.zcash.ui.screen.chat.model.ChatNoteCopy
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.QueuedAutomaticSetup
import co.electriccoin.zcash.ui.screen.chat.model.QuotedChatSetup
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Fable and GPT reviews of 1c4a6181f (FABLE_REVIEW_1c4a6181f.md, gpt-rotateprice3/GPT_REVIEW_1c4a6181f.md). Money-path
 * rule 1: a Pay releases only what its question counted. Owner W-262: a Call or Reconnect tap's on-chain setup is paid
 * only on an answer that named its count and price; ZC-1352: a withdrawn setup stays withdrawn until the user's own Pay.
 * The fixture is the one of HoldsSurviveAnyNumberOfDeclinesAndAFailedReadTest (copied: it is private there), with a
 * quoted-leg store, a marker write that can fail, and a seam whose first proposal waits for a block.
 *
 * ZC-2918 (high) — a tap's Pay on a one-message ZBOOT question also ends the contact's KEXACK hold and its declined mark:
 * - p1: Reconnect, Cancel, the contact's same-key KEX unanswered, Reconnect, Pay: a chat open pays no KEXACK (one paid);
 * - p2: a KEXACK declined on an Allow question (the standing consent on later), Reconnect, Pay: the mark still asks.
 * ZC-2919 — w1: a Call tap's KEX (its quoted leg) passed its gate and lifted the withdrawal, then waits for a block; the
 *   first message is deleted meanwhile (withdrawn again): the retry neither lifts it again nor pays.
 * ZC-2920 — c1: Cancel on a Call tap's KEX question, a second tap, Pay: our ZBOOT stays held but is not left dismissed
 *   (its own priced question is offered in this session).
 * ZC-2921 — m1: Reconnect, Pay, another sender in flight (the Pay's sender exits at once) and the store does not save the
 *   put-back marker: after a restart a block or chat open pays nothing under the standing consent.
 * ZC-2922 — s1: our KEXACK declined (Not now) and then tap-held (Cancel), stored, a restart, the banner's Accept ends the
 *   hold (endHoldOnly): the declined mark survives and still asks.
 *
 * Every address, key and id is synthetic; no assertion prints a key or an address.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class APayEndsOnlyWhatItsQuestionCountedTest {
    private val sendScopes = SendHarnessScopes()
    private val scheduler = TestCoroutineScheduler()

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher(scheduler))
        endProcess()
        NostrChatBridge.unregisterPublisher()
        ClaimMarkChat.clearTunnelQueue()
        inFlight().clear()
    }

    @After
    fun tearDown() {
        inFlight().clear()
        NostrChatBridge.unregisterPublisher()
        ClaimMarkChat.clearTunnelQueue()
        sendScopes.close()
        Dispatchers.resetMain()
        endProcess()
    }

    // ---- ZC-2918 ----

    @Test
    fun `p1 - ZC-2918 - Reconnect, Cancel, the contact's same-key KEX, Reconnect, Pay - a chat open pays no KEXACK`() =
        runBlocking {
            val setup = complete(seed = 291801)
            tap(setup, Tap.RECONNECT)
            settle(setup)
            assertNotNull("fixture: the Reconnect tap opened no ZBOOT question (state ${kind(setup)})", question(setup))
            setup.vm.dismissPaidAction()
            awaitIdle(setup.vm)
            sameKeyKexUnanswered(setup)
            tap(setup, Tap.RECONNECT)
            settle(setup)
            assertEquals("fixture: the second Reconnect tap paid before its question", 0, setup.seam.proposalRequests.get())
            val asked = question(setup)
            assertNotNull("fixture: the second Reconnect tap opened no ZBOOT question (state ${kind(setup)})", asked)
            assertEquals("fixture: the ZBOOT question quotes", 1, asked!!.onChainMessages)
            setup.vm.confirmPaidAction()
            awaitIdle(setup.vm)
            settle(setup)
            assertEquals("fixture: Pay on the ZBOOT question of 1 did not pay its ZBOOT", 1, setup.seam.proposalRequests.get())
            chatOpen(setup)
            settle(setup)
            assertFalse(
                "Pay on a one-message ZBOOT question ended our KEXACK's tap hold too: the next chat open answered the contact's " +
                    "same-key KEX on-chain under the standing consent, outside that quote (ZC-2918)",
                setup.prefs.sentKexAck.containsKey(setup.peer),
            )
            assertEquals(
                "Pay on a one-message ZBOOT question was followed by ${setup.seam.proposalRequests.get()} paid after a chat open " +
                    "(ZC-2918)",
                1,
                setup.seam.proposalRequests.get(),
            )
        }

    @Test
    fun `p2 - ZC-2918 - a KEXACK declined on an Allow question, Reconnect, Pay on the ZBOOT question - the mark still asks`() =
        runBlocking {
            val setup = complete(seed = 291802)
            val kexAck = QueuedAutomaticSetup(AutomaticSetupKind.KEXACK, setup.peer)
            // Not now on an earlier Allow question (a stored mark); the standing consent was turned on later.
            setup.prefs.declinedSetups += "KEXACK\t${setup.peer}\t"
            assertTrue("fixture: the declined KEXACK does not ask", AutomaticSetupQueue.asksUnderConsent(kexAck, setup.store.proxy))
            sameKeyKexUnanswered(setup)
            tap(setup, Tap.RECONNECT)
            settle(setup)
            assertEquals("fixture: the Reconnect tap paid before its question", 0, setup.seam.proposalRequests.get())
            val asked = question(setup)
            assertNotNull("fixture: the Reconnect tap opened no ZBOOT question (state ${kind(setup)})", asked)
            assertEquals("fixture: the ZBOOT question quotes", 1, asked!!.onChainMessages)
            setup.vm.confirmPaidAction()
            awaitIdle(setup.vm)
            settle(setup)
            assertTrue(
                "Pay on a one-message ZBOOT question erased our KEXACK's declined mark (an Allow question's Not now), which " +
                    "that question never counted: it no longer asks under the standing consent (ZC-2918)",
                AutomaticSetupQueue.asksUnderConsent(kexAck, setup.store.proxy),
            )
            chatOpen(setup)
            settle(setup)
            assertFalse(
                "after Pay on the ZBOOT question, a chat open paid the declined KEXACK under the standing consent (ZC-2918)",
                setup.prefs.sentKexAck.containsKey(setup.peer),
            )
        }

    // ---- ZC-2919 ----

    @Test
    fun `w1 - ZC-2919 - a tap's KEX lifted the withdrawal and waits for a block, a new withdrawal - the retry pays nothing`() =
        runBlocking {
            // The first proposal finds the funds still confirming; the first message is deleted while it waits.
            val setup =
                incomplete(seed = 291901, failFirstWith = HandshakeHarness.stillConfirming()) { chat ->
                    chat.prefs.setupWithdrawn += chat.peer
                }
            setup.prefs.setupWithdrawn += setup.peer
            // A confirmed question's Pay covered our KEX (the quoted leg): the tap pays it on that answer, no question.
            setup.store.quoted[setup.peer] = QuotedChatSetup(kex = QUOTED_KEX_LEG).encode()
            // The Call tap (not awaited idle: its KEX sender stays busy while it waits for the block).
            setup.vm.ensureNostrBootstrapSent(setup.peer, force = true)
            assertTrue(
                "fixture: the tap's KEX never reached its first proposal",
                withTimeoutOrNull(SETTLE_MS) {
                    while (setup.seam.proposalRequests.get() < 1) delay(POLL_MS)
                    true
                } == true,
            )
            assertTrue(
                "fixture: the first message's deletion during the wait was not written",
                setup.peer in setup.prefs.setupWithdrawn,
            )
            assertTrue(
                "fixture: the tap's KEX does not wait for a block",
                withTimeoutOrNull(SETTLE_MS) {
                    while (!setup.heights.isWaiting()) delay(POLL_MS)
                    true
                } == true,
            )
            settle(setup)
            assertTrue(
                "a withdrawal written while the tap's KEX waited for a block was lifted again by its retry: the tap's lift is " +
                    "not one-shot (ZC-2919, ZC-1352)",
                setup.peer in setup.prefs.setupWithdrawn,
            )
            assertEquals(
                "after the first message was deleted during the block wait, the tap's retry paid " +
                    "${setup.seam.proposalRequests.get() - 1} KEX of the withdrawn setup (ZC-2919)",
                1,
                setup.seam.proposalRequests.get(),
            )
        }

    // ---- ZC-2920 ----

    @Test
    fun `c1 - ZC-2920 - Cancel on a Call tap's KEX question, a second tap, Pay - our ZBOOT is held, not dismissed`() =
        runBlocking {
            val setup = incomplete(seed = 292001)
            tap(setup, Tap.CALL)
            assertNotNull("fixture: the Call tap opened no price question (state ${kind(setup)})", question(setup))
            setup.vm.dismissPaidAction()
            awaitIdle(setup.vm)
            val zboot = QueuedAutomaticSetup(AutomaticSetupKind.ZBOOT, setup.peer)
            assertTrue("fixture: the Cancel did not dismiss our ZBOOT", zboot in AutomaticSetupQueue.dismissed)
            tap(setup, Tap.CALL)
            settle(setup)
            val asked = question(setup)
            assertNotNull("fixture: the second Call tap opened no price question (state ${kind(setup)})", asked)
            assertEquals("fixture: the second Call tap's KEX question quotes", 1, asked!!.onChainMessages)
            setup.vm.confirmPaidAction()
            awaitIdle(setup.vm)
            settle(setup)
            assertTrue(
                "fixture: the KEX Pay left our ZBOOT unheld (ZC-2900)",
                AutomaticSetupQueue.asksUnderConsent(zboot, setup.store.proxy),
            )
            assertFalse(
                "after an earlier Cancel, the KEX Pay left our ZBOOT dismissed: its own priced question is not offered in this " +
                    "session (ZC-2920)",
                zboot in AutomaticSetupQueue.dismissed,
            )
        }

    // ---- ZC-2921 ----

    @Test
    fun `m1 - ZC-2921 - Reconnect, Pay, its sender exits early, the put-back marker not saved - after a restart nothing paid`() =
        runBlocking {
            val setup = complete(seed = 292101)
            deliverOverRelays(setup, 292101)
            tap(setup, Tap.RECONNECT)
            settle(setup)
            assertEquals("fixture: the Reconnect tap built before its question", 0, setup.seam.proposalRequests.get())
            assertNotNull("fixture: the Reconnect tap opened no question (state ${kind(setup)})", question(setup))
            // Another ZBOOT sender of this contact is in flight: the Pay's own sender exits at once; the store does not
            // save the marker it puts back (the commit reports false).
            inFlight() += setup.peer
            setup.store.markerWritesFail = true
            setup.vm.confirmPaidAction()
            awaitIdle(setup.vm)
            settle(setup)
            setup.store.markerWritesFail = false
            assertEquals("fixture: the Pay's sender built while another was in flight", 0, setup.seam.proposalRequests.get())
            assertTrue(
                "the Reconnect Pay's sender exited because another sender was in flight, and the delivered-identity marker " +
                    "of this contact is gone after the Pay (ZC-2923)",
                setup.maps.sentNostrBoot.containsKey(setup.peer),
            )
            // The other sender ends having written nothing; the process ends.
            inFlight() -= setup.peer
            val after = restart(setup)
            blocksAndChatOpen(after)
            assertEquals(
                "after the Reconnect Pay's sender exited early and its put-back marker was not saved, a restart let a block or " +
                    "chat open pay ${after.seam.proposalRequests.get()} re-delivery of our identity under the standing consent, " +
                    "outside that answer (ZC-2921)",
                0,
                after.seam.proposalRequests.get(),
            )
        }

    // ---- ZC-2922 ----

    @Test
    fun `s1 - ZC-2922 - KEXACK Not now, then a tap Cancel, a restart, the Accept ends the hold - the decline still asks`() {
        val peer = SyntheticUnifiedAddress.mainnet(seed = 292201)
        val prefs = HandshakePrefs(peer).proxy
        val kexAck = QueuedAutomaticSetup(AutomaticSetupKind.KEXACK, peer)
        AutomaticSetupQueue.load(prefs)
        // Not now on an Allow question that counted our KEXACK.
        AutomaticSetupQueue.queued += kexAck
        AutomaticSetupQueue.decline(prefs)
        // Cancel on a later tap question holds it too.
        AutomaticSetupQueue.holdTapSetups(listOf(kexAck), prefs)
        assertTrue("fixture: the declined and held KEXACK does not ask", AutomaticSetupQueue.asksUnderConsent(kexAck, prefs))
        // A restart: the store is read back.
        endProcess()
        // The banner's priced Accept ends the tap hold only.
        AutomaticSetupQueue.endHoldOnly(kexAck, prefs)
        assertTrue(
            "a KEXACK declined (Not now) and then tap-held was stored as a hold only: after a restart the Accept's endHoldOnly " +
                "erased the older decline, and it no longer asks under the standing consent (ZC-2922)",
            AutomaticSetupQueue.asksUnderConsent(kexAck, prefs),
        )
    }

    // ---- steps ----

    private enum class Tap {
        CALL,
        RECONNECT,
    }

    private suspend fun tap(
        setup: Setup,
        tap: Tap,
    ) {
        when (tap) {
            Tap.CALL -> setup.vm.ensureNostrBootstrapSent(setup.peer, force = true)
            Tap.RECONNECT -> setup.vm.reSendOurIdentity(setup.peer)
        }
        awaitIdle(setup.vm)
    }

    /** The chat opens (AndroidChatDetail: the bootstrap, not forced, and the responder's key-reply retry). */
    private suspend fun chatOpen(setup: Setup) {
        setup.vm.ensureNostrBootstrapSent(setup.peer)
        awaitIdle(setup.vm)
        setup.vm.retryKexAckIfResponder(setup.peer)
        awaitIdle(setup.vm)
    }

    /** The contact sent a KEX with the key we already hold, and we never answered it (an owed KEXACK). */
    private fun sameKeyKexUnanswered(setup: Setup) {
        val key = setup.prefs.e2ePeerKey.getValue(setup.peer)
        setup.prefs.receivedKex[setup.peer] = key
        setup.prefs.receivedKexConvId[setup.peer] = HandshakeHarness.CONV_ID
        assertFalse("fixture: our KEXACK was sent already", setup.prefs.sentKexAck.containsKey(setup.peer))
    }

    private fun state(setup: Setup): SendMessageState = setup.vm.sendMessageState.value

    /** The state's kind only (its fields may name amounts; never keys or addresses). */
    private fun kind(setup: Setup): String = state(setup).javaClass.simpleName

    private fun question(setup: Setup) = (state(setup) as? SendMessageState.NeedsPaidActionConfirmation)?.confirmation

    /** Three blocks, each with the block retry (retryPendingTunnelZboots), then a chat open, then [settle]. */
    private suspend fun blocksAndChatOpen(setup: Setup) {
        repeat(3) {
            setup.heights.advance()
            awaitIdle(setup.vm)
            val tip = setup.heights.height.value!!
            tick(setup.vm, tip.value)
            awaitIdle(setup.vm)
        }
        chatOpen(setup)
        settle(setup)
    }

    /** Three blocks land, then up to [SETTLE_MS] for a payment. */
    private suspend fun settle(setup: Setup) {
        repeat(3) {
            setup.heights.advance()
            awaitIdle(setup.vm)
        }
        withTimeoutOrNull(SETTLE_MS) { while (setup.seam.proposalRequests.get() < 2) delay(POLL_MS) }
        awaitIdle(setup.vm)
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

    /** A restart: the process state goes (the question's sets and its "read" flag included), a new screen over the store. */
    private suspend fun restart(setup: Setup): Setup {
        endProcess()
        NostrChatBridge.unregisterPublisher()
        val heights = HeightFeed()
        return Setup(setup.chat, setup.store, heights, setup.seam, screenOf(setup.store, setup.seam, heights))
    }

    private fun endProcess() {
        LedgerProcess.reset()
        AutoSpendVm.setHistoryRead(true)
        AutomaticSetupQueue.clearAll()
        for (field in AutomaticSetupQueue::class.java.declaredFields) {
            field.isAccessible = true
            (runCatching { field.get(AutomaticSetupQueue) }.getOrNull() as? AtomicBoolean)?.set(false)
        }
    }

    /** ChatViewModel's process-wide ZBOOT in-flight claims (one per contact). */
    @Suppress("UNCHECKED_CAST")
    private fun inFlight(): MutableSet<String> =
        ChatViewModel::class.java
            .getDeclaredField("nostrBootInFlight")
            .apply { isAccessible = true }
            .get(null) as MutableSet<String>

    // ---- fixture (as HoldsSurviveAnyNumberOfDeclinesAndAFailedReadTest) ----

    /**
     * [ClaimMarkChat]'s store with the pin, the moved mark, the rotation index, per-contact own-boot marks and ids; the
     * quoted legs ([quoted]); and (ZC-2921) a delivered-identity marker write the store does not save while
     * [markerWritesFail] (a clear still saves).
     */
    private class MarkStore(
        val chat: ClaimMarkChat,
    ) {
        val explicit: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val moved: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val rotation = AtomicInteger(0)
        val ownBoot = ConcurrentHashMap<String, Boolean>()
        val quoted = ConcurrentHashMap<String, String>()

        @Volatile var markerWritesFail = false
        val refusedMarkerWrites = AtomicInteger(0)

        /** Each chat's conversation id (the fixture contact's is HandshakeHarness.CONV_ID). */
        val convs = ConcurrentHashMap<String, String>().apply { put(chat.peer, HandshakeHarness.CONV_ID) }

        val proxy: ZchatPreferences =
            Proxy.newProxyInstance(ZchatPreferences::class.java.classLoader, arrayOf(ZchatPreferences::class.java)) { p, method, args ->
                val a = args ?: emptyArray()
                val other = (a.getOrNull(0) as? String)?.takeIf { it != chat.peer && convs.containsKey(it) }
                when {
                    method.name == "hashCode" -> System.identityHashCode(p)
                    method.name == "equals" -> p === a.getOrNull(0)
                    method.name == "toString" -> "MarkStore"
                    other != null &&
                        method.name in
                        setOf("ownConversationId", "ownConversationIdForStart", "getConversationId") -> convs.getValue(other)
                    other != null &&
                        method.name in
                        setOf("getOrCreateConversationId", "getOrCreateConversationIdForMessage") -> convs.getValue(other) to false
                    method.name == "getPeerByConversationId" -> convs.entries.firstOrNull { it.value == a[0] }?.key
                    method.name == "isConversationModeExplicit" -> a[0] in explicit
                    method.name == "setConversationModeExplicit" -> {
                        explicit += a[0] as String
                        typed(method)
                    }
                    method.name == "clearConversationModeExplicit" -> {
                        explicit -= a[0] as String
                        typed(method)
                    }
                    method.name == "advancePeerModeChangeSince" -> true
                    method.name == "getModeSwitchRecord" -> ZchatPreferences.ModeSwitchRecord(0L, a[0] in moved)
                    method.name == "setModeMovedToPaidByPeer" -> {
                        if (a[1] as Boolean) moved += a[0] as String else moved -= a[0] as String
                        typed(method)
                    }
                    method.name == "getNostrRotationIndex" -> rotation.get()
                    method.name == "setNostrRotationIndex" -> {
                        rotation.set(a[0] as Int)
                        typed(method)
                    }
                    method.name == "isOwnBootSent" -> ownBoot[a[0] as String] ?: false
                    method.name == "setOwnBootSent" -> {
                        ownBoot[a[0] as String] = a[1] as Boolean
                        typed(method)
                    }
                    method.name == "getAllPeerToConvIdMappings" -> HashMap(convs)
                    method.name == "getQuotedChatSetup" -> quoted[a[0] as String]
                    method.name == "getQuotedChatSetupPeers" -> HashSet(quoted.keys)
                    method.name == "setQuotedChatSetup" -> {
                        val value = a[1] as String?
                        if (value == null) quoted.remove(a[0] as String) else quoted[a[0] as String] = value
                        typed(method)
                    }
                    method.name == "setSentNostrBootPubkey" && markerWritesFail && a.getOrNull(1) != null -> {
                        refusedMarkerWrites.incrementAndGet()
                        typed(method, ok = false)
                    }
                    else ->
                        try {
                            method.invoke(chat.store, *a)
                        } catch (e: InvocationTargetException) {
                            throw e.targetException
                        }
                }
            } as ZchatPreferences

        private fun typed(
            method: Method,
            ok: Boolean = true,
        ): Any? = if (method.returnType == java.lang.Boolean.TYPE) ok else null
    }

    private class Setup(
        val chat: ClaimMarkChat,
        val store: MarkStore,
        val heights: HeightFeed,
        val seam: HandshakeSeam,
        val vm: ChatViewModel,
    ) {
        val peer: String get() = chat.peer
        val prefs: HandshakePrefs get() = chat.prefs
        val maps: ClaimMarkMaps get() = chat.maps
    }

    private suspend fun base(
        seed: Int,
        failFirstWith: Exception? = null,
        onFirstAttempt: ((ClaimMarkChat) -> Unit)? = null,
    ): Setup {
        val chat = ClaimMarkChat(SyntheticUnifiedAddress.mainnet(seed = seed), firstContact = false)
        val store = MarkStore(chat)
        chat.maps.modes[chat.peer] = ConversationMode.TUNNEL
        val heights = HeightFeed()
        val seam =
            HandshakeSeam(
                chat.peer,
                failFirstProposalWith = failFirstWith,
                onFirstAttempt = onFirstAttempt?.let { hook -> { hook(chat) } },
            )
        assertTrue("fixture: the standing consent is given", chat.prefs.consent)
        // A first proposal that waits for a block needs funds still confirming (the shortfall reads as transient).
        val pending = if (failFirstWith != null) CONFIRMING_ZATOSHI else 0L
        return Setup(chat, store, heights, seam, screenOf(store, seam, heights, pending))
    }

    /** A Tunnel with our E2E key and not the contact's (no KEX of ours sent), no relay key, the relays unreachable. */
    private suspend fun incomplete(
        seed: Int,
        failFirstWith: Exception? = null,
        onFirstAttempt: ((ClaimMarkChat) -> Unit)? = null,
    ): Setup =
        base(seed, failFirstWith, onFirstAttempt).also { setup ->
            assertFalse("fixture: the exchange is incomplete", setup.prefs.e2ePeerKey.containsKey(setup.peer))
            assertFalse("fixture: no contact relay key", setup.maps.nostr.containsKey(setup.peer))
        }

    /** A Tunnel we started, the exchange complete, our KEX sent, our ZBOOT never delivered, no relay key. */
    private suspend fun complete(seed: Int): Setup =
        base(seed).also { setup ->
            setup.store.ownBoot[setup.peer] = true
            setup.prefs.e2ePeerKey[setup.peer] = E2EEncryption.generateKeyPair().publicKey
            assertFalse("fixture: no contact relay key", setup.maps.nostr.containsKey(setup.peer))
            assertFalse("fixture: our ZBOOT was never delivered", setup.maps.sentNostrBoot.containsKey(setup.peer))
        }

    /** The relays took our current identity earlier (the delivered marker set); then the relay key gone, no relays. */
    private suspend fun deliverOverRelays(
        setup: Setup,
        seed: Int,
    ) {
        setup.maps.nostr[setup.peer] = relayKey(seed % 97)
        setup.chat.relays(acks = 1)
        setup.vm.ensureNostrBootstrapSent(setup.peer)
        awaitIdle(setup.vm)
        NostrChatBridge.unregisterPublisher()
        assertTrue("fixture: the relays took our ZBOOT earlier", setup.maps.sentNostrBoot.containsKey(setup.peer))
        setup.maps.nostr.remove(setup.peer)
        assertEquals("fixture: nothing built yet", 0, setup.seam.proposalRequests.get())
    }

    /** A screen over [store] and [seam] with the bootstrap paths' fields wired (as ClaimMarkChat.viewModel). */
    private suspend fun screenOf(
        store: MarkStore,
        seam: HandshakeSeam,
        heights: HeightFeed,
        ironwoodPending: Long = 0L,
    ): ChatViewModel {
        val vm = HandshakeHarness.chatViewModelWith(store.proxy, seam, heights, ironwoodPending = ironwoodPending)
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
        val sendState = MutableStateFlow<SendMessageState>(SendMessageState.Idle)
        AutoSpendVm.setField(vm, "_sendMessageState", sendState)
        AutoSpendVm.setField(vm, "sendMessageState", sendState)
        return vm
    }

    private companion object {
        const val SETTLE_MS = 2_000L
        const val POLL_MS = 10L

        /** The KEX leg a confirmed question covered (zatoshi, the whole transaction). */
        const val QUOTED_KEX_LEG = 17_000L

        /** Ironwood funds still confirming (zatoshi), so a first proposal's shortfall waits for a block. */
        const val CONFIRMING_ZATOSHI = 200_000L

        val EnglishCopy =
            ChatNoteCopy { id, args ->
                val text = ChatResourceText.english(id)
                if (args.isEmpty()) text else String.format(text, *args)
            }
    }
}
