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
 * ZC-2717, ZC-2718 (ZC-2642 round 4; Fable review of b9fc7823b findings 1, 3 and 5, Grok review rf3). Since round 3 a
 * switched row's Retry (SR-B2) only reserves the old FAILED row (`SwitchedRowClaim.reserve`, ChatViewModel ~:20425) and
 * removes it once the new row is committed (`replaced`, ~:20430). Four holes of that window, each pinned here:
 *
 * 1. (ZC-2717, Fable F1) The old bubble stays on screen while reserved; the user deletes it, and the run still commits a
 *    new row under a fresh id and pays the message. Wanted: a delete during the reservation stops the send: no new row
 *    stored, nothing paid.
 * 2. (ZC-2718, Fable F3) A run gate refuses the send after the reservation (here: the contact's key changed); the gate
 *    hands the text back to the composer (`restoreTypedText`) and the old FAILED row stays too: two copies, so Send plus
 *    Retry pays the message twice. Wanted: exactly one copy, the old FAILED row; the draft does not get the text.
 * 3. (Grok Important) The new row is committed, then the old row's removal throws: `replaced` logs it, the send goes on
 *    and pays, and the old FAILED row stays on disk; after a restart (the reserved set is memory-only) its Retry pays the
 *    same message again. Wanted: the message is paid at most once across both copies.
 * 4. (Grok Normal, Fable F5) A throw between `reserve()` and `runScope.launch` (here: the preamble's store read) leaves
 *    the row reserved for the rest of the process: its later Retry is refused as already claimed. Wanted: the throw
 *    releases the reservation; a Retry once storage works again sends and pays once.
 *
 * World: as ASwitchedRowRetryKeepsTheOldRowUntilTheNewOneIsStoredTest (a Tunnel chat, both E2E keys held, the contact's
 * relay key unknown until its ZBOOT, then switched to Shielded); the chat's store also keeps drafts, hides and
 * tombstones. Each test's store faults come from a hook over that store. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ASwitchedRowRetryDeletedRefusedOrHalfReplacedPaysOnceTest {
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

    /** ZC-2717: the user deletes the old FAILED bubble while the Retry holds it, before the new row is stored. */
    @Test
    fun `a switched-row Retry whose old bubble is deleted while reserved stores and pays nothing`() =
        runBlocking<Unit> {
            val c = Chat(41)
            val vm = c.viewModel()
            val row = c.switchedRowFor(vm, TEXT)
            val proposalsBefore = c.proposals()
            var deleted = false
            var inDelete = false
            PaymentHarness.setField(
                vm,
                "zchatPreferences",
                c.storeWith { name, args ->
                    // The run's first gate reads the key flag: the reservation is held, the new row is not stored yet.
                    if (name == "isE2EKeyChanged" && args[0] == c.peer && !deleted && !inDelete && reserved(row.id)) {
                        inDelete = true
                        deleted = true
                        vm.hideMessage(row.id)
                        inDelete = false
                        false
                    } else {
                        PASS
                    }
                },
            )

            vm.retryMessage(c.peer, row.id)
            c.awaitSettled(vm)

            assertTrue(deleted, "fixture: the old bubble was never deleted while the Retry held it")
            val newCopies = c.storedRows().filter { it.text == TEXT && it.id != row.id }
            assertEquals(
                0,
                c.proposals() - proposalsBefore,
                "a switched-row Retry whose old bubble the user deleted while it was reserved still paid the message " +
                    "(new rows on disk ${newCopies.map { it.id to it.status }})",
            )
            assertTrue(
                newCopies.isEmpty(),
                "a switched-row Retry whose old bubble was deleted while reserved stored a new row: " +
                    "${newCopies.map { it.id to it.status }}",
            )
        }

    /** ZC-2718: a run gate (the contact's key changed) refuses the Retry after its reservation. */
    @Test
    fun `a switched-row Retry a run gate refuses leaves the old FAILED row as the one copy and no draft`() =
        runBlocking<Unit> {
            val c = Chat(42)
            val vm = c.viewModel()
            val row = c.switchedRowFor(vm, TEXT)
            val proposalsBefore = c.proposals()
            var refused = false
            PaymentHarness.setField(
                vm,
                "zchatPreferences",
                c.storeWith { name, args ->
                    if (name == "isE2EKeyChanged" && args[0] == c.peer && reserved(row.id)) {
                        refused = true
                        true
                    } else {
                        PASS
                    }
                },
            )

            vm.retryMessage(c.peer, row.id)
            c.awaitSettled(vm)

            assertTrue(refused, "fixture: the run's key-change gate was never reached while the Retry held the row")
            assertEquals(0, c.proposals() - proposalsBefore, "a switched-row Retry the key-change gate refused paid")
            val handedBack = vm.restoredTypedText.value
            val draft = c.drafts[c.peer]
            assertFalse(
                handedBack?.text == TEXT || draft?.contains(TEXT) == true,
                "a refused switched-row Retry left two copies of the message: the old FAILED row stays and the text was " +
                    "also handed back to the composer (handed back ${handedBack != null}, in the draft " +
                    "${draft?.contains(TEXT) == true}), so Send plus Retry pays it twice",
            )
            val stored = c.storedRows().filter { it.text == TEXT }
            assertEquals(listOf(row.id), stored.map { it.id }, "a refused switched-row Retry did not keep the old row as the one copy")
            assertEquals(MessageStatus.FAILED.name, stored.single().status, "the kept old row is not FAILED")
            val shown = c.outgoingRows(vm).filter { it.text == TEXT }
            assertEquals(listOf(row.id), shown.map { it.id }, "a refused switched-row Retry does not show the old row once")
        }

    /** Grok Important: the new row is stored, the old row's removal throws, and the process later restarts. */
    @Test
    fun `a switched-row Retry whose old row removal fails pays the message at most once across both copies`() =
        runBlocking<Unit> {
            val c = Chat(43)
            val vm = c.viewModel()
            val row = c.switchedRowFor(vm, TEXT)
            val proposalsBefore = c.proposals()
            var newRowCommitted = false
            var removalFailed = false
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
                        name == "removePendingMessage" && args[0] == row.id && newRowCommitted -> {
                            removalFailed = true
                            throw IllegalStateException("synthetic removal failure")
                        }
                        else -> PASS
                    }
                },
            )

            vm.retryMessage(c.peer, row.id)
            c.awaitSettled(vm)
            assertTrue(newRowCommitted && removalFailed, "fixture: the old row's removal never failed after the new row was stored")
            val paidFirst = c.proposals() - proposalsBefore

            // The process ends (its memory-only reservations with it) and starts again; the store works again.
            clearStaticSendState()
            LiveSenders.resetForTest()
            val restarted = c.viewModel()
            c.rehydrate(restarted)
            val retried = mutableListOf<String>()
            for (copy in c.outgoingRows(restarted).filter { it.text == TEXT && it.status == MessageStatus.FAILED }) {
                retried += copy.id
                restarted.retryMessage(c.peer, copy.id)
                c.awaitSettled(restarted)
                if (HandshakeHarness.sendMessageState(restarted).javaClass.simpleName == QUESTION) {
                    restarted.confirmPaidAction()
                    c.awaitSettled(restarted)
                }
            }

            val paid = c.proposals() - proposalsBefore
            assertTrue(
                paid <= 1,
                "a switched-row Retry whose old row was not removed left it payable as a second copy: the message was paid " +
                    "$paid times ($paidFirst by the Retry, ${paid - paidFirst} by the Retry of the copy left on disk after a " +
                    "restart; FAILED copies retried after the restart: ${retried.size}, the old row among them " +
                    "${row.id in retried}; rows on disk ${c.storedRows().map { it.id to it.status }})",
            )
        }

    /** Grok Normal, Fable F5: a throw after the reservation and before the run starts; then storage works again. */
    @Test
    fun `a throw between the reservation and the run releases it so a later Retry sends once`() =
        runBlocking<Unit> {
            val c = Chat(44)
            val vm = c.viewModel()
            val row = c.switchedRowFor(vm, TEXT)
            val proposalsBefore = c.proposals()
            var thrown = false
            PaymentHarness.setField(
                vm,
                "zchatPreferences",
                c.storeWith { name, args ->
                    // doSendMessage's preamble reads our key before runScope.launch: once, while the row is reserved.
                    if (name == "getE2EOurPublicKey" && args[0] == c.peer && !thrown && reserved(row.id)) {
                        thrown = true
                        throw IllegalStateException("synthetic store read failure")
                    } else {
                        PASS
                    }
                },
            )

            val first = runCatching { vm.retryMessage(c.peer, row.id) }
            c.awaitSettled(vm)
            assertTrue(thrown, "fixture: the store read before the run never threw while the Retry held the row")
            assertTrue(first.isFailure, "fixture: the throw before the run did not reach the Retry's caller")
            assertEquals(0, c.proposals() - proposalsBefore, "fixture: the Retry whose preamble threw paid")
            assertTrue(c.storedRows().any { it.id == row.id }, "fixture: the old row is not on disk after the throw")

            vm.retryMessage(c.peer, row.id)
            c.awaitSettled(vm)

            assertEquals(
                1,
                c.proposals() - proposalsBefore,
                "a throw between a switched-row Retry's reservation and its run left the row reserved: the next Retry, " +
                    "with storage working again, did not send the message (state ${HandshakeHarness.sendMessageState(vm)}, " +
                    "still reserved ${reserved(row.id)})",
            )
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
