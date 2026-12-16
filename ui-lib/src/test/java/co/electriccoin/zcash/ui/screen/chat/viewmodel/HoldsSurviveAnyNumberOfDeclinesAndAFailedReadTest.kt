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
 * Fable and GPT reviews of c90b612d5 (FABLE_REVIEW_c90b612d5.md, gpt-rotateprice2/GPT_REVIEW_c90b612d5.md). Owner W-262:
 * a Call or Reconnect tap's on-chain setup is paid only on an answer that named its count and price; "If you cancel,
 * nothing is paid"; ZC-1352: a withdrawn setup stays withdrawn until the user's own Pay. The fixture is the one of
 * ATapLiftsNothingWithoutPayAndAllowPaysOnlyItsQuoteTest (copied: it is private there).
 *
 * ZC-2908 (high) — each tap Cancel stores three holds (KEX, ZBOOT, KEXACK) and the store keeps 256 lines:
 * - h1: 85 contacts held, one more cancelled (258 holds), a restart: every held setup still asks, nothing is paid;
 * - h2: a tap's Pay ends that contact's KEXACK hold too (a KEXACK hold no Pay ends fills the store).
 * ZC-2909 (medium) — f1: the store's read throws while Allow is given in chat B: contact A's stored tap hold is not erased
 *   (once the store reads again, A still asks).
 * ZC-2910 (high) — standing consent off, the setup withdrawn: a Call (n1, its Allow question open) or Reconnect (n2, its
 *   KEX stopped at the same gate) tap lifts nothing before an answer; n3: that question unanswered, a restart, Allow in chat B, chat A opened: A pays nothing.
 * ZC-2911 (high) — d1: Reconnect, Pay, while another ZBOOT sender of the contact is in flight (the Pay's sender exits at
 *   once): the re-armed marker of our delivered identity is put back, and no later block or chat open pays it.
 * ZC-2912 (low) — z1: a KEX-only Pay leaves our ZBOOT held but not dismissed (its question is not silenced); z2: an
 *   earlier Cancel's KEXACK hold does not make the banner's priced Accept ask Allow a second time.
 *
 * GUARDS (green at HEAD): gz2 (Accept with no earlier Cancel pays the answer with no Allow question). Every address, key
 * and id is synthetic; no assertion prints a key or an address.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HoldsSurviveAnyNumberOfDeclinesAndAFailedReadTest {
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

    // ---- ZC-2908 ----

    @Test
    fun `h1 - ZC-2908 - 85 contacts held, one more Cancel, a restart - every held setup still asks, nothing paid`() =
        runBlocking {
            val setup = incomplete(seed = 290801)
            val others = (0 until HELD_CONTACTS).map { "usyntheticzc2908cap${"%03d".format(it)}" }
            for (other in others) {
                for (kind in HELD_KINDS) setup.prefs.declinedSetups += "${kind.name}\t$other\t\tTAP"
            }
            assertTrue("fixture: the stored holds exceed the cap before the Cancel", setup.prefs.declinedSetups.size <= MAX_STORED)
            tap(setup, Tap.CALL)
            assertNotNull("fixture: the Call tap opened no price question (state ${kind(setup)})", question(setup))
            setup.vm.dismissPaidAction()
            awaitIdle(setup.vm)
            val after = restart(setup)
            val held = (others + setup.peer).flatMap { target -> HELD_KINDS.map { QueuedAutomaticSetup(it, target) } }
            val lost = held.count { !AutomaticSetupQueue.asksUnderConsent(it, after.store.proxy) }
            assertEquals(
                "with ${others.size + 1} cancelled contacts (${held.size} tap holds), after a restart $lost held setup(s) no longer " +
                    "ask under the standing consent: the 256-line cap dropped them (ZC-2908)",
                0,
                lost,
            )
            contactAnswers(after)
            blocksAndChatOpen(after)
            assertEquals(
                "with the store full of tap holds, after Cancel and a restart a block or chat open paid " +
                    "${after.seam.proposalRequests.get()} unasked (ZC-2908)",
                0,
                after.seam.proposalRequests.get(),
            )
        }

    @Test
    fun `h2 - ZC-2908 - Cancel on a ZBOOT tap question, then a tap's Pay - the contact's KEXACK hold ends too`() =
        runBlocking {
            val setup = complete(seed = 290802)
            tap(setup, Tap.RECONNECT)
            settle(setup)
            assertNotNull("fixture: the Reconnect tap opened no ZBOOT question (state ${kind(setup)})", question(setup))
            setup.vm.dismissPaidAction()
            awaitIdle(setup.vm)
            val kexAck = QueuedAutomaticSetup(AutomaticSetupKind.KEXACK, setup.peer)
            assertTrue(
                "fixture: the Cancel did not hold our KEXACK (ZC-2904)",
                AutomaticSetupQueue.asksUnderConsent(kexAck, setup.store.proxy),
            )
            tap(setup, Tap.RECONNECT)
            settle(setup)
            assertNotNull("fixture: the second Reconnect tap opened no ZBOOT question (state ${kind(setup)})", question(setup))
            setup.vm.confirmPaidAction()
            awaitIdle(setup.vm)
            settle(setup)
            assertFalse(
                "the tap's Pay ended the KEX and ZBOOT holds but left the contact's KEXACK hold stored: no Pay ever ends it, so " +
                    "each Cancel leaves a line that fills the 256-line store (ZC-2908)",
                AutomaticSetupQueue.asksUnderConsent(kexAck, setup.store.proxy),
            )
        }

    // ---- ZC-2909 ----

    @Test
    fun `f1 - ZC-2909 - the store cannot be read while Allow is given in chat B - A's stored tap hold survives`() =
        runBlocking {
            val setup = incomplete(seed = 290901)
            val b = secondChat(setup, ConversationMode.VAULT)
            setup.prefs.declinedSetups += "KEX\t$b\t"
            tap(setup, Tap.CALL)
            assertNotNull("fixture: A's Call tap opened no price question (state ${kind(setup)})", question(setup))
            setup.vm.dismissPaidAction()
            awaitIdle(setup.vm)
            val after = restart(setup)
            after.prefs.declinedReadFails = true
            chatOpen(after, b)
            settle(after)
            assertEquals("fixture: chat B paid before its Allow", 0, after.seam.proposalRequests.get())
            assertTrue(
                "fixture: chat B's open raised no Allow question (state ${kind(after)})",
                state(after) is SendMessageState.NeedsHandshakeSpendConsent,
            )
            after.vm.grantHandshakeSpendConsent()
            awaitIdle(after.vm)
            // The store reads again (a later process).
            after.prefs.declinedReadFails = false
            endProcess()
            assertTrue(
                "Allow in chat B while the store could not be read erased contact A's stored tap hold, which its question " +
                    "never counted: once the store reads again A no longer asks under the standing consent (ZC-2909)",
                AutomaticSetupQueue.asksUnderConsent(QueuedAutomaticSetup(AutomaticSetupKind.KEX, setup.peer), after.store.proxy),
            )
        }

    // ---- ZC-2910 ----

    @Test
    fun `n1 - ZC-2910 - consent off, withdrawn - a Call tap's Allow question open - the withdrawal stays`() =
        runBlocking { consentOffTapLiftsNothing(Tap.CALL, 291001) }

    @Test
    fun `n2 - ZC-2910 - consent off, withdrawn - a Reconnect tap's Allow question open - the withdrawal stays`() =
        runBlocking { consentOffTapLiftsNothing(Tap.RECONNECT, 291002) }

    @Test
    fun `n3 - ZC-2910 - consent off, withdrawn, Call - Allow unanswered, a restart, Allow in chat B - chat A pays nothing`() =
        runBlocking {
            val setup = incomplete(seed = 291003)
            setup.prefs.consent = false
            setup.prefs.setupWithdrawn += setup.peer
            val b = secondChat(setup, ConversationMode.VAULT)
            tap(setup, Tap.CALL)
            settle(setup)
            assertEquals("fixture: the Call tap paid with the consent off", 0, setup.seam.proposalRequests.get())
            assertTrue(
                "fixture: the Call tap raised no Allow question (state ${kind(setup)})",
                state(setup) is SendMessageState.NeedsHandshakeSpendConsent,
            )
            // The question is left unanswered; a restart.
            val after = restart(setup)
            chatOpen(after, b)
            settle(after)
            assertTrue(
                "fixture: chat B's open raised no Allow question (state ${kind(after)})",
                state(after) is SendMessageState.NeedsHandshakeSpendConsent,
            )
            after.vm.grantHandshakeSpendConsent()
            awaitIdle(after.vm)
            blocksAndChatOpen(after)
            contactAnswers(after)
            blocksAndChatOpen(after)
            assertEquals(
                "after a Call tap whose Allow question was never answered, a restart and Allow in another chat, chat A's open " +
                    "and blocks paid ${paidTo(after, setup.peer)} on-chain setup(s) of the withdrawn chat no question counted " +
                    "(ZC-2910)",
                0,
                paidTo(after, setup.peer),
            )
        }

    // ---- ZC-2911 ----

    @Test
    fun `d1 - ZC-2911 - Reconnect, Pay, another sender in flight - the marker is back, nothing paid later`() =
        runBlocking {
            val setup = complete(seed = 291101)
            deliverOverRelays(setup, 291101)
            tap(setup, Tap.RECONNECT)
            settle(setup)
            assertEquals("fixture: the Reconnect tap built before its question", 0, setup.seam.proposalRequests.get())
            assertNotNull("fixture: the Reconnect tap opened no question (state ${kind(setup)})", question(setup))
            // Another ZBOOT sender of this contact is in flight: the Pay's own sender exits at once.
            inFlight() += setup.peer
            setup.vm.confirmPaidAction()
            awaitIdle(setup.vm)
            settle(setup)
            assertEquals("fixture: the Pay's sender built while another was in flight", 0, setup.seam.proposalRequests.get())
            // The other sender ends having written nothing.
            inFlight() -= setup.peer
            assertTrue(
                "the Reconnect Pay's sender exited because another sender was in flight, and the delivered-identity marker it " +
                    "re-armed was not put back (ZC-2911)",
                setup.maps.sentNostrBoot.containsKey(setup.peer),
            )
            blocksAndChatOpen(setup)
            assertEquals(
                "after the Reconnect Pay's sender exited early, a block or chat open paid ${setup.seam.proposalRequests.get()} " +
                    "re-delivery of our identity under the standing consent, outside that answer (ZC-2911)",
                0,
                setup.seam.proposalRequests.get(),
            )
        }

    // ---- ZC-2912 ----

    @Test
    fun `z1 - ZC-2912 - Call, Pay on the KEX question - our ZBOOT stays held but its question is not silenced`() =
        runBlocking {
            val setup = incomplete(seed = 291201)
            tap(setup, Tap.CALL)
            settle(setup)
            val asked = question(setup)
            assertNotNull("fixture: the Call tap opened no price question (state ${kind(setup)})", asked)
            assertEquals("fixture: the Call tap's KEX question quotes", 1, asked!!.onChainMessages)
            setup.vm.confirmPaidAction()
            awaitIdle(setup.vm)
            settle(setup)
            val zboot = QueuedAutomaticSetup(AutomaticSetupKind.ZBOOT, setup.peer)
            assertTrue(
                "fixture: the KEX-only Pay left our ZBOOT unheld (ZC-2900)",
                AutomaticSetupQueue.asksUnderConsent(zboot, setup.store.proxy),
            )
            assertFalse(
                "the KEX-only Pay held our ZBOOT as dismissed: its own priced question is not offered when it is due, in a " +
                    "first-contact Tunnel with no relay key nothing asks until the chat is reopened (ZC-2912)",
                zboot in AutomaticSetupQueue.dismissed,
            )
        }

    @Test
    fun `z2 - ZC-2912 - Cancel on a tap question, the contact's request - the priced Accept asks no Allow`() =
        runBlocking {
            val setup = incomplete(seed = 291202)
            tap(setup, Tap.CALL)
            assertNotNull("fixture: the Call tap opened no price question (state ${kind(setup)})", question(setup))
            setup.vm.dismissPaidAction()
            awaitIdle(setup.vm)
            contactRequests(setup)
            accept(setup)
            assertFalse(
                "after an earlier Cancel, the banner's priced Accept asked Allow a second time: the stale KEXACK hold " +
                    "(ZC-2912)",
                state(setup) is SendMessageState.NeedsHandshakeSpendConsent,
            )
            assertTrue(
                "after an earlier Cancel, the banner's priced Accept sent no answer (ZC-2912)",
                setup.prefs.sentKexAck.containsKey(setup.peer),
            )
        }

    @Test
    fun `gz2 - GUARD - no Cancel, the contact's request - the priced Accept pays its answer with no Allow`() =
        runBlocking {
            val setup = incomplete(seed = 291203)
            contactRequests(setup)
            accept(setup)
            assertFalse(
                "fixture: with no Cancel the Accept asked Allow (z2 would be vacuous; state ${kind(setup)})",
                state(setup) is SendMessageState.NeedsHandshakeSpendConsent,
            )
            assertTrue(
                "fixture: with no Cancel the Accept sent no answer (z2 would be vacuous)",
                setup.prefs.sentKexAck.containsKey(setup.peer),
            )
        }

    // ---- cases ----

    private enum class Tap(
        val label: String,
    ) {
        CALL("Call"),
        RECONNECT("Reconnect"),
    }

    private suspend fun consentOffTapLiftsNothing(
        tap: Tap,
        seed: Int,
    ) {
        val setup = incomplete(seed = seed)
        setup.prefs.consent = false
        setup.prefs.setupWithdrawn += setup.peer
        tap(setup, tap)
        settle(setup)
        assertEquals("fixture: the ${tap.label} tap paid with the consent off", 0, setup.seam.proposalRequests.get())
        // A Call tap leaves the Allow question open; a Reconnect tap's KEX meets the same gate and then tells its "not
        // sent" text (its kexEnded report replaces the question): either way no answer was given and nothing was paid.
        if (tap == Tap.CALL) {
            assertTrue(
                "fixture: the Call tap raised no Allow question (state ${kind(setup)})",
                state(setup) is SendMessageState.NeedsHandshakeSpendConsent,
            )
        }
        assertTrue(
            "with the standing consent off, the ${tap.label} tap lifted the withdrawn setup before any Allow answer " +
                "(ZC-2910, ZC-1352)",
            setup.peer in setup.prefs.setupWithdrawn,
        )
    }

    // ---- steps ----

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
    private suspend fun chatOpen(
        setup: Setup,
        peer: String = setup.peer,
    ) {
        setup.vm.ensureNostrBootstrapSent(peer)
        awaitIdle(setup.vm)
        setup.vm.retryKexAckIfResponder(peer)
        awaitIdle(setup.vm)
    }

    /** The contact's KEXACK landed: we hold the contact's key (the exchange complete). */
    private fun contactAnswers(setup: Setup) {
        setup.prefs.e2ePeerKey[setup.peer] = E2EEncryption.generateKeyPair().publicKey
    }

    /** The contact's own KEX arrived, held for the banner's Accept (its price beside the button). */
    private fun contactRequests(setup: Setup) {
        val key = E2EEncryption.generateKeyPair().publicKey
        setup.prefs.e2ePeerKey[setup.peer] = key
        setup.prefs.receivedKex[setup.peer] = key
        setup.prefs.receivedKexConvId[setup.peer] = HandshakeHarness.CONV_ID
        setup.prefs.awaitingAccept[setup.peer] = key
        assertFalse("fixture: our KEXACK was sent already", setup.prefs.sentKexAck.containsKey(setup.peer))
    }

    /** The banner's Accept tap (AndroidChat: acceptInboundKexRequest), then up to [SETTLE_MS] for its answer. */
    private suspend fun accept(setup: Setup) {
        setup.vm.acceptInboundKexRequest(setup.peer)
        awaitIdle(setup.vm)
        withTimeoutOrNull(SETTLE_MS) {
            while (!setup.prefs.sentKexAck.containsKey(setup.peer) &&
                state(setup) !is SendMessageState.NeedsHandshakeSpendConsent
            ) {
                delay(POLL_MS)
            }
        }
        awaitIdle(setup.vm)
    }

    /** How many proposals were made to [peer] (a count only; the requests name addresses). */
    private fun paidTo(
        setup: Setup,
        peer: String,
    ): Int = setup.seam.proposalUris.count { it.contains(peer) }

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

    // ---- fixture (as ATapLiftsNothingWithoutPayAndAllowPaysOnlyItsQuoteTest) ----

    /** [ClaimMarkChat]'s store with the pin, the moved mark, the rotation index, per-contact own-boot marks and ids. */
    private class MarkStore(
        val chat: ClaimMarkChat,
    ) {
        val explicit: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val moved: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val rotation = AtomicInteger(0)
        val ownBoot = ConcurrentHashMap<String, Boolean>()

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
        val seam: HandshakeSeam,
        val vm: ChatViewModel,
    ) {
        val peer: String get() = chat.peer
        val prefs: HandshakePrefs get() = chat.prefs
        val maps: ClaimMarkMaps get() = chat.maps
    }

    private suspend fun base(seed: Int): Setup {
        val chat = ClaimMarkChat(SyntheticUnifiedAddress.mainnet(seed = seed), firstContact = false)
        val store = MarkStore(chat)
        chat.maps.modes[chat.peer] = ConversationMode.TUNNEL
        val heights = HeightFeed()
        val seam = HandshakeSeam(chat.peer)
        assertTrue("fixture: the standing consent is given", chat.prefs.consent)
        return Setup(chat, store, heights, seam, screenOf(store, seam, heights))
    }

    /** A Tunnel with our E2E key and not the contact's (no KEX of ours sent), no relay key, the relays unreachable. */
    private suspend fun incomplete(seed: Int): Setup =
        base(seed).also { setup ->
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

    /** A second chat in [mode], our key held, not the contact's, its own conversation id; returns its address. */
    private fun secondChat(
        setup: Setup,
        mode: ConversationMode,
    ): String {
        val second = SyntheticUnifiedAddress.mainnet(seed = 290950)
        setup.prefs.ourKeyStore[second] = setup.prefs.ourKeys.publicKey to setup.prefs.ourKeys.privateKey
        setup.maps.modes[second] = mode
        setup.store.convs[second] = "HSKB2909"
        return second
    }

    /** A screen over [store] and [seam] with the bootstrap paths' fields wired (as ClaimMarkChat.viewModel). */
    private suspend fun screenOf(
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
        val sendState = MutableStateFlow<SendMessageState>(SendMessageState.Idle)
        AutoSpendVm.setField(vm, "_sendMessageState", sendState)
        AutoSpendVm.setField(vm, "sendMessageState", sendState)
        return vm
    }

    private companion object {
        const val SETTLE_MS = 2_000L
        const val POLL_MS = 10L

        /** AutomaticSetupQueue's stored-mark cap. */
        const val MAX_STORED = 256

        /** Contacts already held before the fixture's Cancel: 85 x 3 = 255 lines, under the cap; one more Cancel passes it. */
        const val HELD_CONTACTS = 85

        /** What one tap Cancel holds (ZC-2878, ZC-2904). */
        val HELD_KINDS = listOf(AutomaticSetupKind.KEX, AutomaticSetupKind.ZBOOT, AutomaticSetupKind.KEXACK)

        val EnglishCopy =
            ChatNoteCopy { id, args ->
                val text = ChatResourceText.english(id)
                if (args.isEmpty()) text else String.format(text, *args)
            }
    }
}
