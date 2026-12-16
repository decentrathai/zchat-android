package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.crypto.SeedDerivedE2EKeyProvider
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.AutomaticSetupQueue
import co.electriccoin.zcash.ui.screen.chat.model.ChatListState
import co.electriccoin.zcash.ui.screen.chat.model.ChatMessage
import co.electriccoin.zcash.ui.screen.chat.model.ChatNoteCopy
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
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
 * Review of 5bbce8511 (FABLE_REVIEW_5bbce8511.md, gpt-rotateprice4/GPT_REVIEW_5bbce8511.md). Money-path rule 1: a Pay pays
 * only what its question counted; owner W-262: a tap's on-chain setup is paid only on an answer that named its count and
 * price, never later under the standing consent as a "first delivery".
 *
 * ZC-2923 — k1: a Reconnect Pay on a Tunnel we started (our ZBOOT delivered earlier, the marker set, no relay key); the
 *   process is killed right after the tap clears the delivered-identity marker, before its sender writes anything; after
 *   a restart a block retry (retryPendingTunnelZboots) and a chat open pay nothing.
 * ZC-2924 — h1: as ZC-2921's m1 (the Pay's sender exits at once, the put-back marker is not saved), and the fallback
 *   hold's own store write is not saved either; after a restart a block retry and a chat open pay nothing.
 * ZC-2926 — r1: a Shielded chat where we were the responder (we answered the contact's KEX); Reset (quoted 2 on-chain
 *   messages), Pay; the contact's KEXACK carries the same key it had; a chat open under the standing consent: the Reset
 *   leads to at most the 2 transactions it quoted (no third, unquoted KEXACK from retryKexAckOnce).
 *
 * The Tunnel fixture is the one of APayEndsOnlyWhatItsQuestionCountedTest (copied: it is private there) with a kill at the
 * marker clear ([MarkStore.killOnMarkerClear]) and a hold write that can fail ([MarkStore.holdWritesFail]); the Reset chat
 * is [ResetOwedChat] with a responder mark kept beside it ([ResponderStore]). Every address, key and id is synthetic; no
 * assertion prints a key or an address.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AReconnectOrResetPaysNothingUnquotedAfterAKillOrAFailedHoldTest {
    private val sendScopes = SendHarnessScopes()
    private val scheduler = TestCoroutineScheduler()

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher(scheduler))
        endProcess()
        FirstMessagePlanChat.resetOwedKexState()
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
        FirstMessagePlanChat.resetOwedKexState()
    }

    // ---- ZC-2923 ----

    @Test
    fun `k1 - ZC-2923 - Reconnect Pay, a kill after the marker clear before the sender writes - after a restart nothing paid`() =
        runBlocking {
            val setup = complete(seed = 292301)
            deliverOverRelays(setup, 292301)
            tap(setup, Tap.RECONNECT)
            settle(setup)
            assertEquals("fixture: the Reconnect tap built before its question", 0, setup.seam.proposalRequests.get())
            assertNotNull("fixture: the Reconnect tap opened no question (state ${kind(setup)})", question(setup))
            // The process ends at the moment the delivered-identity marker is cleared (that clear is saved).
            setup.store.killOnMarkerClear = true
            try {
                setup.vm.confirmPaidAction()
            } catch (_: LedgerProcess.Killed) {
                // The kill reached the Pay's caller: nothing after the clear ran.
            }
            setup.store.killOnMarkerClear = false
            val killed = setup.store.killed.get()
            if (!killed) {
                // No clear before the sender: the Pay's own sender runs to its end before the process ends.
                awaitIdle(setup.vm)
                settle(setup)
            }
            val paidBeforeRestart = setup.seam.proposalRequests.get()
            // The process-wide in-flight claims go with the process.
            inFlight().clear()
            val after = restart(setup)
            blocksAndChatOpen(after)
            assertEquals(
                "a kill right after the Reconnect Pay cleared our delivered-identity marker (killed there: $killed), before its " +
                    "sender wrote anything, let a restart's block retry or chat open pay " +
                    "${after.seam.proposalRequests.get() - paidBeforeRestart} re-delivery of our identity under the standing " +
                    "consent, outside that answer (ZC-2923)",
                paidBeforeRestart,
                after.seam.proposalRequests.get(),
            )
        }

    // ---- ZC-2924 ----

    @Test
    fun `h1 - ZC-2924 - Reconnect Pay, early sender exit, neither the put-back nor the fallback hold saved - a restart pays nothing`() =
        runBlocking {
            val setup = complete(seed = 292401)
            deliverOverRelays(setup, 292401)
            tap(setup, Tap.RECONNECT)
            settle(setup)
            assertEquals("fixture: the Reconnect tap built before its question", 0, setup.seam.proposalRequests.get())
            assertNotNull("fixture: the Reconnect tap opened no question (state ${kind(setup)})", question(setup))
            // Another ZBOOT sender of this contact is in flight: the Pay's own sender exits at once; the store saves neither
            // the marker it puts back nor the hold written because that put-back failed (both commits report false).
            inFlight() += setup.peer
            setup.store.markerWritesFail = true
            setup.store.holdWritesFail = true
            setup.vm.confirmPaidAction()
            awaitIdle(setup.vm)
            settle(setup)
            setup.store.markerWritesFail = false
            setup.store.holdWritesFail = false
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
                "after the Reconnect Pay's sender exited early and neither its put-back marker nor its fallback hold was " +
                    "saved, a restart let a block or chat open pay ${after.seam.proposalRequests.get()} re-delivery of our " +
                    "identity under the standing consent, outside that answer (ZC-2924)",
                0,
                after.seam.proposalRequests.get(),
            )
        }

    // ---- ZC-2926 ----

    @Test
    fun `r1 - ZC-2926 - Reset in a Shielded chat we once answered, a same-key KEXACK, a chat open - at most the 2 quoted paid`() =
        runBlocking {
            val peer = SyntheticUnifiedAddress.mainnet(seed = 292601)
            val chat = ResetOwedChat(peer, consent = true)
            val contact = E2EEncryption.generateKeyPair()
            // We were the responder: the contact's KEX carried this key and we answered it with our KEXACK.
            chat.peerKeys[peer] = contact.publicKey
            val responder = ResponderStore(chat.store)
            responder.receivedKex[peer] = contact.publicKey
            responder.receivedKexConvId[peer] = ResetFixture.CONV_ID
            chat.store.setSentKexAckPubkey(peer, contact.publicKey)
            val vm = chat.viewModel()
            AutoSpendVm.setField(vm, "zchatPreferences", responder.proxy)
            AutoSpendVm.setField(vm, "seedKeyProvider", SeedDerivedE2EKeyProvider(responder.proxy) { null })

            vm.resetSecureSession(peer)
            awaitIdle(vm)
            chat.reset.assertAskedFirst(vm)
            vm.confirmPaidAction()
            awaitIdle(vm)
            assertEquals("fixture: the Reset's KEX was not paid on its own confirm", 1, chat.seam.submittedOf("KEX"))

            // The contact (its key unchanged) answers our new key with a KEXACK carrying the same key.
            chat.kexAckFromContact(vm, contact, txId = "synthetic-zc2926-kexack-01")
            awaitIdle(vm)
            assertTrue("fixture: the contact's KEXACK was not taken", chat.peerKeys[peer] == contact.publicKey)

            // The chat opens under the standing consent (the owed-KEX re-arm, the bootstrap, the responder's retry), a block.
            chat.openChat(vm)
            awaitIdle(vm)
            vm.ensureNostrBootstrapSent(peer)
            awaitIdle(vm)
            vm.retryKexAckIfResponder(peer)
            awaitIdle(vm)
            chat.tick(vm)
            awaitIdle(vm)
            withTimeoutOrNull(SETTLE_MS) { while (chat.seam.submitted.size < 3) delay(POLL_MS) }
            awaitIdle(vm)
            assertTrue(
                "a Reset quoted as 2 on-chain messages led to ${chat.seam.submitted.size} after the contact's same-key KEXACK " +
                    "and a chat open (KEX ${chat.seam.submittedOf("KEX")}, ZBOOT ${chat.seam.submittedOf("ZBOOT")}, other " +
                    "${chat.seam.submittedOf("OTHER")}): the responder retry paid an unquoted KEXACK under the standing consent " +
                    "(ZC-2926)",
                chat.seam.submitted.size <= 2,
            )
        }

    // ---- steps ----

    private enum class Tap {
        RECONNECT,
    }

    private suspend fun tap(
        setup: Setup,
        tap: Tap,
    ) {
        when (tap) {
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

    // ---- ZC-2926 fixture ----

    /** [delegate] with the responder mark of the contact's received KEX (key and conversation id) kept in maps. */
    private class ResponderStore(
        private val delegate: ZchatPreferences,
    ) {
        val receivedKex = ConcurrentHashMap<String, String>()
        val receivedKexConvId = ConcurrentHashMap<String, String>()

        val proxy: ZchatPreferences =
            Proxy.newProxyInstance(ZchatPreferences::class.java.classLoader, arrayOf(ZchatPreferences::class.java)) { p, method, args ->
                val a = args ?: emptyArray()
                when (method.name) {
                    "hashCode" -> System.identityHashCode(p)
                    "equals" -> p === a.getOrNull(0)
                    "toString" -> "ResponderStore"
                    "getReceivedKexPubkey" -> receivedKex[a[0] as String]
                    "setReceivedKexPubkey" -> {
                        val value = a[1] as String?
                        if (value == null) receivedKex.remove(a[0] as String) else receivedKex[a[0] as String] = value
                        null
                    }
                    "getReceivedKexConvId" -> receivedKexConvId[a[0] as String]
                    "setReceivedKexConvId" -> {
                        val value = a[1] as String?
                        if (value == null) receivedKexConvId.remove(a[0] as String) else receivedKexConvId[a[0] as String] = value
                        null
                    }
                    else ->
                        try {
                            method.invoke(delegate, *a)
                        } catch (e: InvocationTargetException) {
                            throw e.targetException
                        }
                }
            } as ZchatPreferences
    }

    // ---- Tunnel fixture (as APayEndsOnlyWhatItsQuestionCountedTest) ----

    /**
     * [ClaimMarkChat]'s store with the pin, the moved mark, the rotation index, per-contact own-boot marks and ids; the
     * quoted legs ([quoted]); a delivered-identity marker write the store does not save while [markerWritesFail] (a clear
     * still saves); ZC-2924: a write of the setup marks (holds and declines) it does not save while [holdWritesFail];
     * ZC-2923: a kill ([LedgerProcess.Killed]) right after the contact's marker is cleared while [killOnMarkerClear].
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

        @Volatile var holdWritesFail = false
        val refusedHoldWrites = AtomicInteger(0)

        @Volatile var killOnMarkerClear = false
        val killed = AtomicBoolean(false)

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
                    method.name == "setSentNostrBootPubkey" &&
                        killOnMarkerClear &&
                        a.getOrNull(0) == chat.peer &&
                        a.getOrNull(1) == null -> {
                        delegate(method, a)
                        killOnMarkerClear = false
                        killed.set(true)
                        throw LedgerProcess.Killed()
                    }
                    method.name == "setDeclinedAutomaticSetups" && holdWritesFail -> {
                        refusedHoldWrites.incrementAndGet()
                        typed(method, ok = false)
                    }
                    else -> delegate(method, a)
                }
            } as ZchatPreferences

        private fun delegate(
            method: Method,
            a: Array<out Any?>,
        ): Any? =
            try {
                method.invoke(chat.store, *a)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }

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

    private suspend fun base(seed: Int): Setup {
        val chat = ClaimMarkChat(SyntheticUnifiedAddress.mainnet(seed = seed), firstContact = false)
        val store = MarkStore(chat)
        chat.maps.modes[chat.peer] = ConversationMode.TUNNEL
        val heights = HeightFeed()
        val seam = HandshakeSeam(chat.peer)
        assertTrue("fixture: the standing consent is given", chat.prefs.consent)
        return Setup(chat, store, heights, seam, screenOf(store, seam, heights))
    }

    /** A Tunnel we started, the exchange complete, our KEX sent, our ZBOOT never delivered, no relay key. */
    private suspend fun complete(seed: Int): Setup =
        base(seed).also { setup ->
            setup.store.ownBoot[setup.peer] = true
            setup.prefs.e2ePeerKey[setup.peer] = E2EEncryption.generateKeyPair().publicKey
            assertTrue("fixture: the contact's relay key is known", !setup.maps.nostr.containsKey(setup.peer))
            assertTrue("fixture: our ZBOOT was delivered already", !setup.maps.sentNostrBoot.containsKey(setup.peer))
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

        val EnglishCopy =
            ChatNoteCopy { id, args ->
                val text = ChatResourceText.english(id)
                if (args.isEmpty()) text else String.format(text, *args)
            }
    }
}
