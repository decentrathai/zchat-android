package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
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
import java.util.concurrent.atomic.AtomicInteger

/**
 * Fable review of 2db2887f2 (FABLE_REVIEW_2db2887f2.md), with ZC-2878's RED
 * ([ACallOrReconnectTapAsksWithPriceBeforePayingItsOwnKeyExchangeTest]). Owner W-262 / W-261.3: a Call, Reconnect or
 * Rotate on-chain handshake is paid only on an answer that named its count and price; "If you cancel, nothing is paid".
 *
 * ZC-2882 (high) — Cancel on the Call/Reconnect ZBOOT question does not stop the payment. A Tunnel we started, the contact's
 * relay key unknown, our ZBOOT undelivered, no allowance, the standing consent on: askTapZbootPrice records nothing on the
 * decline, so the next block (retryPendingTunnelZboots) or a chat open pays our ZBOOT under the standing consent. The tap
 * also lifts a durable setup withdrawal (userStartsSetupAgain) that Cancel does not put back.
 * - x1 / x2 Call / Reconnect, Cancel, three blocks and a chat open: nothing paid;
 * - x3 / x4 the same with the automatic setup withdrawn before the tap: after Cancel it is still withdrawn.
 *
 * ZC-2883 (medium) — a quoted sender that fails re-arms the marker to null, and the replaced marker (our rotated-away
 * identity) is put back only on the automatic refusal; a later automatic trigger then pays that re-delivery under the
 * standing consent, also after a restart. A Tunnel with our old identity delivered and the contact's relay key unknown,
 * the wallet failing the first build:
 * - y1 Rotate confirmed for 1, its sender fails; three blocks and a chat open pay nothing;
 * - y2 the same, then a restart (a new screen, the process state gone): three blocks and a chat open pay nothing;
 * - y3 Reconnect after an earlier build's rotation, Pay, its sender fails; three blocks and a chat open pay nothing.
 *
 * ZC-2884 (medium) — the relay-ready branches, with a publisher registered that takes nothing (0 acks):
 * - z1 / z2 Call / Reconnect: the relays are tried, then the priced question opens, nothing paid;
 * - z3 / z4 Cancel there: three blocks and a chat open pay nothing;
 * - z5 / z6 our own address: nothing asked, nothing paid;
 * - z7 Rotate confirmed for 1 with two eligible Tunnel contacts: exactly 1 paid.
 *
 * GUARDS: gx with no tap the ZC-2882 Tunnel pays our ZBOOT on a block under the standing consent (the fixture reaches the
 * payer: x1..x4 are not vacuous); gy an earlier build's rotation with no tap pays nothing on blocks and a chat open.
 * Every address, key and id is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ATapOrRotateAnswerHoldsAfterCancelFailureAndRelayMissTest {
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

    // ---- ZC-2882 ----

    @Test
    fun `x1 - ZC-2882 - Call tap - no contact relay key - Cancel - blocks and a chat open pay nothing`() =
        runBlocking { cancelThenNothing(tunnelWeStarted(288201), Tap.CALL) }

    @Test
    fun `x2 - ZC-2882 - Reconnect tap - no contact relay key - Cancel - blocks and a chat open pay nothing`() =
        runBlocking { cancelThenNothing(tunnelWeStarted(288202), Tap.RECONNECT) }

    @Test
    fun `x3 - ZC-2882 - Call tap - Cancel leaves a withdrawn automatic setup withdrawn`() =
        runBlocking { cancelKeepsTheWithdrawal(tunnelWeStarted(288203), Tap.CALL) }

    @Test
    fun `x4 - ZC-2882 - Reconnect tap - Cancel leaves a withdrawn automatic setup withdrawn`() =
        runBlocking { cancelKeepsTheWithdrawal(tunnelWeStarted(288204), Tap.RECONNECT) }

    @Test
    fun `gx - GUARD - the ZC-2882 Tunnel with no tap pays our ZBOOT on a block under the standing consent`() =
        runBlocking {
            val setup = tunnelWeStarted(288205)
            blocksAndChatOpen(setup)
            assertEquals(
                "fixture: with no tap the block retry did not pay our ZBOOT under the standing consent (x1..x4 would be vacuous)",
                1,
                setup.seam.proposalRequests.get(),
            )
        }

    // ---- ZC-2883 ----

    @Test
    fun `y1 - ZC-2883 - Rotate confirmed for 1 - its sender fails - blocks and a chat open pay nothing`() =
        runBlocking {
            val setup = deliveredTunnelNoRelayKey(288301, failFirstBuild = true)
            rotateQuoted(setup.vm, 1)
            awaitIdle(setup.vm)
            settle(setup)
            assertEquals("fixture: the quoted Rotate sender built nothing", 1, setup.seam.proposalRequests.get())
            assertEquals("fixture: the quoted Rotate sender's build did not fail", 0, setup.seam.submits.get())
            blocksAndChatOpen(setup)
            assertEquals(
                "after the quoted Rotate sender failed, a later block or chat open paid ${setup.seam.submits.get()} re-delivery " +
                    "of our rotated identity under the standing consent (ZC-2883)",
                0,
                setup.seam.submits.get(),
            )
        }

    @Test
    fun `y2 - ZC-2883 - Rotate confirmed for 1 - its sender fails - after a restart blocks and a chat open pay nothing`() =
        runBlocking {
            val setup = deliveredTunnelNoRelayKey(288302, failFirstBuild = true)
            rotateQuoted(setup.vm, 1)
            awaitIdle(setup.vm)
            settle(setup)
            assertEquals("fixture: the quoted Rotate sender's build did not fail", 0, setup.seam.submits.get())
            // A restart: the process state goes, a new screen over the same store, a working wallet.
            AutoSpendVm.resetProcessState()
            AutoSpendVm.setHistoryRead(true)
            val seam = HandshakeSeam(setup.chat.peer)
            val heights = HeightFeed()
            val restarted = Setup(setup.chat, setup.store, heights, seam, screenOf(setup.store, seam, heights))
            blocksAndChatOpen(restarted)
            assertEquals(
                "after the quoted Rotate sender failed and a restart, a block or chat open paid ${seam.submits.get()} " +
                    "re-delivery of our rotated identity under the standing consent (ZC-2883)",
                0,
                seam.submits.get(),
            )
        }

    @Test
    fun `y3 - ZC-2883 - Reconnect after a rotation - Pay - its sender fails - blocks and a chat open pay nothing`() =
        runBlocking {
            val setup = deliveredTunnelNoRelayKey(288303, failFirstBuild = true)
            rotatedOnAnEarlierBuild(setup)
            tap(setup, Tap.RECONNECT)
            settle(setup)
            assertEquals("fixture: the Reconnect tap built before its question", 0, setup.seam.proposalRequests.get())
            assertNotNull("fixture: the Reconnect tap opened no question (state ${state(setup)})", question(setup))
            setup.vm.confirmPaidAction()
            awaitIdle(setup.vm)
            settle(setup)
            assertEquals("fixture: the Pay's sender built nothing", 1, setup.seam.proposalRequests.get())
            assertEquals("fixture: the Pay's sender's build did not fail", 0, setup.seam.submits.get())
            blocksAndChatOpen(setup)
            assertEquals(
                "after the Reconnect Pay's sender failed, a later block or chat open paid ${setup.seam.submits.get()} " +
                    "re-delivery of our rotated identity under the standing consent (ZC-2883)",
                0,
                setup.seam.submits.get(),
            )
        }

    @Test
    fun `gy - GUARD - an earlier build's rotation with no tap pays nothing on blocks and a chat open`() =
        runBlocking {
            val setup = deliveredTunnelNoRelayKey(288304, failFirstBuild = false)
            rotatedOnAnEarlierBuild(setup)
            blocksAndChatOpen(setup)
            assertEquals("an unquoted re-delivery of a rotated identity was paid", 0, setup.seam.proposalRequests.get())
        }

    // ---- ZC-2884 ----

    @Test
    fun `z1 - ZC-2884 - Call tap - relays ready, 0 acks - the relays are tried, then a priced question, nothing paid`() =
        runBlocking { relaysMissThenQuestion(relayReadyTunnel(288401), Tap.CALL) }

    @Test
    fun `z2 - ZC-2884 - Reconnect tap - relays ready, 0 acks - the relays are tried, then a priced question, nothing paid`() =
        runBlocking { relaysMissThenQuestion(relayReadyTunnel(288402), Tap.RECONNECT) }

    @Test
    fun `z3 - ZC-2884 - Call tap - relays ready, 0 acks - Cancel - blocks and a chat open pay nothing`() =
        runBlocking {
            val setup = relayReadyTunnel(288403)
            relaysMissThenQuestion(setup, Tap.CALL)
            cancelAndCheck(setup, Tap.CALL)
        }

    @Test
    fun `z4 - ZC-2884 - Reconnect tap - relays ready, 0 acks - Cancel - blocks and a chat open pay nothing`() =
        runBlocking {
            val setup = relayReadyTunnel(288404)
            relaysMissThenQuestion(setup, Tap.RECONNECT)
            cancelAndCheck(setup, Tap.RECONNECT)
        }

    @Test
    fun `z5 - ZC-2884 - own address - Call tap - relays ready, 0 acks - nothing asked, nothing paid`() =
        runBlocking { ownAddressAsksNothing(relayReadyTunnel(288405, self = true), Tap.CALL) }

    @Test
    fun `z6 - ZC-2884 - own address - Reconnect tap - relays ready, 0 acks - nothing asked, nothing paid`() =
        runBlocking { ownAddressAsksNothing(relayReadyTunnel(288406, self = true), Tap.RECONNECT) }

    @Test
    fun `z7 - ZC-2884 - Rotate confirmed for 1 - two eligible contacts - relays ready, 0 acks - exactly 1 paid`() =
        runBlocking {
            val setup = twoDeliveredTunnels(288407)
            assertEquals("fixture: two contacts may need an on-chain re-sync", 2, setup.vm.rotationConfirmTransactions())
            setup.chat.relays(acks = 0)
            rotateQuoted(setup.vm, 1)
            awaitIdle(setup.vm)
            settle(setup)
            blocksAndChatOpen(setup)
            assertEquals(
                "Rotate confirmed for 1 on-chain re-sync with two eligible contacts paid ${setup.seam.proposalRequests.get()}",
                1,
                setup.seam.proposalRequests.get(),
            )
        }

    // ---- cases ----

    private enum class Tap(
        val label: String,
    ) {
        CALL("Call"),
        RECONNECT("Reconnect"),
    }

    private suspend fun cancelThenNothing(
        setup: Setup,
        tap: Tap,
    ) {
        tap(setup, tap)
        settle(setup)
        assertEquals("fixture: the ${tap.label} tap paid before its question", 0, setup.seam.proposalRequests.get())
        assertNotNull("fixture: the ${tap.label} tap opened no question (state ${state(setup)})", question(setup))
        cancelAndCheck(setup, tap)
    }

    private suspend fun cancelAndCheck(
        setup: Setup,
        tap: Tap,
    ) {
        setup.vm.dismissPaidAction()
        awaitIdle(setup.vm)
        blocksAndChatOpen(setup)
        assertEquals(
            "after Cancel on the ${tap.label} tap's question, a later block or chat open paid " +
                "${setup.seam.proposalRequests.get()} under the standing consent (ZC-2882: \"If you cancel, nothing is paid\")",
            0,
            setup.seam.proposalRequests.get(),
        )
    }

    private suspend fun cancelKeepsTheWithdrawal(
        setup: Setup,
        tap: Tap,
    ) {
        setup.chat.prefs.setupWithdrawn += setup.chat.peer
        tap(setup, tap)
        settle(setup)
        assertEquals("fixture: the ${tap.label} tap paid before its question", 0, setup.seam.proposalRequests.get())
        assertNotNull("fixture: the ${tap.label} tap opened no question (state ${state(setup)})", question(setup))
        setup.vm.dismissPaidAction()
        awaitIdle(setup.vm)
        assertTrue(
            "Cancel on the ${tap.label} tap's question left the contact's withdrawn automatic setup lifted (ZC-2882)",
            setup.chat.peer in setup.chat.prefs.setupWithdrawn,
        )
        blocksAndChatOpen(setup)
        assertEquals("after Cancel with the setup withdrawn, a block or chat open paid", 0, setup.seam.proposalRequests.get())
    }

    private suspend fun relaysMissThenQuestion(
        setup: Setup,
        tap: Tap,
    ) {
        tap(setup, tap)
        settle(setup)
        assertTrue("the ${tap.label} tap did not try the ready relays first", setup.chat.publishes.isNotEmpty())
        assertEquals(
            "the ${tap.label} tap paid ${setup.seam.proposalRequests.get()} after the relays took nothing, before any question",
            0,
            setup.seam.proposalRequests.get(),
        )
        val asked = question(setup)
        assertNotNull("the relays took nothing and the ${tap.label} tap opened no priced question (state ${state(setup)})", asked)
        assertTrue("the ${tap.label} question names no on-chain count: $asked", asked!!.onChainMessages >= 1)
        assertTrue("the ${tap.label} question names no price: $asked", asked.totalCost.value > 0L)
    }

    private suspend fun ownAddressAsksNothing(
        setup: Setup,
        tap: Tap,
    ) {
        tap(setup, tap)
        settle(setup)
        assertEquals("the ${tap.label} tap to our own address paid", 0, setup.seam.proposalRequests.get())
        assertNull("the ${tap.label} tap to our own address opened a question (state ${state(setup)})", question(setup))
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

    private fun state(setup: Setup): SendMessageState = setup.vm.sendMessageState.value

    private fun question(setup: Setup) = (state(setup) as? SendMessageState.NeedsPaidActionConfirmation)?.confirmation

    /** Three blocks, each with the block retry (retryPendingTunnelZboots), then a chat open, then [settle]. */
    private suspend fun blocksAndChatOpen(setup: Setup) {
        repeat(3) {
            setup.heights.advance()
            awaitIdle(setup.vm)
            val height = setup.heights.height.value!!
            tick(setup.vm, height.value)
            awaitIdle(setup.vm)
        }
        setup.vm.ensureNostrBootstrapSent(setup.chat.peer)
        awaitIdle(setup.vm)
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

    private fun rotateQuoted(
        vm: ChatViewModel,
        quoted: Int,
    ): Int = vm.rotateNostrIdentity(quoted)

    // ---- fixture ----

    /** [ClaimMarkChat]'s store with the pin, the mode-change guard, the moved mark, the rotation index and the chat list. */
    private class MarkStore(
        val chat: ClaimMarkChat,
    ) {
        val explicit: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val moved: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val rotation = AtomicInteger(0)
        val chats: MutableSet<String> = ConcurrentHashMap.newKeySet<String>().apply { add(chat.peer) }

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
                    "getNostrRotationIndex" -> rotation.get()
                    "setNostrRotationIndex" -> {
                        rotation.set(a[0] as Int)
                        typed(method)
                    }
                    "getAllPeerToConvIdMappings" -> chats.associateWith { HandshakeHarness.CONV_ID }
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
    )

    private suspend fun base(
        seed: Int,
        seam: (String) -> HandshakeSeam = { HandshakeSeam(it) },
    ): Setup {
        val chat = ClaimMarkChat(SyntheticUnifiedAddress.mainnet(seed = seed), firstContact = false)
        val store = MarkStore(chat)
        chat.maps.modes[chat.peer] = ConversationMode.TUNNEL
        chat.prefs.ownBootSent = true
        chat.prefs.e2ePeerKey[chat.peer] = E2EEncryption.generateKeyPair().publicKey
        val heights = HeightFeed()
        val s = seam(chat.peer)
        return Setup(chat, store, heights, s, screenOf(store, s, heights))
    }

    /** ZC-2882: a Tunnel we started, the contact's relay key unknown, our ZBOOT undelivered, no allowance, consent on. */
    private suspend fun tunnelWeStarted(seed: Int): Setup {
        val setup = base(seed)
        assertTrue("fixture: the standing consent is given", setup.chat.prefs.consent)
        assertNull("fixture: no contact relay key", setup.chat.maps.nostr[setup.chat.peer])
        assertNull("fixture: our ZBOOT was never delivered", setup.chat.maps.sentNostrBoot[setup.chat.peer])
        assertFalse("fixture: no question quoted our ZBOOT", setup.chat.peer in setup.chat.maps.zbootQuoted)
        return setup
    }

    /** ZC-2884: the ZC-2873 Tunnel (contact relay key bound, our ZBOOT undelivered), a publisher that takes nothing. */
    private suspend fun relayReadyTunnel(
        seed: Int,
        self: Boolean = false,
    ): Setup {
        val setup = base(seed)
        setup.chat.maps.nostr[setup.chat.peer] = relayKey(seed % 97)
        if (self) setup.chat.prefs.selfAddresses += setup.chat.peer
        setup.chat.relays(acks = 0)
        assertNull("fixture: our ZBOOT was never delivered", setup.chat.maps.sentNostrBoot[setup.chat.peer])
        return setup
    }

    /**
     * ZC-2883: an established Tunnel whose relays took our ZBOOT earlier (the delivered marker names our index-0 identity),
     * then the contact's relay key gone and the relays unreachable. [failFirstBuild]: the wallet fails the first build.
     */
    private suspend fun deliveredTunnelNoRelayKey(
        seed: Int,
        failFirstBuild: Boolean,
    ): Setup {
        val setup =
            base(seed) { peer ->
                HandshakeSeam(peer, failFirstProposalWith = if (failFirstBuild) IllegalStateException(SYNTHETIC_BUILD_FAILURE) else null)
            }
        deliverOverRelays(setup, setup.chat.peer, seed)
        val relayKeys = setup.chat.maps.nostr
        relayKeys.remove(setup.chat.peer)
        assertEquals("fixture: nothing built yet", 0, setup.seam.proposalRequests.get())
        return setup
    }

    private suspend fun deliverOverRelays(
        setup: Setup,
        peer: String,
        seed: Int,
    ) {
        setup.chat.maps.nostr[peer] = relayKey(seed % 97)
        setup.chat.relays(acks = 1)
        setup.vm.ensureNostrBootstrapSent(peer)
        awaitIdle(setup.vm)
        NostrChatBridge.unregisterPublisher()
        assertNotNull("fixture: the relays took our ZBOOT earlier (delivered marker set)", setup.chat.maps.sentNostrBoot[peer])
    }

    /** What a rotation on an earlier build leaves: the index up, our own-boot flag down, the marker naming the old identity. */
    private fun rotatedOnAnEarlierBuild(setup: Setup) {
        val old = setup.chat.maps.sentNostrBoot[setup.chat.peer]
        setup.store.rotation.set(1)
        setup.chat.prefs.ownBootSent = false
        assertEquals("fixture: the marker still names the old identity", old, setup.chat.maps.sentNostrBoot[setup.chat.peer])
    }

    /** ZC-2884 z7: two established Tunnel contacts (keys and relay keys bound, our old identity delivered to both). */
    private suspend fun twoDeliveredTunnels(seed: Int): Setup {
        val setup = base(seed)
        deliverOverRelays(setup, setup.chat.peer, seed)
        val second = SyntheticUnifiedAddress.mainnet(seed = seed + 50)
        setup.chat.prefs.ourKeyStore[second] = setup.chat.prefs.ourKeys.publicKey to setup.chat.prefs.ourKeys.privateKey
        setup.chat.prefs.e2ePeerKey[second] = E2EEncryption.generateKeyPair().publicKey
        setup.chat.maps.modes[second] = ConversationMode.TUNNEL
        setup.chat.maps.nostr[second] = relayKey((seed + 50) % 97)
        val markers = setup.chat.maps.sentNostrBoot
        markers[second] = markers.getValue(setup.chat.peer)
        setup.store.chats += second
        assertEquals("fixture: nothing built yet", 0, setup.seam.proposalRequests.get())
        return setup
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
        // The question opens on the send state (SendMessageState.NeedsPaidActionConfirmation).
        val sendState = MutableStateFlow<SendMessageState>(SendMessageState.Idle)
        AutoSpendVm.setField(vm, "_sendMessageState", sendState)
        AutoSpendVm.setField(vm, "sendMessageState", sendState)
        return vm
    }

    private companion object {
        const val SETTLE_MS = 2_000L
        const val POLL_MS = 10L
        const val SYNTHETIC_BUILD_FAILURE = "synthetic: the wallet could not build this transaction"

        val EnglishCopy =
            ChatNoteCopy { id, args ->
                val text = ChatResourceText.english(id)
                if (args.isEmpty()) text else String.format(text, *args)
            }
    }
}
