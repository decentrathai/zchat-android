package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EKeyPair
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ChatListState
import co.electriccoin.zcash.ui.screen.chat.model.ChatMessage
import co.electriccoin.zcash.ui.screen.chat.model.ChatNoteCopy
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ClaimMarkChat.Companion.relayKey
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ClaimMarkChat.Companion.v3Boot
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
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * ZC-2861 (high, money-path rule 1; owner W-261.3 "Show count + price"; Fable design memo ZC-2856/2860 finding 4, review of
 * 1bdf36876 check 3) — Rotate key's on-chain fallback, and every automatic re-delivery of a rotated identity after a failed
 * announce (the reply to the contact's ZBOOT, the block retry, a chat open; the KEXACK receipt and the key-decision resume
 * call the same sender), pays one ZBOOT per non-Open contact under the standing consent, and no question named the count
 * or the price. The rule: an on-chain re-delivery of our rotated identity is paid only against a confirmed Rotate quote,
 * at most as many as it priced; with no such quote it goes over the relays or not at all.
 *
 * - v1, v2 the count the confirmation shows ([ROTATION_COUNT]): an established Tunnel contact may need one on-chain
 *   re-sync; an Open contact none (its fallback never goes on-chain).
 * - q1 the confirmed quote of one, relays unreachable: the one re-sync it priced is paid (the durable fallback stays).
 * - q0 a confirmed quote of none, relays unreachable: nothing paid although the contact is an established Tunnel.
 * - n1 Rotate with no quote (the old call): relays unreachable, nothing paid.
 * - o1..o3 a rotation an earlier build left (index up, our own-boot flag down, the delivered marker naming the old
 *   identity, no Rotate quote stored), relays unreachable: the reply to the contact's ZBOOT, three block retries, a chat
 *   open each pay nothing. o1 fails at 5fb1e11b7; o2 and o3 pass there and stay as guards for the fix (the block retry
 *   and a chat open must not start paying a rotated identity's re-delivery once a Rotate quote can exist).
 *
 * Fixtures as [ContactBootstrappedTunnelReplyAndRotationPayNoUnquotedZbootTest] (its control rc is the established Tunnel
 * of q1/q0/n1). Named as the fix adds them: `rotationConfirmTransactions(): Int` and `rotateNostrIdentity(quotedTransactions:
 * Int): Int` on ChatViewModel. Every address, key and id is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RotateKeyPaysOnlyWhatItsQuestionPricedTest {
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

    // ---- v1 the count the Rotate confirmation shows ----

    @Test
    fun `v1 - the Rotate confirmation counts an established Tunnel contact as one possible on-chain re-sync`() =
        runBlocking {
            val setup = establishedTunnel(seed = 28610)
            assertEquals(
                "the Rotate confirmation's count for one established Tunnel contact with the relays unreachable",
                1,
                rotationCount(setup.vm),
            )
        }

    @Test
    fun `v2 - the Rotate confirmation counts no re-sync for an Open contact`() =
        runBlocking {
            val setup = establishedTunnel(seed = 28612)
            setup.chat.maps.modes[setup.chat.peer] = ConversationMode.OPEN
            assertEquals("an Open contact's rotation never goes on-chain, so the count is 0", 0, rotationCount(setup.vm))
        }

    // ---- q the confirmed Rotate quote caps the on-chain fallback ----

    @Test
    fun `q1 - Rotate confirmed for one re-sync - relays unreachable - the one priced re-sync is paid`() =
        runBlocking {
            val setup = establishedTunnel(seed = 28614)
            rotateQuoted(setup.vm, 1)
            awaitIdle(setup.vm)
            assertEquals("fixture: the rotation index went up", 1, setup.store.rotation.get())
            settle(setup)
            assertEquals("the confirmed Rotate quote of 1 re-sync paid ${setup.chat.proposals()}", 1, setup.chat.proposals())
        }

    @Test
    fun `q0 - Rotate confirmed for no re-sync - relays unreachable - nothing paid`() =
        runBlocking {
            val setup = establishedTunnel(seed = 28616)
            rotateQuoted(setup.vm, 0)
            awaitIdle(setup.vm)
            assertEquals("fixture: the rotation index went up", 1, setup.store.rotation.get())
            settle(setup)
            assertEquals(
                "Rotate key's question priced 0 on-chain re-syncs, yet its fallback paid ${setup.chat.proposals()} (ZC-2861)",
                0,
                setup.chat.proposals(),
            )
        }

    @Test
    fun `n1 - Rotate with no confirmed quote - relays unreachable - nothing paid`() =
        runBlocking {
            val setup = establishedTunnel(seed = 28618)
            setup.vm.rotateNostrIdentity()
            awaitIdle(setup.vm)
            assertEquals("fixture: the rotation index went up", 1, setup.store.rotation.get())
            settle(setup)
            assertEquals(
                "Rotate key with no confirmed count and price paid ${setup.chat.proposals()} on-chain ZBOOT(s) under the " +
                    "standing consent (ZC-2861)",
                0,
                setup.chat.proposals(),
            )
        }

    // ---- o a rotation an earlier build left, no quote stored ----

    @Test
    fun `o1 - an earlier build's rotation with no quote - the contact's ZBOOT - our reply - relays unreachable - nothing paid`() =
        runBlocking {
            val setup = rotatedOnAnEarlierBuild(seed = 28620)
            val taken = setup.chat.route(setup.vm, v3Boot(setup.contact, setup.contactRelayKey))
            awaitIdle(setup.vm)
            assertTrue("fixture: the contact's verified ZBOOT was taken", taken)
            settle(setup)
            assertEquals(
                "the reply to the contact's ZBOOT re-delivered our rotated identity on-chain, ${setup.chat.proposals()} " +
                    "paid, no Rotate quote stored (ZC-2861)",
                0,
                setup.chat.proposals(),
            )
        }

    @Test
    fun `o2 - an earlier build's rotation with no quote - three block retries - relays unreachable - nothing paid`() =
        runBlocking {
            val setup = rotatedOnAnEarlierBuild(seed = 28622)
            repeat(3) {
                setup.heights.advance()
                awaitIdle(setup.vm)
                val height = setup.heights.height.value!!
                tick(setup.vm, height.value)
                awaitIdle(setup.vm)
            }
            settle(setup)
            assertEquals(
                "the block retry re-delivered our rotated identity on-chain, ${setup.chat.proposals()} paid, no Rotate " +
                    "quote stored (ZC-2861)",
                0,
                setup.chat.proposals(),
            )
        }

    @Test
    fun `o3 - an earlier build's rotation with no quote - a chat open - relays unreachable - nothing paid`() =
        runBlocking {
            val setup = rotatedOnAnEarlierBuild(seed = 28624)
            setup.vm.ensureNostrBootstrapSent(setup.chat.peer)
            awaitIdle(setup.vm)
            settle(setup)
            assertEquals(
                "a chat open re-delivered our rotated identity on-chain, ${setup.chat.proposals()} paid, no Rotate quote " +
                    "stored (ZC-2861)",
                0,
                setup.chat.proposals(),
            )
        }

    // ---- the API the fix adds ----

    private fun vmMethod(
        name: String,
        vararg params: Class<*>,
    ): Method =
        runCatching { ChatViewModel::class.java.getMethod(name, *params) }.getOrElse {
            fail(
                "ChatViewModel has no public $name(${params.joinToString { it.simpleName }}): the Rotate key confirmation " +
                    "cannot show or confirm a count and price of its on-chain re-syncs (ZC-2861, W-261.3)",
            )
            throw AssertionError()
        }

    private fun invoke(
        method: Method,
        vm: ChatViewModel,
        vararg args: Any,
    ): Any? =
        try {
            method.invoke(vm, *args)
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }

    private fun rotationCount(vm: ChatViewModel): Int = invoke(vmMethod(ROTATION_COUNT), vm) as Int

    private fun rotateQuoted(
        vm: ChatViewModel,
        quoted: Int,
    ): Int = invoke(vmMethod("rotateNostrIdentity", Integer.TYPE), vm, quoted) as Int

    // ---- fixture ----

    /** [ClaimMarkChat]'s store with the pin, the mode-change guard, the moved mark, the rotation index and the chat list. */
    private class MarkStore(
        val chat: ClaimMarkChat,
    ) {
        val explicit: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val moved: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val rotation = AtomicInteger(0)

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
        val contact: E2EKeyPair,
        val contactRelayKey: String,
    )

    /**
     * control rc's established Tunnel: Tunnel, not pinned, our key exchange out, the contact's key and relay key bound, the
     * relays took our ZBOOT earlier (its delivered marker stands, nothing paid), no ZBOOT allowance, the standing consent
     * given, then the relays unreachable (no publisher registered).
     */
    private suspend fun establishedTunnel(seed: Int): Setup {
        val chat = ClaimMarkChat(SyntheticUnifiedAddress.mainnet(seed = seed), firstContact = false)
        val store = MarkStore(chat)
        val contact = E2EEncryption.generateKeyPair()
        val contactRelayKey = relayKey(seed % 97)
        chat.maps.modes[chat.peer] = ConversationMode.TUNNEL
        chat.prefs.ownBootSent = true
        chat.prefs.e2ePeerKey[chat.peer] = contact.publicKey
        chat.maps.nostr[chat.peer] = contactRelayKey
        val heights = HeightFeed()
        val vm = screen(store, chat.seam, heights)

        chat.relays(acks = 1)
        vm.ensureNostrBootstrapSent(chat.peer)
        awaitIdle(vm)
        assertNotNull("fixture: the relays took our ZBOOT earlier (delivered marker set)", chat.maps.sentNostrBoot[chat.peer])
        NostrChatBridge.unregisterPublisher()

        assertTrue("fixture: the standing consent is given", chat.prefs.consent)
        assertFalse("fixture: the chat is not pinned", chat.peer in store.explicit)
        assertFalse("fixture: no question quoted our ZBOOT", chat.peer in chat.maps.zbootQuoted)
        assertEquals("fixture: nothing paid yet", 0, chat.proposals())
        return Setup(chat, store, heights, vm, contact, contactRelayKey)
    }

    /**
     * What a rotation on an earlier build leaves when its announce and its fallback both sent nothing: [establishedTunnel],
     * then the rotation index up, our own-boot flag down (rotateNostrIdentity re-arms it), the delivered marker still naming
     * the old identity, no Rotate quote stored.
     */
    private suspend fun rotatedOnAnEarlierBuild(seed: Int): Setup {
        val setup = establishedTunnel(seed)
        val oldMarker = setup.chat.maps.sentNostrBoot[setup.chat.peer]
        setup.store.rotation.set(1)
        setup.chat.prefs.ownBootSent = false
        assertEquals("fixture: the marker still names the old identity", oldMarker, setup.chat.maps.sentNostrBoot[setup.chat.peer])
        return setup
    }

    /** Three blocks land (a ZBOOT waiting for a block goes on), then up to [SETTLE_MS] for a payment. */
    private suspend fun settle(setup: Setup) {
        repeat(3) {
            setup.heights.advance()
            awaitIdle(setup.vm)
        }
        withTimeoutOrNull(SETTLE_MS) { while (setup.chat.proposals() < 2) delay(POLL_MS) }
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
        const val ROTATION_COUNT = "rotationConfirmTransactions"
        const val SETTLE_MS = 2_000L
        const val POLL_MS = 10L

        val EnglishCopy =
            ChatNoteCopy { id, args ->
                val text = ChatResourceText.english(id)
                if (args.isEmpty()) text else String.format(text, *args)
            }
    }
}
