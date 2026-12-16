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
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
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
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ZC-2642 round 4, Grok review rf4 of 843824282, the finding that reproduces (finding 3, Important): a switched row's
 * Retry (SR-B2) reserves the old FAILED row and removes it in `SwitchedRowClaim.replaced` once the new row is stored. A
 * CancellationException from that removal is rethrown before the tombstone and the hide are written, so after a restart
 * both copies are FAILED and retryable, and the message is paid twice. World and store: as
 * ASwitchedRowRetryDeletedRefusedOrHalfReplacedPaysOnceTest. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ASwitchedRowRetryCancelledOldRowRemovalPaysOnceTest {
    private val sendScopes = SendHarnessScopes()
    private val main = UnconfinedTestDispatcher()
    private var savedOwnHistoryRead = false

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
        clearStaticSendState()
        savedOwnHistoryRead = SeedDerivedE2EKeyProvider.processOwnHistoryRead.get()
        SeedDerivedE2EKeyProvider.processOwnHistoryRead.set(true)
        NostrChatBridge.unregisterChatNotifier()
        NostrChatBridge.registerPublisher { _, _ -> NostrChatBridge.PublishResult(1, "synthetic-rf4-publish") }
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
        clearStaticSendState()
    }

    /**
     * Grok r4 finding 3 (Important): the new row is stored and the old row's removal in `replaced()` throws a
     * CancellationException, which skips the tombstone and the hide. Wanted: after a restart the message is paid at most
     * once across both copies.
     */
    @Test
    fun `a cancellation during the old row removal leaves the message paid at most once across a restart`() =
        runBlocking<Unit> {
            val c = Chat(53)
            val vm = c.viewModel()
            val row = c.switchedRowFor(vm, TEXT)
            val proposalsBefore = c.proposals()
            var newRowCommitted = false
            var removalCancelled = false
            PaymentHarness.setField(
                vm,
                "zchatPreferences",
                c.storeWith { name, args ->
                    val written = args.firstOrNull() as? ZchatPreferences.PendingMessageData
                    when {
                        name == "commitPendingMessage" &&
                            written != null &&
                            written.peerAddress == c.peer &&
                            written.id != row.id &&
                            written.status != MessageStatus.FAILED.name -> {
                            newRowCommitted = true
                            PASS
                        }
                        name == "removePendingMessage" && args[0] == row.id && newRowCommitted && !removalCancelled -> {
                            removalCancelled = true
                            throw CancellationException("synthetic cancellation during the old row removal")
                        }
                        else -> PASS
                    }
                },
            )

            runCatching { vm.retryMessage(c.peer, row.id) }
            c.awaitSettled(vm)
            assertTrue(
                newRowCommitted && removalCancelled,
                "fixture: the old row's removal was never cancelled after the new row was stored",
            )
            val paidFirst = c.proposals() - proposalsBefore

            val paid = paidAfterRestartRetries(c, row.id) - proposalsBefore
            assertTrue(
                paid <= 1,
                "a cancellation during a switched-row Retry's old-row removal left the old row payable: the message was " +
                    "paid $paid times ($paidFirst before the restart; rows on disk ${c.storedRows().map { it.id to it.status }}, " +
                    "tombstoned ${row.id in c.proxy.getDeletedPendingRowIds()}, hidden ${row.id in c.proxy.getHiddenMessageIds()})",
            )
        }

    /** A restart (memory-only state cleared), then a Retry of every FAILED copy shown and of [oldRowId]; the proposal count. */
    private suspend fun paidAfterRestartRetries(
        c: Chat,
        oldRowId: String,
    ): Int {
        clearStaticSendState()
        LiveSenders.resetForTest()
        val restarted = c.viewModel()
        c.rehydrate(restarted)
        val ids = c.outgoingRows(restarted).filter { it.text == TEXT && it.status == MessageStatus.FAILED }.map { it.id } + oldRowId
        for (id in ids.distinct()) {
            runCatching { restarted.retryMessage(c.peer, id) }
            c.awaitSettled(restarted)
            if (HandshakeHarness.sendMessageState(restarted).javaClass.simpleName == QUESTION) {
                restarted.confirmPaidAction()
                c.awaitSettled(restarted)
            }
        }
        return c.proposals()
    }

    private fun reservedSet(): MutableSet<*> {
        val companion = ChatViewModel::class.java.declaredClasses.firstOrNull { it.simpleName == "Companion" }
        val owners = listOfNotNull(ChatViewModel::class.java, companion)
        for (owner in owners) {
            val field = owner.declaredFields.firstOrNull { it.name == "reservedSwitchedRows" } ?: continue
            field.isAccessible = true
            val holder = if (Modifier.isStatic(field.modifiers)) null else owner.getDeclaredField("INSTANCE").get(null)
            return field.get(holder) as MutableSet<*>
        }
        throw AssertionError("ChatViewModel keeps no reservedSwitchedRows set")
    }

    private fun reserved(rowId: String): Boolean = rowId in reservedSet()

    /** The process-wide send state a new process starts without: the Tunnel queue and the memory-only reservations. */
    private fun clearStaticSendState() {
        for (name in listOf("tunnelPendingPayloads", "tunnelQueueRehydrated")) {
            val field =
                ChatViewModel::class.java.declaredFields.firstOrNull { it.name == name && Modifier.isStatic(it.modifiers) } ?: continue
            field.isAccessible = true
            (field.get(null) as? MutableMap<*, *>)?.clear()
            (field.get(null) as? MutableCollection<*>)?.clear()
        }
        reservedSet().clear()
    }

    /** As the round-3 test's chat, plus drafts, hides and tombstones kept by the store. */
    private inner class Chat(
        val n: Int,
    ) {
        val peer: String = SyntheticUnifiedAddress.mainnet(6_800 + n)
        val base = PaidChatFixture(peer, ConversationMode.TUNNEL)
        val relayKey: String = "%064x".format(n.toLong() * 0x2545f491L + 0x1234567L)
        private val identity = E2EEncryption.generateKeyPair()
        val pubkeys: MutableMap<String, String> = ConcurrentHashMap()
        private val relays: MutableMap<String, String> = ConcurrentHashMap()
        val explicit: MutableSet<String> = ConcurrentHashMap.newKeySet()
        private val bootSigs: MutableSet<String> = ConcurrentHashMap.newKeySet()
        private val epochs: MutableMap<String, Long> = ConcurrentHashMap()
        val sentBoot: MutableMap<String, String> = ConcurrentHashMap()
        val drafts: MutableMap<String, String> = ConcurrentHashMap()
        private val hidden: MutableSet<String> = ConcurrentHashMap.newKeySet()
        private val tombstones: MutableSet<String> = ConcurrentHashMap.newKeySet()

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
                    "getDraft" -> drafts[str(0)]
                    "setDraft" -> put(drafts, str(0), args!![1] as String?)
                    "hideMessage" -> {
                        hidden.add(str(0))
                        true
                    }
                    "getHiddenMessageIds" -> hidden.toSet()
                    "markPendingRowDeleted" -> {
                        tombstones.add(str(0))
                        true
                    }
                    "getDeletedPendingRowIds" -> tombstones.toSet()
                    else ->
                        try {
                            method.invoke(base.proxy, *(args ?: emptyArray()))
                        } catch (e: InvocationTargetException) {
                            throw e.targetException
                        }
                }.let { if (method.returnType == Void.TYPE) null else it }
            } as ZchatPreferences

        /** [proxy] with [hook] first: a hook result other than [PASS] answers the call; [PASS] lets [proxy] answer. */
        fun storeWith(hook: (String, Array<out Any?>) -> Any?): ZchatPreferences =
            Proxy.newProxyInstance(
                ZchatPreferences::class.java.classLoader,
                arrayOf(ZchatPreferences::class.java),
            ) { p, method, args ->
                when (method.name) {
                    "toString" -> "HookedChatStore"
                    "hashCode" -> System.identityHashCode(p)
                    "equals" -> p === args?.get(0)
                    else -> {
                        val a = args ?: emptyArray()
                        val answer = hook(method.name, a)
                        if (answer !== PASS) {
                            answer
                        } else {
                            try {
                                method.invoke(proxy, *a)
                            } catch (e: InvocationTargetException) {
                                throw e.targetException
                            }
                        }
                    }
                }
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

        /** A Tunnel send queued for the relay key, the switch to Shielded, the contact's ZBOOT: the switched FAILED row. */
        suspend fun switchedRowFor(
            vm: ChatViewModel,
            text: String,
        ): ChatMessage {
            assertTrue(vm.sendMessage(peer, text), "fixture: the Tunnel send was refused, state ${HandshakeHarness.sendMessageState(vm)}")
            awaitSettled(vm)
            vm.changeConversationMode(peer, ConversationMode.VAULT)
            awaitSettled(vm)
            assertEquals(ConversationMode.VAULT, base.mode, "fixture: the switch did not take")
            val signed = ZBootMessage.signedDataFor(PaidChatFixture.CONV_ID, relayKey, RelayKeyBinding.RELAY, 1)
            val boot =
                ZBootMessage(
                    convId = PaidChatFixture.CONV_ID,
                    senderNostrPubkeyHex = relayKey,
                    relayUrl = RelayKeyBinding.RELAY,
                    signature = E2EEncryption.sign(identity.privateKey, signed),
                    epoch = 1,
                    version = 3,
                ).serialize()
            invoke(vm, "routeIncomingBoot", peer, boot)
            awaitSettled(vm)
            assertEquals(relayKey, pubkeys[peer], "fixture: the ZBOOT was not accepted")
            val row = outgoingRows(vm).singleOrNull { it.text == text } ?: fail("no row for the queued text: ${outgoingRows(vm)}")
            assertEquals(MessageStatus.FAILED, row.status, "fixture: the queued text's row is not FAILED: $row")
            assertTrue(storedRows().any { it.id == row.id }, "fixture: the switched row is not stored")
            return row
        }

        suspend fun rehydrate(vm: ChatViewModel) {
            invoke(vm, "loadPendingMessagesFromPrefs")
            awaitSettled(vm)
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
        const val TEXT = "synthetic switched row text sent once at most"

        /** A hook's answer that lets the chat's store answer instead. */
        val PASS = Any()
    }
}
