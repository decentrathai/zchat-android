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
 * Review of abcc190c2 (FABLE_REVIEW_abcc190c2.md, findings 1 and 2). Money-path rule 1: a setup is paid only on an answer
 * that named its count and price, never later under the standing consent.
 *
 * ZC-2927 — p1: an established Tunnel whose relays took our index-0 identity earlier; a rotation on an earlier build (index
 *   1, the marker still naming the old identity); the contact's relay key gone, no relays. A chat open runs the automatic
 *   re-delivery of the rotated identity (otherMarkerBefore set): unquoted, it pays nothing and puts the old marker back
 *   (restoreOtherMarkerBefore), but the store refuses that put-back. finishZbootFrame(rearm = true) then must not clear the
 *   marker to null, and later blocks and a chat open under the standing consent pay nothing. Worst case modelled: on
 *   Android a failed SharedPreferences commit still updates the in-memory map (the put-back would be read back), while
 *   this fake leaves memory unchanged (the marker still names the rotated identity the frame wrote), the state a
 *   refused write that also did not reach memory would leave.
 * ZC-2928 — e1: a Shielded chat where we were the responder (we answered the contact's KEX) and an earlier build's Reset
 *   already ran and paid its KEX: that build left the received-KEX mark (receivedKexPubkey, receivedKexConvId) in place,
 *   wiped the contact's key and cleared our sent-KEXACK mark. The state is written directly, as that build left it; this
 *   build's Reset is not called. The contact's KEXACK carrying the same key arrives, then a chat open under the standing
 *   consent: we send no KEXACK (that Reset's question never counted one).
 *
 * Fixtures from AReconnectOrResetPaysNothingUnquotedAfterAKillOrAFailedHoldTest (copied: private there); the Tunnel store
 * refuses a write of one named marker value ([MarkStore.refusedMarkerValue]). Every address, key and id is synthetic; no
 * assertion prints a key or an address.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ARefusedPutBackOrAnEarlierBuildsResetPaysNothingUnquotedTest {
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

    // ---- ZC-2927 ----

    @Test
    fun `p1 - ZC-2927 - rotated-identity re-delivery pays nothing, its put-back refused - the marker stays, later nothing paid`() =
        runBlocking {
            val setup = base(seed = 292701)
            deliverOverRelays(setup, 292701)
            val old = setup.maps.sentNostrBoot[setup.peer]
            assertTrue("fixture: the relays took our index-0 identity earlier", old != null)
            // A rotation on an earlier build: the index up, our own-boot flag down, the marker naming the old identity.
            setup.store.rotation.set(1)
            setup.store.ownBoot[setup.peer] = false
            // The store refuses to write the old identity back (its commit fails).
            setup.store.refusedMarkerValue = old

            // A chat open: the automatic re-delivery of the rotated identity (unquoted: it pays nothing).
            chatOpen(setup)
            assertEquals("fixture: the unquoted re-delivery paid", 0, setup.seam.proposalRequests.get())
            assertTrue("fixture: no put-back of the old marker was refused", setup.store.refusedMarkerWrites.get() > 0)
            val markerKept = setup.maps.sentNostrBoot.containsKey(setup.peer)

            // Later blocks (block retry) and a chat open under the standing consent.
            blocksAndChatOpen(setup)
            assertEquals(
                "after the re-delivery of our rotated identity paid nothing and its put-back was refused (delivered marker " +
                    "kept: $markerKept), a later block retry or chat open paid ${setup.seam.proposalRequests.get()} first " +
                    "delivery of our identity under the standing consent, outside any answer (ZC-2927)",
                0,
                setup.seam.proposalRequests.get(),
            )
            assertTrue(
                "a refused put-back let finishZbootFrame clear our delivered-identity marker to null (ZC-2927)",
                markerKept,
            )
        }

    // ---- ZC-2928 ----

    @Test
    fun `e1 - ZC-2928 - an earlier build's Reset left the received KEX - a same-key KEXACK and a chat open - no KEXACK paid`() =
        runBlocking {
            val peer = SyntheticUnifiedAddress.mainnet(seed = 292801)
            val chat = ResetOwedChat(peer, consent = true)
            val contact = E2EEncryption.generateKeyPair()
            val responder = ResponderStore(chat.store)
            // As an earlier build's Reset left it: our new key (its KEX paid), the contact's key wiped, our sent-KEXACK
            // mark cleared, the received-KEX mark of the contact's KEX we once answered still in place.
            val ours = E2EEncryption.generateKeyPair()
            chat.store.setE2EOurKeys(peer, ours.publicKey, ours.privateKey)
            chat.peerKeys.remove(peer)
            chat.store.setSentKexAckPubkey(peer, null)
            chat.store.setSentNostrBootPubkey(peer, null)
            responder.receivedKex[peer] = contact.publicKey
            responder.receivedKexConvId[peer] = ResetFixture.CONV_ID
            val vm = chat.viewModel()
            AutoSpendVm.setField(vm, "zchatPreferences", responder.proxy)
            AutoSpendVm.setField(vm, "seedKeyProvider", SeedDerivedE2EKeyProvider(responder.proxy) { null })
            AutoSpendVm.setField(vm, "messageProcessors", ConcurrentHashMap<String, Any>())
            assertTrue("fixture: the contact's key is known before its KEXACK", !chat.peerKeys.containsKey(peer))

            // The contact (its key unchanged) answers our new key with a KEXACK carrying the same key.
            chat.kexAckFromContact(vm, contact, txId = "synthetic-zc2928-kexack-01")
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
            withTimeoutOrNull(SETTLE_MS) { while (chat.seam.submitted.isEmpty()) delay(POLL_MS) }
            awaitIdle(vm)
            // The seam sorts a KEXACK memo as OTHER (neither KEX nor ZBOOT).
            assertEquals(
                "an earlier build's Reset (its question never counted a KEXACK) left the received-KEX mark; after the " +
                    "contact's same-key KEXACK and a chat open we sent ${chat.seam.submittedOf("OTHER")} KEXACK on-chain " +
                    "(proposals ${chat.seam.otherAnswered.get()}) under the standing consent, outside any answer (ZC-2928)",
                0,
                chat.seam.submittedOf("OTHER"),
            )
        }

    // ---- steps ----

    /** The chat opens (AndroidChatDetail: the bootstrap, not forced, and the responder's key-reply retry). */
    private suspend fun chatOpen(setup: Setup) {
        setup.vm.ensureNostrBootstrapSent(setup.peer)
        awaitIdle(setup.vm)
        setup.vm.retryKexAckIfResponder(setup.peer)
        awaitIdle(setup.vm)
    }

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
        withTimeoutOrNull(SETTLE_MS) { while (setup.seam.proposalRequests.get() < 1) delay(POLL_MS) }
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

    // ---- ZC-2928 fixture ----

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

    // ---- Tunnel fixture (as AReconnectOrResetPaysNothingUnquotedAfterAKillOrAFailedHoldTest) ----

    /**
     * [ClaimMarkChat]'s store with the pin, the moved mark, the rotation index, per-contact own-boot marks and ids; the
     * quoted legs ([quoted]); ZC-2927: a delivered-identity marker write of the value [refusedMarkerValue] that the store
     * does not save (the commit reports false and nothing changes, memory included); every other write saves.
     */
    private class MarkStore(
        val chat: ClaimMarkChat,
    ) {
        val explicit: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val moved: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val rotation = AtomicInteger(0)
        val ownBoot = ConcurrentHashMap<String, Boolean>()
        val quoted = ConcurrentHashMap<String, String>()

        @Volatile var refusedMarkerValue: String? = null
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
                    method.name == "setSentNostrBootPubkey" &&
                        refusedMarkerValue != null &&
                        a.getOrNull(1) == refusedMarkerValue -> {
                        refusedMarkerWrites.incrementAndGet()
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

    /** An established Tunnel (our KEX sent, the contact's key bound), the standing consent given. */
    private suspend fun base(seed: Int): Setup {
        val chat = ClaimMarkChat(SyntheticUnifiedAddress.mainnet(seed = seed), firstContact = false)
        val store = MarkStore(chat)
        chat.maps.modes[chat.peer] = ConversationMode.TUNNEL
        val heights = HeightFeed()
        val seam = HandshakeSeam(chat.peer)
        assertTrue("fixture: the standing consent is given", chat.prefs.consent)
        val setup = Setup(chat, store, heights, seam, screenOf(store, seam, heights))
        setup.store.ownBoot[setup.peer] = true
        setup.prefs.e2ePeerKey[setup.peer] = E2EEncryption.generateKeyPair().publicKey
        return setup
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
