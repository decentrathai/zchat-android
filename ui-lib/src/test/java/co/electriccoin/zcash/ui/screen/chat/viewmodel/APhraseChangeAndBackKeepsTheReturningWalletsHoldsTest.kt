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
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * ZC-2937 (Grok release review of b8321efae, P0-5, Fable adjudication 26 Nov). Owner W-262: a Call or Reconnect tap's
 * on-chain setup is paid only on an answer that named its count and price; a "Not now" keeps asking under the standing
 * consent, also after a restart (ZC1013-X2).
 *
 * A recovery-phrase change moves the chat stores (ChatWalletOwnership.claimFor -> moveStores): the live wallet's
 * wallet-scoped stores, the encrypted E2E store with the declined marks and tap holds among them, are written to its
 * bundle (exportEntries), the next wallet's bundle is imported (importEntries) and the stores reloaded; the
 * wallet-scope generation goes up (beginWalletScopeChange, reloadWalletScopedStores). Nothing in the restore clears
 * the marks: they move with their wallet. ChatViewModel.heldGroupAcceptsWallet then sees the new generation and calls
 * AutomaticSetupQueue.clearAllStored on the live store, which by then is the incoming wallet's.
 *
 * r1: wallet B holds a declined KEX mark and a Call tap's Cancel holds (KEX, ZBOOT, KEXACK) for a contact, the standing
 *   consent on; the phrase changes to wallet A (a check runs under A) and back to B in the same process; a block retry
 *   and a chat open (and again after the contact's answer) pay nothing, and B's stored lines are all still there.
 *
 * The fixture is the one of HoldsSurviveAnyNumberOfDeclinesAndAFailedReadTest (copied: it is private there), with a
 * wallet-scope generation on the store. Every address, key and id is synthetic; no assertion prints a key or an address.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class APhraseChangeAndBackKeepsTheReturningWalletsHoldsTest {
    private val sendScopes = SendHarnessScopes()
    private val scheduler = TestCoroutineScheduler()

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher(scheduler))
        endProcess()
        NostrChatBridge.unregisterPublisher()
        ClaimMarkChat.clearTunnelQueue()
    }

    @After
    fun tearDown() {
        NostrChatBridge.unregisterPublisher()
        ClaimMarkChat.clearTunnelQueue()
        sendScopes.close()
        Dispatchers.resetMain()
        endProcess()
    }

    @Test
    fun `r1 - ZC-2937 - B declined and tap-held, phrase A then B again - nothing paid, B's stored lines kept`() =
        runBlocking {
            val setup = incomplete(seed = 293701)
            // Wallet B: a declined KEX mark (Not now on a consent question) and a Call tap's Cancel.
            setup.prefs.declinedSetups += "KEX\t${setup.peer}\t"
            tap(setup)
            assertNotNull("fixture: the Call tap opened no price question (state ${kind(setup)})", question(setup))
            setup.vm.dismissPaidAction()
            awaitIdle(setup.vm)
            assertEquals("fixture: the Call tap paid before its answer", 0, setup.seam.proposalRequests.get())
            val walletB = setup.prefs.declinedSetups.toSet()
            assertTrue(
                "fixture: B's store lacks the declined mark or the three tap holds",
                walletB.count { !it.endsWith("\tTAP") } >= 1 && walletB.count { it.endsWith("\tTAP") } >= HELD_KINDS.size,
            )
            for (kind in HELD_KINDS) {
                assertTrue(
                    "fixture: B's $kind does not ask under the standing consent before the phrase change",
                    AutomaticSetupQueue.asksUnderConsent(QueuedAutomaticSetup(kind, setup.peer), setup.store.proxy),
                )
            }

            // Phrase A restored: B's stores go to B's bundle, A's (none) are imported, the generation goes up twice.
            val bundleB = phraseChange(setup, incoming = emptySet())
            // A check of wallet A's process (any held-reply or consent pass) runs under A's generation.
            heldGroupAcceptsWallet(setup.vm)

            // Phrase B restored again on the same phone, same process: B's bundle is imported back.
            phraseChange(setup, incoming = bundleB)
            assertEquals("fixture: the restore did not put B's stored lines back", walletB, setup.prefs.declinedSetups.toSet())
            val back = newScreen(setup)

            blocksAndChatOpen(back)
            contactAnswers(back)
            blocksAndChatOpen(back)
            assertEquals(
                "after wallet B declined and tap-held its setups, a phrase change to A and back to B in the same process, " +
                    "a block retry or chat open paid ${back.seam.proposalRequests.get()} on-chain setup(s) " +
                    "(KEX/ZBOOT/KEXACK, 17,000 zat each) under the standing consent with no question (ZC-2937)",
                0,
                back.seam.proposalRequests.get(),
            )
            val lost = walletB.count { it !in back.prefs.declinedSetups }
            assertEquals(
                "after a phrase change to A and back to B, $lost of B's ${walletB.size} stored Not now / tap-hold line(s) " +
                    "were erased from B's own store (ZC-2937)",
                0,
                lost,
            )
        }

    // ---- steps ----

    /**
     * ChatWalletOwnership.claimFor for another wallet: beginChange raises the generation, the live E2E store's marks are
     * exported to the outgoing wallet's bundle (returned), [incoming] (the claiming wallet's bundle) imported, then
     * reload raises the generation again.
     */
    private fun phraseChange(
        setup: Setup,
        incoming: Set<String>,
    ): Set<String> {
        setup.store.generation.incrementAndGet()
        val outgoing = setup.prefs.declinedSetups.toSet()
        setup.prefs.declinedSetups.clear()
        setup.prefs.declinedSetups += incoming
        setup.store.generation.incrementAndGet()
        return outgoing
    }

    /** ChatViewModel.heldGroupAcceptsWallet (private), under the wallet-scope lock (one thread here). */
    private fun heldGroupAcceptsWallet(vm: ChatViewModel) {
        val method = ChatViewModel::class.java.declaredMethods.first { it.name == "heldGroupAcceptsWallet" && it.parameterCount == 0 }
        method.isAccessible = true
        synchronized(ZchatPreferences.walletScopeLock) {
            try {
                method.invoke(vm)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        }
    }

    private suspend fun tap(setup: Setup) {
        setup.vm.ensureNostrBootstrapSent(setup.peer, force = true)
        awaitIdle(setup.vm)
    }

    /** The chat opens (AndroidChatDetail: the bootstrap, not forced, and the responder's key-reply retry). */
    private suspend fun chatOpen(setup: Setup) {
        setup.vm.ensureNostrBootstrapSent(setup.peer)
        awaitIdle(setup.vm)
        setup.vm.retryKexAckIfResponder(setup.peer)
        awaitIdle(setup.vm)
    }

    /** The contact's KEXACK landed: we hold the contact's key (the exchange complete). */
    private fun contactAnswers(setup: Setup) {
        setup.prefs.e2ePeerKey[setup.peer] = E2EEncryption.generateKeyPair().publicKey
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

    /** The wallet's screen opened again after the restore, in the same process (process-wide state kept). */
    private suspend fun newScreen(setup: Setup): Setup {
        NostrChatBridge.unregisterPublisher()
        val heights = HeightFeed()
        return Setup(setup.chat, setup.store, heights, setup.seam, screenOf(setup.store, setup.seam, heights))
    }

    /** A fresh process: the queue's sets and "read" flags, and the held-reply generation ChatViewModel last saw. */
    private fun endProcess() {
        LedgerProcess.reset()
        AutoSpendVm.setHistoryRead(true)
        AutomaticSetupQueue.clearAll()
        for (field in AutomaticSetupQueue::class.java.declaredFields) {
            field.isAccessible = true
            (runCatching { field.get(AutomaticSetupQueue) }.getOrNull() as? AtomicBoolean)?.set(false)
        }
        val fields = ChatViewModel::class.java.declaredFields
        val seen = fields.firstOrNull { it.name == "heldGroupAcceptsGeneration" && Modifier.isStatic(it.modifiers) }
        seen?.isAccessible = true
        seen?.setLong(null, 0L)
    }

    // ---- fixture (as HoldsSurviveAnyNumberOfDeclinesAndAFailedReadTest) ----

    /** [ClaimMarkChat]'s store with the pin, the moved mark, the rotation index, per-contact own-boot marks and ids. */
    private class MarkStore(
        val chat: ClaimMarkChat,
    ) {
        val explicit: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val moved: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val rotation = AtomicInteger(0)
        val ownBoot = ConcurrentHashMap<String, Boolean>()

        /** ZchatPreferences.walletScopeGeneration: raised twice by each claim that moves the stores (beginChange, reload). */
        val generation = AtomicLong(0L)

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
                    method.name == "walletScopeGeneration" -> generation.get()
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

        /** What one tap Cancel holds (ZC-2878, ZC-2904). */
        val HELD_KINDS = listOf(AutomaticSetupKind.KEX, AutomaticSetupKind.ZBOOT, AutomaticSetupKind.KEXACK)

        val EnglishCopy =
            ChatNoteCopy { id, args ->
                val text = ChatResourceText.english(id)
                if (args.isEmpty()) text else String.format(text, *args)
            }
    }
}
