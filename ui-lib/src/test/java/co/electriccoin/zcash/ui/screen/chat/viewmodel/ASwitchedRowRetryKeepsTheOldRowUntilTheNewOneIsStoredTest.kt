package co.electriccoin.zcash.ui.screen.chat.viewmodel

import androidx.lifecycle.viewModelScope
import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.crypto.SeedDerivedE2EKeyProvider
import co.electriccoin.zcash.ui.screen.chat.crypto.ratchet.E2EMessageProcessor
import co.electriccoin.zcash.ui.screen.chat.crypto.ratchet.InMemoryRatchetStateStore
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ChatListState
import co.electriccoin.zcash.ui.screen.chat.model.ChatMessage
import co.electriccoin.zcash.ui.screen.chat.model.ChatSendCopy
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import co.electriccoin.zcash.ui.screen.chat.model.ZBootMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ZC-2642 round 3 (GPT review of 560e1d17d, finding 2). The Retry of a FAILED row a Shielded switch left (SR-B2) sends the
 * payload as a new Shielded send. At 560e1d17d Pay first takes the old row (claimSwitchedRow, ChatViewModel ~:20395:
 * `removePendingMessage`, on disk at once) and only then writes the replacement row (`commitPendingMessage`: the queued
 * path's writePendingRow ~:19870, or doSendMessage's fresh row ~:22819). When that commit fails, the only copy left is the
 * in-memory FAILED bubble and its best-effort `addPendingMessage` (keepUnstoredRowFailed). A process death before that
 * write is flushed loses a message the user had kept.
 *
 * Wanted: the old row is not removed from the disk before its replacement is durably stored (or the two are replaced
 * atomically). After the death and a restart the message is on disk exactly once, FAILED and retryable, with its text.
 *
 * The store: the chat's store, where `commitPendingMessage` of the contact's fresh rows throws (the store cannot save);
 * after that failure a FAILED row written with `addPendingMessage` (apply) is lost: the process dies before it is
 * flushed, and every later store call throws. The restart is a new ChatViewModel over the same disk, its rows read again.
 * World: as QueuedTunnelMessagesStayOffRelaysAfterShieldedSwitchTest (a Tunnel chat, both E2E keys held, the contact's
 * relay key unknown until its ZBOOT, then switched to Shielded). Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ASwitchedRowRetryKeepsTheOldRowUntilTheNewOneIsStoredTest {
    private val sendScopes = SendHarnessScopes()
    private val main = UnconfinedTestDispatcher()
    private var savedOwnHistoryRead = false

    /** As in the B2 test: runs what is due on Main and moves virtual time 100 ms, never to the end. */
    private fun pumpMain() {
        main.scheduler.advanceTimeBy(100L)
        main.scheduler.runCurrent()
    }

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(main)
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        FirstMessagePlanChat.resetOwedKexState()
        LiveSenders.resetForTest()
        clearTunnelQueue()
        savedOwnHistoryRead = SeedDerivedE2EKeyProvider.processOwnHistoryRead.get()
        SeedDerivedE2EKeyProvider.processOwnHistoryRead.set(true)
        NostrChatBridge.unregisterChatNotifier()
        NostrChatBridge.registerPublisher { _, _ -> NostrChatBridge.PublishResult(1, "synthetic-rf3-publish") }
    }

    @After
    fun tearDown() {
        NostrChatBridge.unregisterPublisher()
        SeedDerivedE2EKeyProvider.processOwnHistoryRead.set(savedOwnHistoryRead)
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
        FirstMessagePlanChat.resetOwedKexState()
        LiveSenders.resetForTest()
        clearTunnelQueue()
    }

    /** The B2-8 path: the Retry's question is open, another send starts, Pay queues the new row and its commit fails. */
    @Test
    fun `a queued switched-row Retry whose new row commit fails and the process dies keeps the message on disk`() =
        runBlocking<Unit> {
            val c = Chat(31)
            val vm = c.viewModel()
            c.queue(vm, LONG_TEXT)
            c.switchToShielded(vm)
            c.inboundBoot(vm, epoch = 1)
            val row = c.switchedRow(vm, LONG_TEXT)
            val proposalsBefore = c.proposals()

            vm.retryMessage(c.peer, row.id)
            c.awaitSettled(vm)
            val asked = HandshakeHarness.sendMessageState(vm)
            assertEquals(QUESTION, asked.javaClass.simpleName, "fixture: a several-memo Retry did not ask first, state $asked")
            PaymentHarness.setSendMessageState(vm, SendMessageState.Sending)
            val disk = CommitFailsThenDeath(c.proxy, c.peer)
            PaymentHarness.setField(vm, "zchatPreferences", disk.prefs)
            vm.confirmPaidAction()
            c.awaitSettled(vm)

            assertMessageKeptAfterRestart(c, disk, LONG_TEXT, "queued")
            assertEquals(0, c.proposals() - proposalsBefore, "a switched-row Retry whose new row was not stored paid")
        }

    /** The direct path: nothing else runs, the Retry sends at once and doSendMessage's fresh row commit fails. */
    @Test
    fun `a direct switched-row Retry whose new row commit fails and the process dies keeps the message on disk`() =
        runBlocking<Unit> {
            val c = Chat(32)
            val vm = c.viewModel()
            c.queue(vm, TEXT)
            c.switchToShielded(vm)
            c.inboundBoot(vm, epoch = 1)
            val row = c.switchedRow(vm, TEXT)
            val proposalsBefore = c.proposals()
            val disk = CommitFailsThenDeath(c.proxy, c.peer)
            PaymentHarness.setField(vm, "zchatPreferences", disk.prefs)

            vm.retryMessage(c.peer, row.id)
            c.awaitSettled(vm)

            assertMessageKeptAfterRestart(c, disk, TEXT, "direct")
            assertEquals(0, c.proposals() - proposalsBefore, "a switched-row Retry whose new row was not stored paid")
        }

    private suspend fun assertMessageKeptAfterRestart(
        c: Chat,
        disk: CommitFailsThenDeath,
        text: String,
        path: String,
    ) {
        assertTrue(disk.commitFailed, "fixture: the $path Retry never tried to store its new row")
        // Read at the death, before the restart could write anything.
        val onDisk = c.storedRows().filter { it.text == text }
        assertEquals(
            1,
            onDisk.size,
            "a $path switched-row Retry lost the message: the old row was removed from the disk before its new row was " +
                "stored, the new row's commit failed and the process died before the FAILED row's best-effort write was " +
                "flushed (copies on disk ${onDisk.map { it.id to it.status }}; FAILED write lost ${disk.died}; rows on disk " +
                "${c.storedRows().map { it.id to it.status }})",
        )
        val stored = onDisk.single()
        assertEquals(MessageStatus.FAILED.name, stored.status, "the $path Retry's kept row on disk is not FAILED")
        assertFalse(stored.isPending, "the $path Retry's kept row on disk is still pending")

        LiveSenders.resetForTest()
        val restarted = c.viewModel()
        c.rehydrate(restarted)
        val shown = c.outgoingRows(restarted).filter { it.text == text }
        assertEquals(1, shown.size, "after a restart the $path Retry's message is not shown once: ${shown.map { it.id to it.status }}")
        assertEquals(MessageStatus.FAILED, shown.single().status, "after a restart the $path Retry's message is not FAILED")
        assertTrue(ChatSendCopy.failureReasonFor(shown.single()) != null, "after a restart the $path Retry's message offers no Retry")
    }

    /**
     * [inner] as the disk sees it: `commitPendingMessage` of [peer]'s rows that are not FAILED throws ([commitFailed]);
     * after that failure a FAILED row of [peer] written with `addPendingMessage` (apply) never reaches [inner]: the process
     * dies before it is flushed ([died]), and every later store call throws. Every other write is durable when it returns.
     */
    private class CommitFailsThenDeath(
        private val inner: ZchatPreferences,
        private val peer: String,
    ) {
        @Volatile var commitFailed = false

        @Volatile var died = false

        val prefs: ZchatPreferences =
            Proxy.newProxyInstance(
                ZchatPreferences::class.java.classLoader,
                arrayOf(ZchatPreferences::class.java),
            ) { p, method, args ->
                when (method.name) {
                    "toString" -> "CommitFailsThenDeath"
                    "hashCode" -> System.identityHashCode(p)
                    "equals" -> p === args?.get(0)
                    else -> {
                        if (died) throw CancellationException("synthetic process death: ${method.name} never ran")
                        val row = args?.firstOrNull() as? ZchatPreferences.PendingMessageData
                        val peersRow = row != null && row.peerAddress == peer
                        val failedRow = peersRow && row.status == MessageStatus.FAILED.name
                        when {
                            peersRow && method.name == "commitPendingMessage" && !failedRow -> {
                                commitFailed = true
                                throw IllegalStateException("synthetic durable write failure")
                            }
                            commitFailed && failedRow && method.name == "addPendingMessage" -> {
                                died = true
                                null
                            }
                            else ->
                                try {
                                    method.invoke(inner, *(args ?: emptyArray()))
                                } catch (e: InvocationTargetException) {
                                    throw e.targetException
                                }
                        }
                    }
                }
            } as ZchatPreferences
    }

    private fun clearTunnelQueue() {
        for (name in listOf("tunnelPendingPayloads", "tunnelQueueRehydrated")) {
            val field =
                ChatViewModel::class.java.declaredFields.firstOrNull { it.name == name && Modifier.isStatic(it.modifiers) } ?: continue
            field.isAccessible = true
            (field.get(null) as? MutableMap<*, *>)?.clear()
            (field.get(null) as? MutableCollection<*>)?.clear()
        }
    }

    /**
     * The B2 test's chat (QueuedTunnelMessagesStayOffRelaysAfterShieldedSwitchTest.Chat, trimmed): one contact, a Tunnel
     * chat with both E2E keys held and the contact's relay key unknown until its ZBOOT arrives. The store is
     * PaidChatFixture's (rows, keys, mode, the 15,000 fee) with the relay key, the pinned mode and the ZBOOT bookkeeping
     * kept here.
     */
    private inner class Chat(
        val n: Int,
    ) {
        val peer: String = SyntheticUnifiedAddress.mainnet(6_700 + n)
        val base = PaidChatFixture(peer, ConversationMode.TUNNEL)
        val relayKey: String = "%064x".format(n.toLong() * 0x2545f491L + 0x1234567L)
        private val identity = E2EEncryption.generateKeyPair()
        val pubkeys: MutableMap<String, String> = ConcurrentHashMap()
        private val relays: MutableMap<String, String> = ConcurrentHashMap()
        val explicit: MutableSet<String> = ConcurrentHashMap.newKeySet()
        private val bootSigs: MutableSet<String> = ConcurrentHashMap.newKeySet()
        private val epochs: MutableMap<String, Long> = ConcurrentHashMap()
        val sentBoot: MutableMap<String, String> = ConcurrentHashMap()

        val proxy: ZchatPreferences =
            Proxy.newProxyInstance(
                ZchatPreferences::class.java.classLoader,
                arrayOf(ZchatPreferences::class.java),
            ) { _, method, args ->
                fun str(i: Int) = args!![i] as String
                when (method.name) {
                    "getPeerNostrPubkey" -> pubkeys[str(0)]
                    "setPeerNostrPubkey" -> put(pubkeys, str(0), args!![1] as String?)
                    "getPeerNostrRelay" -> relays[str(0)]
                    "setPeerNostrRelay" -> put(relays, str(0), args!![1] as String?)
                    "findPeerByNostrPubkey" -> pubkeys.entries.firstOrNull { it.value.equals(str(0), ignoreCase = true) }?.key
                    "getE2EPeerPublicKey" -> if (str(0) == peer) identity.publicKey else null
                    "isConversationModeExplicit" -> str(0) in explicit
                    "setConversationModeExplicit" -> explicit.add(str(0))
                    "hasProcessedBootSig" -> str(0) in bootSigs
                    "markBootSigProcessed" -> bootSigs.add(str(0))
                    "getPeerBootEpoch" -> epochs[str(0)] ?: 0L
                    "setPeerBootEpoch" -> epochs.put(str(0), args!![1] as Long)
                    "getSentNostrBootPubkey" -> sentBoot[str(0)]
                    "setSentNostrBootPubkey" -> {
                        put(sentBoot, str(0), args!![1] as String?)
                        true
                    }
                    "hasAcknowledgedMessageCost" -> true
                    "setAcknowledgedMessageCost" -> Unit
                    else ->
                        try {
                            method.invoke(base.proxy, *(args ?: emptyArray()))
                        } catch (e: InvocationTargetException) {
                            throw e.targetException
                        }
                }.let { if (method.returnType == Void.TYPE) null else it }
            } as ZchatPreferences

        private fun put(
            map: MutableMap<String, String>,
            key: String,
            value: String?,
        ) {
            if (value == null) map.remove(key) else map[key] = value
        }

        suspend fun viewModel(): ChatViewModel {
            val vm = HandshakeHarness.chatViewModelWith(proxy, base.seam).also(AutoSpendVm::wireBootstrapFields)
            val processors = ConcurrentHashMap<String, E2EMessageProcessor>()
            processors["$peer:${PaidChatFixture.CONV_ID}"] =
                E2EMessageProcessor(ByteArray(32) { 7 }, PaidChatFixture.CONV_ID, true, InMemoryRatchetStateStore())
            AutoSpendVm.setField(vm, "messageProcessors", processors)
            AutoSpendVm.setField(vm, "decryptedTextCache", ConcurrentHashMap<String, String>())
            AutoSpendVm.setField(vm, "pendingMessages", MutableStateFlow(emptyList<ChatMessage>()))
            AutoSpendVm.setField(vm, "messageQueue", mutableListOf<Any?>())
            AutoSpendVm.setField(vm, "_chatListState", MutableStateFlow<ChatListState>(ChatListState.Loading))
            AutoSpendVm.setField(vm, "_showCostDisclaimer", MutableStateFlow(false))
            AutoSpendVm.setField(vm, "_blockHeight", MutableStateFlow<Long?>(null))
            AutoSpendVm.setField(vm, "hiddenMessages", MutableStateFlow(emptySet<String>()))
            AutoSpendVm.setField(vm, "addressCache", NoOpAddressCache.proxy)
            AutoSpendVm.setField(vm, "replyRefSentinel", '\u0001')
            AutoSpendVm.setField(vm, "replyRefPrefix", "\u0001RPL:")
            AutoSpendVm.setField(vm, "replyPreviewSep", '\u001f')
            AutoSpendVm.setField(vm, "_restoredTypedText", MutableStateFlow<Any?>(null))
            return vm
        }

        fun proposals(): Int = base.seam.proposalRequests.get()

        fun storedRows(): List<ZchatPreferences.PendingMessageData> = proxy.getPendingMessages().filter { it.peerAddress == peer }

        @Suppress("UNCHECKED_CAST")
        fun pending(vm: ChatViewModel): MutableStateFlow<List<ChatMessage>> =
            ChatViewModel::class.java
                .getDeclaredField("pendingMessages")
                .apply { isAccessible = true }
                .get(vm) as MutableStateFlow<List<ChatMessage>>

        fun outgoingRows(vm: ChatViewModel): List<ChatMessage> = pending(vm).value.filter { it.isOutgoing && it.peerAddress == peer }

        /** A Tunnel send while the contact's relay key is unknown: queued, a `tunnel-wait-` row. */
        suspend fun queue(
            vm: ChatViewModel,
            text: String,
        ) {
            assertTrue(vm.sendMessage(peer, text), "fixture: the Tunnel send was refused, state ${HandshakeHarness.sendMessageState(vm)}")
            awaitSettled(vm)
        }

        /** The user switches the chat to Shielded. */
        suspend fun switchToShielded(vm: ChatViewModel) {
            vm.changeConversationMode(peer, ConversationMode.VAULT)
            awaitSettled(vm)
            assertEquals(ConversationMode.VAULT, base.mode, "fixture: the switch did not take")
            assertTrue(peer in explicit, "fixture: the switch is not the user's pin")
        }

        /** The contact's signed ZBOOT (v3), carrying its relay key: the queued texts become switched FAILED rows. */
        suspend fun inboundBoot(
            vm: ChatViewModel,
            epoch: Long,
        ) {
            val signed = ZBootMessage.signedDataFor(PaidChatFixture.CONV_ID, relayKey, RelayKeyBinding.RELAY, epoch)
            val boot =
                ZBootMessage(
                    convId = PaidChatFixture.CONV_ID,
                    senderNostrPubkeyHex = relayKey,
                    relayUrl = RelayKeyBinding.RELAY,
                    signature = E2EEncryption.sign(identity.privateKey, signed),
                    epoch = epoch,
                    version = 3,
                ).serialize()
            invoke(vm, "routeIncomingBoot", peer, boot)
            awaitSettled(vm)
            assertEquals(relayKey, pubkeys[peer], "fixture: the ZBOOT was not accepted")
        }

        /** A start of the app: the stored rows are read again (loadPendingMessagesFromPrefs). */
        suspend fun rehydrate(vm: ChatViewModel) {
            invoke(vm, "loadPendingMessagesFromPrefs")
            awaitSettled(vm)
        }

        /** The FAILED row the switch left for [text], shown and stored. */
        fun switchedRow(
            vm: ChatViewModel,
            text: String,
        ): ChatMessage {
            val row = outgoingRows(vm).singleOrNull { it.text == text } ?: fail("no row for the queued text: ${outgoingRows(vm)}")
            assertEquals(MessageStatus.FAILED, row.status, "fixture: the queued text's row is not FAILED: $row")
            assertTrue(storedRows().any { it.id == row.id }, "fixture: the switched row is not stored")
            return row
        }

        private fun invoke(
            vm: ChatViewModel,
            name: String,
            vararg args: Any,
        ): Any? {
            val method =
                ChatViewModel::class.java.declaredMethods.firstOrNull { it.name == name && it.parameterCount == args.size }
                    ?: throw AssertionError("ChatViewModel has no $name(${args.size} args)")
            method.isAccessible = true
            return try {
                method.invoke(vm, *args)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        }

        /** Runs the view model's coroutines until nothing is left, or a question is on screen. */
        suspend fun awaitSettled(vm: ChatViewModel) {
            val deadline = System.currentTimeMillis() + 20_000
            while (true) {
                pumpMain()
                if (HandshakeHarness.sendMessageState(vm).javaClass.simpleName == QUESTION) return
                if (vm.viewModelScope.coroutineContext.job.children
                        .none { it.isActive }
                ) {
                    break
                }
                if (System.currentTimeMillis() > deadline) {
                    fail("the view model did not settle (state ${HandshakeHarness.sendMessageState(vm)})")
                }
                delay(5)
            }
            HandshakeHarness.awaitIdle(vm)
        }
    }

    private companion object {
        const val QUESTION = "NeedsPaidActionConfirmation"
        const val TEXT = "synthetic switched row text kept until its new row is stored"

        /** A text long enough for several on-chain memos: its Shielded send asks first (LONG_MESSAGE). */
        val LONG_TEXT = "synthetic long switched row text kept until stored ".repeat(40)
    }
}
