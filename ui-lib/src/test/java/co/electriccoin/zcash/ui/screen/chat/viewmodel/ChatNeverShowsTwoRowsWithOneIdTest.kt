package co.electriccoin.zcash.ui.screen.chat.viewmodel

import cash.z.ecc.android.sdk.Synchronizer
import cash.z.ecc.android.sdk.model.BlockHeight
import co.electriccoin.zcash.ui.common.repository.Transaction
import co.electriccoin.zcash.ui.common.repository.TransactionRepository
import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.nostr.NostrInboxManager
import co.electriccoin.zcash.ui.screen.chat.model.ChatListState
import co.electriccoin.zcash.ui.screen.chat.model.ChatMessage
import co.electriccoin.zcash.ui.screen.chat.model.Conversation
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
import co.electriccoin.zcash.ui.screen.chat.model.StateOrigin
import co.electriccoin.zcash.ui.screen.chat.model.ZATTMessage
import co.electriccoin.zcash.ui.screen.chat.model.ZFILEType
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ClaimMarkChat.Companion.relayKey
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.time.Instant
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * ZC-2798 (owner test 24 Nov, O14; Fable's plan critique v1, change 9). The Seeker crashed ("ZChat has stopped") while a
 * portrait photo from the HONOR arrived: `IllegalArgumentException: Key "nmsg-<rumor id>" was already used` from the chat
 * screen's LazyColumn, whose item key is the message id (ChatDetailView `items(displayMessages.size, key = { id })`). A
 * chat's displayed messages held one `nmsg-` id twice. After a reopen the chat was fine, so the second row lived only in
 * memory: a view model's pending rows (`pendingMessages`, the pass's input and the overlay's), never the store (keyed by
 * id).
 *
 * A relay message's id is its rumor id (ChatViewModel.observeNostrInbound, `nmsg-<rumorId>`). One rumor reaches a phone in
 * several wraps: every relay that holds it, and a Retry, which republishes the SAME rumor in a new wrap (ZC-421). The chat
 * list and the chat screen are two view models over one store, and a screen opened later loads the store and then hears
 * the live copies.
 *
 * Must hold: every chat the screens draw (ChatViewModel.displayChatList: the pass, convertToConversationsInPass, with the
 * pending rows drawn early by [PendingOverlay]) holds each message id once, and no message is hidden: copies of one
 * message are one row that keeps its content; two different messages that share an id are both shown.
 *
 * Cases:
 *  - CONTROL (passes at 4461ae0de): the receive path, end to end: the same photo rumor in three wraps (first copy, a
 *    relay's copy, the sender's Retry) through the real inbound reader of the list's and the chat's view models over one
 *    store, a chat screen reopened from the store that then hears the Retry, and each one's rows through the real render
 *    pass and display. The reader's skip of a known id (ChatViewModel.observeNostrInbound, ZC-421) holds here, so these
 *    wraps alone do not make the second row; the case keeps that path pinned while the guards below are added;
 *  - the pass (stored plus live): a view model whose pending rows hold the received photo twice (the copy loaded from the
 *    store and the live copy) draws it once;
 *  - [PendingOverlay]: two of the user's own sends under one `nmsg-` id (an unguarded re-key to the shared rumor id,
 *    ChatViewModel.publishNostrAndRenderLocal, the payment request path and ZchatComposeVM, beside a copy the view model
 *    already holds) are drawn once when they are copies, and both when they are different messages.
 *
 * Every address, key, id and text is synthetic; nothing is sent or paid.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatNeverShowsTwoRowsWithOneIdTest {
    private val sendScopes = SendHarnessScopes()
    private val tag = "zc2798-${UUID.randomUUID()}"

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        NostrChatBridge.unregisterChatNotifier()
        NostrChatBridge.unregisterPublisher()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
    }

    // ── the receive path ──────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun `one photo rumor in three wraps through the list and the chat screen, and a screen reopened from the store, is one row`() =
        runBlocking {
            val key = relayKey(2_798)
            val store =
                RelayKeyStore().apply {
                    pubkeys[CONTACT] = key
                    modes[CONTACT] = ConversationMode.TUNNEL
                }
            val list = RelayKeyChatScreen.chatViewModel(store)
            RelayKeyChatScreen.start(list, "observeNostrInbound")
            val chat = RelayKeyChatScreen.chatViewModel(store)
            RelayKeyChatScreen.start(chat, "observeNostrInbound")
            val id = "nmsg-${rumorId()}"

            NostrChatBridge.dispatch(photoWrap(key, "first"), store.proxy)
            waitFor { store.rows.containsKey(id) && listOf(list, chat).all { vm -> RelayKeyChatScreen.rows(vm).any { it.id == id } } }
            assertTrue("fixture: the photo was not stored", store.rows.containsKey(id))
            // Another relay's copy of the same wrap set, then the sender's Retry: the same rumor in new wraps.
            NostrChatBridge.dispatch(photoWrap(key, "relay-copy"), store.proxy)
            NostrChatBridge.dispatch(photoWrap(key, "retry"), store.proxy)
            settle()

            // The chat screen opened again: it loads the store's rows, then hears the Retry's wrap once more.
            val reopened = RelayKeyChatScreen.chatViewModel(store)
            ChatViewModel::class.java
                .getDeclaredMethod("loadPendingMessagesFromPrefs")
                .apply { isAccessible = true }
                .let { m -> invoke { m.invoke(reopened) } }
            RelayKeyChatScreen.start(reopened, "observeNostrInbound")
            NostrChatBridge.dispatch(photoWrap(key, "retry-again"), store.proxy)
            settle()

            for ((name, vm) in listOf("chat list" to list, "chat screen" to chat, "reopened chat screen" to reopened)) {
                val rows = RelayKeyChatScreen.rows(vm)
                var drawn: List<Conversation> = emptyList()
                runTest { drawn = DisplayVm(this).display(rows) }
                assertEveryIdOnce("$name (pending ids ${rows.map { it.id.mask() }})", drawn)
                val photo = drawn.chat().messages.filter { it.id == id }
                assertEquals("the $name does not show the photo exactly once", 1, photo.size)
                assertTrue("the $name lost the photo's file card", photo.single().fileHash == PHOTO_HASH)
            }
        }

    // ── the pass: stored plus live ───────────────────────────────────────────────────────────────────────────

    @Test
    fun `the pass draws a received photo once when the pending rows hold its stored and its live copy`() =
        runTest {
            val stored = receivedPhoto("nmsg-$tag-pass")
            val live = stored.copy(timestamp = stored.timestamp.plusMillis(1))
            val drawn = DisplayVm(this).display(listOf(hello(), stored, live))

            assertEveryIdOnce("the pass", drawn)
            val photo = drawn.chat().messages.filter { it.id == stored.id }
            assertEquals("the photo is not shown exactly once", 1, photo.size)
            assertEquals("the photo's row lost its content", stored.text, photo.single().text)
        }

    // ── PendingOverlay ───────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun `the overlay draws two copies of one own send under one id once`() {
        val sent = ownSend("nmsg-$tag-copies", "synthetic photo caption")
        val drawn = PendingOverlay.apply(base(), listOf(sent, sent.copy(status = MessageStatus.SENT)))

        assertEveryIdOnce("the overlay", drawn.conversations)
        val rows =
            drawn.conversations
                .chat()
                .messages
                .filter { it.id == sent.id }
        assertEquals("the own send is not drawn exactly once", 1, rows.size)
        assertEquals("the own send's row lost its content", sent.text, rows.single().text)
    }

    @Test
    fun `the overlay draws two different own sends that share an id both, with distinct screen keys`() {
        val id = "nmsg-$tag-two"
        val first = ownSend(id, "synthetic first message")
        val second = ownSend(id, "synthetic second message").copy(timestamp = first.timestamp.plusSeconds(1))
        val drawn = PendingOverlay.apply(base(), listOf(first, second))

        val messages = drawn.conversations.chat().messages
        val texts = messages.map { it.text }
        assertTrue("a message was hidden: ${first.text} is not shown", first.text in texts)
        assertTrue("a message was hidden: ${second.text} is not shown", second.text in texts)
        assertEquals(
            "a message was dropped or drawn twice",
            2,
            messages.count { it.text == first.text || it.text == second.text },
        )
        val keys = RowIds.lazyKeys(messages)
        assertEquals("the chat screen has not one key per row", messages.size, keys.size)
        assertEquals(
            "the chat screen's LazyColumn would throw 'Key ... was already used': repeated keys " +
                keys
                    .groupingBy { it }
                    .eachCount()
                    .filterValues { it > 1 }
                    .keys
                    .map { it.mask() },
            keys.size,
            keys.toSet().size,
        )
    }

    // ---------------------------------------------------------------- fixture

    private fun assertEveryIdOnce(
        where: String,
        conversations: List<Conversation>,
    ) {
        for (c in conversations) {
            val twice =
                c.messages
                    .groupingBy { it.id }
                    .eachCount()
                    .filterValues { it > 1 }
            assertTrue(
                "$where: a chat shows ${twice.size} id(s) on more than one row (${twice.map { (k, n) -> "${k.mask()} x$n" }}); " +
                    "the chat screen's LazyColumn throws 'Key ... was already used'",
                twice.isEmpty(),
            )
        }
    }

    private fun String.mask(): String = if (length > 13) take(13) + "…" else this

    private fun List<Conversation>.chat(): Conversation = single { it.peerAddress == CONTACT }

    private fun rumorId(): String = "r-$tag-photo"

    private val photoLine: String =
        ZATTMessage.build(
            hash = PHOTO_HASH,
            type = ZFILEType.JPEG,
            size = 48_000L,
            url = "https://nostr.download/$PHOTO_HASH",
            fileKey = ByteArray(32) { (it * 7 + 3).toByte() },
            blurhash = "",
            viewOnce = false,
        )

    private val rumorSec = System.currentTimeMillis() / 1000 - 30

    /** One wrap of the photo rumor: the rumor (its id, time, content) is the same in every wrap; only the wrap is new. */
    private fun photoWrap(
        key: String,
        wrap: String,
    ) = NostrInboxManager.InboundDm(
        senderPubkeyHex = key,
        content = photoLine,
        createdAtSec = rumorSec,
        eventId = "$tag-wrap-$wrap",
        rumorId = rumorId(),
    )

    private suspend fun waitFor(check: () -> Boolean) {
        withTimeoutOrNull(WAIT_MS) { while (!check()) delay(POLL_MS) }
    }

    /** The reader has no completion signal for a skipped copy: give every dispatched wrap time to be handled. */
    private suspend fun settle() = delay(SETTLE_MS)

    private fun hello() =
        ChatMessage(
            id = "nmsg-$tag-hello",
            txId = null,
            text = "synthetic hello from the contact",
            timestamp = Instant.ofEpochMilli(T0),
            isOutgoing = false,
            peerAddress = CONTACT,
            status = MessageStatus.SENT,
        )

    private fun receivedPhoto(id: String) =
        ChatMessage(
            id = id,
            txId = null,
            text = "📎 synthetic photo",
            timestamp = Instant.ofEpochMilli(T0 + 30_000),
            isOutgoing = false,
            peerAddress = CONTACT,
            status = MessageStatus.SENT,
            fileHash = PHOTO_HASH,
            fileZfileContent = photoLine,
            fileType = ZFILEType.JPEG,
            authenticated = true,
        )

    private fun ownSend(
        id: String,
        text: String,
    ) = ChatMessage(
        id = id,
        txId = null,
        text = text,
        timestamp = Instant.ofEpochMilli(T0 + 60_000),
        isOutgoing = true,
        peerAddress = CONTACT,
        isPending = false,
        status = MessageStatus.SENT,
    )

    /** A finished pass with the contact's chat (one incoming row), which holds none of the pending rows. */
    private fun base(): ChatListState.Success {
        val hello = hello()
        val base =
            ChatListState.Success(
                conversations = listOf(Conversation(peerAddress = CONTACT, messages = listOf(hello), lastMessage = hello)),
                currentUserAddress = ME,
            )
        check(base.origin != StateOrigin.CACHED) { "fixture: the base must be a live pass" }
        return base
    }

    /**
     * A view model's display: its REAL render pass (conversationRenderFlow, convertToConversationsInPass) over [rows] as
     * its pending rows, then [ChatViewModel.displayChatList] (the pass with the overlay), as ChatListSeesRowsStoredByTheChatScreenTest.
     */
    private inner class DisplayVm(
        private val test: TestScope,
    ) {
        private val testDispatcher = test.coroutineContext[kotlin.coroutines.ContinuationInterceptor] as CoroutineDispatcher
        private val prefs =
            ScanPrefs(
                mapOf(
                    "getDisappearingTtls" to { _ -> MutableStateFlow(emptyMap<String, Any>()) },
                    "getDisplayName" to { _ -> "Synthetic Contact" },
                    "getExpiredMessageIds" to { _ -> emptySet<String>() },
                    "getOrPutMessageExpiryAnchorMillis" to { a -> a[1] },
                    "getOrPutPendingTxFirstSeenMillis" to { a -> a[1] },
                    "getConversationMode" to { _ -> ConversationMode.TUNNEL },
                    "getPendingMessages" to { _ -> emptyList<Any>() },
                    "getNostrReactions" to { _ -> emptyList<Any>() },
                    "getHiddenMessageIds" to { _ -> emptySet<String>() },
                ),
            )

        suspend fun display(rows: List<ChatMessage>): List<Conversation> {
            val pending = MutableStateFlow(rows)
            val live = MutableStateFlow<ChatListState>(ChatListState.Loading)
            val display: MutableList<ChatListState> = Collections.synchronizedList(mutableListOf())
            val vm = PaymentHarness.paymentViewModel(PaymentPrefs(CONTACT), PaymentSeam(CONTACT))
            PaymentHarness.setField(vm, "zchatPreferences", prefs.proxy)
            PaymentHarness.setField(vm, "contactBook", ScanPassHarness.noContacts())
            PaymentHarness.setField(vm, "transactionRepository", repository())
            PaymentHarness.setField(vm, "synchronizerProvider", ScanPassHarness.synchronizerProvider(synchronizer()))
            PaymentHarness.setField(vm, "_currentUserAddress", MutableStateFlow<String?>(ME))
            PaymentHarness.setField(vm, "decryptedTextCache", ConcurrentHashMap<String, String>())
            PaymentHarness.setField(vm, "decryptFailedPeers", ConcurrentHashMap.newKeySet<String>())
            PaymentHarness.setField(vm, "hiddenMessages", MutableStateFlow<Set<String>>(emptySet()))
            PaymentHarness.setField(vm, "restoreRecheck", MutableStateFlow(0))
            PaymentHarness.setField(vm, "peerStatuses", MutableStateFlow<Map<String, Any>>(emptyMap()))
            PaymentHarness.setField(vm, "pendingMessages", pending)
            PaymentHarness.setField(vm, "_chatListState", live)
            PaymentHarness.setField(vm, "ttlClock", { T0 + 120_000 })
            PaymentHarness.setField(vm, "renderDispatcher", testDispatcher)

            val render =
                ChatViewModel::class.java.declaredMethods
                    .first { it.name == "conversationRenderFlow" && it.parameterCount == 2 }
                    .apply { isAccessible = true }

            @Suppress("UNCHECKED_CAST")
            val pass = invoke { render.invoke(vm, flowOf(emptyList<Transaction>() to true), ME) } as Flow<List<Conversation>>
            val passJob =
                test.backgroundScope.launch {
                    pass.collect { conversations ->
                        live.value = ChatListState.Success(conversations = conversations, currentUserAddress = ME)
                    }
                }
            test.runCurrent()
            assertTrue("fixture: the pass did not finish", live.value is ChatListState.Success)
            val displayJob = test.backgroundScope.launch { vm.displayChatList().collect { display += it } }
            test.runCurrent()
            passJob.cancel()
            displayJob.cancel()
            val last = display.lastOrNull() as? ChatListState.Success ?: throw AssertionError("fixture: nothing was displayed")
            return last.conversations
        }

        private fun repository(): TransactionRepository =
            Proxy.newProxyInstance(TransactionRepository::class.java.classLoader, arrayOf(TransactionRepository::class.java)) {
                p,
                method,
                args,
                ->
                when (method.name) {
                    "getMemos" -> emptyList<String>()
                    "hashCode" -> System.identityHashCode(p)
                    "equals" -> p === args?.get(0)
                    "toString" -> "Zc2798Repository"
                    else -> error("unexpected TransactionRepository.${method.name}")
                }
            } as TransactionRepository

        private fun synchronizer(): Synchronizer =
            Proxy.newProxyInstance(Synchronizer::class.java.classLoader, arrayOf(Synchronizer::class.java)) {
                p,
                method,
                args,
                ->
                when (method.name) {
                    "getFullyScannedHeight", "getNetworkHeight" -> MutableStateFlow(BlockHeight.new(ScanPassHarness.SCANNED))
                    "hashCode" -> System.identityHashCode(p)
                    "equals" -> p === args?.get(0)
                    "toString" -> "Zc2798Synchronizer"
                    else -> error("unexpected Synchronizer.${method.name}")
                }
            } as Synchronizer
    }

    private fun invoke(call: () -> Any?): Any? =
        try {
            call()
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }

    private companion object {
        const val T0 = 1_900_000_000_000L
        val CONTACT: String = SyntheticUnifiedAddress.mainnet(27_981)
        val ME: String = SyntheticUnifiedAddress.mainnet(27_983)
        const val PHOTO_HASH = "0123456789abcdef0123456789abcdef"
        const val WAIT_MS = 3_000L
        const val POLL_MS = 20L
        const val SETTLE_MS = 300L
    }
}
