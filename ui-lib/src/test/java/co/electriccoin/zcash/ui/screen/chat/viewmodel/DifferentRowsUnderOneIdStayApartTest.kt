package co.electriccoin.zcash.ui.screen.chat.viewmodel

import cash.z.ecc.android.sdk.Synchronizer
import cash.z.ecc.android.sdk.model.BlockHeight
import co.electriccoin.zcash.ui.common.repository.Transaction
import co.electriccoin.zcash.ui.common.repository.TransactionRepository
import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.model.ChatListState
import co.electriccoin.zcash.ui.screen.chat.model.ChatMessage
import co.electriccoin.zcash.ui.screen.chat.model.ChatSendCopy
import co.electriccoin.zcash.ui.screen.chat.model.Conversation
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
import co.electriccoin.zcash.ui.screen.chat.model.PaymentRequestInfo
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.awaitIdle
import co.electriccoin.zcash.ui.screen.chat.viewmodel.PaymentHarness.paymentViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.time.Instant
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * ZC-2829 (DeepSeek and Fable reviews of the ZC-2820 fix ab985cae5).
 *
 * ZC-2820 keeps two different messages that share one id as two rows, each under its real id. Must hold:
 *  - RED, merged requests (DeepSeek 1, Fable 3): two payment requests with one id, one contact and one text but different
 *    amounts are two different requests. [RowIds.unique] keeps both visible, and Pay is refused as ambiguous
 *    ([ChatSendCopy.PAYMENT_REQUEST_AMBIGUOUS]): no submit, no paid marker, also when the rows reach the screen only
 *    through the shown chat (from the chain, not from `pendingMessages`).
 *  - RED, re-key scope (DeepSeek 2): [RowIds.rekeyed] resolves or drops only the row it re-keys, never a different message
 *    that shares the local id.
 *  - Guards (Fable 1 and 2): both chat screens key their rows by [RowIds.lazyKeys] and no message list keys by `.id`;
 *    the Pay and Retry refusals for two different messages under one id are pinned by behaviour, with the control that two
 *    copies of one request still pay once.
 *
 * Not here (DeepSeek 4, the reply map at ChatDetailView ~791): a reply names its target by id only, so with two messages
 * under that id any lookup picks one; the right screen behaviour is a product choice, recorded under ZC-2829.
 *
 * Every address, id and text is synthetic; the settlement seam is fake, so nothing is sent or paid.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DifferentRowsUnderOneIdStayApartTest {
    private val sendScopes = SendHarnessScopes()
    private val tag = "zc2829-${UUID.randomUUID().toString().take(8)}"

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        NostrChatBridge.unregisterChatNotifier()
        NostrChatBridge.unregisterPublisher()
        clearProcessClaims()
    }

    @After
    fun tearDown() {
        NostrChatBridge.unregisterPublisher()
        clearProcessClaims()
        sendScopes.close()
        Dispatchers.resetMain()
    }

    // ── RED: two requests with one id and one text but different amounts ────────────────────────────────────

    @Test
    fun `two requests under one id with one text and different amounts stay two rows and Pay is refused`() =
        runBlocking {
            val id = "nmsg-$tag-request"
            val raw =
                listOf(
                    request(id, 1_000_000L, SAME_REASON, T0 + 10_000),
                    request(id, 2_000_000L, SAME_REASON, T0 + 20_000),
                )
            // The rows reach the screen from the chain: nothing in pendingMessages, only the shown chat holds them.
            val world = PayWorld(pending = emptyList())
            val shown = draw(raw)
            world.show(shown)
            val shownRequests = shown.single { it.peerAddress == CONTACT }.messages.filter { it.paymentRequest != null }

            world.pay(shownRequests.first())

            val problems = mutableListOf<String>()
            if (shownRequests.size != 2) {
                problems += "the chat shows ${shownRequests.size} request row(s) for two requests (amounts " +
                    "${shownRequests.map { it.paymentRequest?.amountZatoshi }}); a request is hidden"
            }
            if (world.seam.submits.get() != 0) problems += "Pay submitted ${world.seam.submits.get()} time(s)"
            if (world.prefs.paid.isNotEmpty() || world.prefs.started.isNotEmpty()) {
                problems += "a paid marker or started record was written"
            }
            val state = PaymentHarness.sendMessageState(world.vm)
            if (state != SendMessageState.Error(ChatSendCopy.PAYMENT_REQUEST_AMBIGUOUS)) {
                problems += "the state is ${state.javaClass.simpleName}, not the PAYMENT_REQUEST_AMBIGUOUS refusal"
            }
            assertTrue(
                "two requests under one id with one text and different amounts: ${problems.joinToString("; ")}",
                problems.isEmpty(),
            )
        }

    @Test
    fun `unique keeps two requests with one id and one text but different amounts`() {
        val id = "nmsg-$tag-request"
        val rows = listOf(request(id, 1_000_000L, SAME_REASON, T0), request(id, 2_000_000L, SAME_REASON, T0 + 1_000))

        val out = RowIds.unique(rows)

        assertEquals(
            "RowIds.unique merged two different requests into ${out.map { it.paymentRequest?.amountZatoshi }}",
            listOf(1_000_000L, 2_000_000L),
            out.map { it.paymentRequest?.amountZatoshi },
        )
    }

    // ── RED: a re-key touches only its own row ─────────────────────────────────────────────────────────────

    @Test
    fun `rekey to a free id leaves a different message under the same local id unchanged`() {
        val fromId = "nostr-out-$tag"
        val toId = "nmsg-$tag-rumor"
        val own = ownSend(fromId, "synthetic own message", MessageStatus.SENDING)
        val other = ownSend(fromId, "synthetic other own message", MessageStatus.FAILED).copy(timestamp = at(T0 + 46_000))

        val out = RowIds.rekeyed(listOf(own, other), fromId, toId) { it.copy(isPending = false, status = MessageStatus.SENT) }

        assertTrue(
            "the other message under ${fromId.mask()} was changed by the re-key: " +
                "${out.rows.map { Triple(it.text, it.id.mask(), it.status) }}",
            out.rows.any { it == other },
        )
        val mine = out.rows.filter { it.text == own.text }
        val mineShape = mine.map { it.id to it.status }
        assertEquals("the re-keyed row: ${mine.map { it.id.mask() }}", listOf(toId to MessageStatus.SENT), mineShape)
        assertEquals("the resolved row is the targeted one", own.text, out.resolved?.text)
    }

    @Test
    fun `rekey into the own copy does not drop a different message under the same local id`() {
        val fromId = "nostr-out-$tag"
        val toId = "nmsg-$tag-rumor"
        val held = ownSend(toId, "synthetic own message", MessageStatus.SENT)
        val own = ownSend(fromId, "synthetic own message", MessageStatus.SENDING)
        val other = ownSend(fromId, "synthetic other own message", MessageStatus.FAILED).copy(timestamp = at(T0 + 46_000))

        val out = RowIds.rekeyed(listOf(held, own, other), fromId, toId) { it.copy(isPending = false, status = MessageStatus.SENT) }

        assertTrue(
            "the other message under ${fromId.mask()} was dropped or changed by the merge: " +
                "${out.rows.map { Triple(it.text, it.id.mask(), it.status) }}",
            out.rows.any { it == other },
        )
        assertEquals("the own copy and its re-keyed row are one row", 1, out.rows.count { it.text == own.text })
    }

    // ── Guards: the screens key rows by RowIds.lazyKeys ─────────────────────────────────────────────────────

    @Test
    fun `both chat screens take their item keys from RowIds lazyKeys and no message list keys by id`() {
        val detail = code(File(chatViewDir, "ChatDetailView.kt"))
        val cached = code(File(chatViewDir, "CachedChatDetailView.kt"))

        assertTrue(
            "ChatDetailView no longer builds displayKeys from RowIds.lazyKeys(displayMessages, ...)",
            DISPLAY_KEYS.containsMatchIn(detail),
        )
        assertTrue(
            "ChatDetailView's message items are no longer keyed by displayKeys",
            Regex("""items\(\s*displayMessages\.size\s*,\s*key\s*=\s*\{\s*displayKeys\[it]\s*}\s*\)""").containsMatchIn(detail),
        )
        assertTrue(
            "CachedChatDetailView's rows are no longer keyed by RowIds.lazyKeys",
            Regex("""val keys\s*=\s*RowIds\.lazyKeys\(rows\)""").containsMatchIn(cached) &&
                Regex("""items\(\s*rows\.size\s*,\s*key\s*=\s*\{\s*keys\[it]\s*}\s*\)""").containsMatchIn(cached),
        )
        // The check itself sees the forms that bring the crash back.
        listOf("items(msgs, key = { it.id })", "items(rows.size, key = { rows[it].id })", "itemsIndexed(m, key = { _, m -> m.id })")
            .forEach { assertTrue("the id-key check misses: $it", keyedById(it)) }
        assertFalse("ChatDetailView keys a list by .id", keyedById(detail))
        assertFalse("CachedChatDetailView keys a list by .id", keyedById(cached))
    }

    // ── Guards: Pay and Retry refuse two different messages under one id ───────────────────────────────────

    @Test
    fun `two different requests under one id in pendingMessages pay nothing and say why`() =
        runBlocking {
            val id = "nmsg-$tag-request"
            val world =
                PayWorld(
                    pending =
                        listOf(
                            request(id, 1_000_000L, "synthetic lunch", T0 + 10_000),
                            request(id, 2_000_000L, "synthetic taxi", T0 + 20_000),
                        ),
                )

            world.pay(world.pending.first())

            world.assertRefused("two different requests in pendingMessages")
        }

    @Test
    fun `two different requests under one id in the shown chat only pay nothing and say why`() =
        runBlocking {
            val id = "nmsg-$tag-request"
            val raw =
                listOf(
                    request(id, 1_000_000L, "synthetic lunch", T0 + 10_000),
                    request(id, 2_000_000L, "synthetic taxi", T0 + 20_000),
                )
            val world = PayWorld(pending = emptyList())
            val shown = draw(raw)
            world.show(shown)

            world.pay(shown.single { it.peerAddress == CONTACT }.messages.first { it.paymentRequest != null })

            world.assertRefused("two different requests in the shown chat")
        }

    @Test
    fun `two different failed sends under one id do not retry and say why`() =
        runBlocking {
            val id = "nmsg-$tag-own"
            val world =
                PayWorld(
                    pending =
                        listOf(
                            ownSend(id, "synthetic own first", MessageStatus.FAILED),
                            ownSend(id, "synthetic own second", MessageStatus.FAILED).copy(timestamp = at(T0 + 50_000)),
                        ),
                )

            val retried = world.vm.retryMessage(CONTACT, id, costConfirmed = true)
            awaitIdle(world.vm)

            assertFalse("retryMessage accepted a Retry under an id two different messages share", retried)
            assertEquals(0, world.seam.submits.get())
            assertEquals(SendMessageState.Error(ChatSendCopy.RETRY_AMBIGUOUS_ID), PaymentHarness.sendMessageState(world.vm))
        }

    @Test
    fun `control - two copies of one request pay once`() =
        runBlocking {
            val id = "nmsg-$tag-request"
            val copy = request(id, 1_000_000L, "synthetic lunch", T0 + 10_000)
            val world = PayWorld(pending = listOf(copy, copy.copy(timestamp = at(T0 + 10_000))))
            val shown = draw(world.pending)
            world.show(shown)
            val rows = shown.single { it.peerAddress == CONTACT }.messages.filter { it.paymentRequest != null }

            rows.forEach { world.pay(it) }
            world.pay(copy)

            assertEquals("two copies of one request must be one row", 1, rows.size)
            assertEquals("two copies of one request must pay exactly once", 1, world.seam.submits.get())
            assertTrue("the paid marker is missing", id in world.prefs.paid)
            assertFalse(
                "two copies of one request were refused as ambiguous",
                PaymentHarness.sendMessageState(world.vm) == SendMessageState.Error(ChatSendCopy.PAYMENT_REQUEST_AMBIGUOUS),
            )
        }

    // ---------------------------------------------------------------- fixture

    private val repoRoot: File by lazy {
        var dir: File? = File("").absoluteFile
        while (dir != null && !(File(dir, "gradle.properties").isFile && File(dir, "README.md").isFile)) {
            dir = dir.parentFile
        }
        assertNotNull("repo root not found above the test working dir", dir)
        dir!!
    }

    private val chatViewDir: File
        get() = File(repoRoot, "ui-lib/src/main/java/co/electriccoin/zcash/ui/screen/chat/view")

    private fun code(file: File): String =
        file
            .readLines()
            .filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") }
            .joinToString("\n")

    /** A LazyColumn `key = { ... }` lambda that ends in a row's `.id`. */
    private fun keyedById(source: String): Boolean = Regex("""key\s*=\s*\{[^}]*\.id\s*}""").containsMatchIn(source)

    private fun request(
        id: String,
        amount: Long,
        reason: String,
        ms: Long,
    ) = ChatMessage(
        id = id,
        txId = null,
        text = reason,
        timestamp = at(ms),
        isOutgoing = false,
        peerAddress = CONTACT,
        status = MessageStatus.SENT,
        paymentRequest = PaymentRequestInfo(amountZatoshi = amount, reason = reason),
    )

    private fun ownSend(
        id: String,
        text: String,
        status: MessageStatus,
    ) = ChatMessage(
        id = id,
        txId = null,
        text = text,
        timestamp = at(T0 + 45_000),
        isOutgoing = true,
        peerAddress = CONTACT,
        isPending = status == MessageStatus.SENDING,
        status = status,
    )

    private fun at(ms: Long): Instant = Instant.ofEpochMilli(ms)

    private fun String.mask(): String = if (length > 13) "…" + takeLast(10) else this

    /** One Shielded chat with [pending] as its pendingMessages. */
    private inner class PayWorld(
        val pending: List<ChatMessage>,
    ) {
        val prefs = PaymentPrefs(CONTACT)
        val seam = PaymentSeam(CONTACT)
        val vm: ChatViewModel =
            runBlocking { paymentViewModel(prefs, seam) }.also { vm ->
                PaymentHarness.setField(vm, "pendingMessages", MutableStateFlow(pending))
                PaymentHarness.setField(vm, "hiddenMessages", MutableStateFlow<Set<String>>(emptySet()))
            }

        /** The chat the screen shows (what fulfillPaymentRequest reads as the shown rows). */
        fun show(conversations: List<Conversation>) =
            PaymentHarness.setField(
                vm,
                "_chatListState",
                MutableStateFlow<ChatListState>(ChatListState.Success(conversations = conversations, currentUserAddress = ME)),
            )

        /** A tap on the row's Pay and on the confirm dialog's Pay (ChatDetailView: onPayRequest(amount, message.id)). */
        suspend fun pay(row: ChatMessage) {
            val pr = row.paymentRequest ?: throw AssertionError("fixture: not a request row")
            vm.fulfillPaymentRequest(CONTACT, pr.amountZatoshi, row.id)
            awaitIdle(vm)
        }

        fun assertRefused(what: String) {
            assertEquals("$what: submits", 0, seam.submits.get())
            assertTrue("$what: a paid marker or started record was written", prefs.paid.isEmpty() && prefs.started.isEmpty())
            assertEquals(
                "$what: the refusal",
                SendMessageState.Error(ChatSendCopy.PAYMENT_REQUEST_AMBIGUOUS),
                PaymentHarness.sendMessageState(vm),
            )
        }
    }

    private fun clearProcessClaims() {
        @Suppress("UNCHECKED_CAST")
        (
            ChatViewModel::class.java
                .getDeclaredField("fulfilInFlight")
                .apply { isAccessible = true }
                .get(null) as MutableSet<String>
        ).clear()
    }

    /** The contact's chat as the screen draws it: [rows] through the real render pass and display. */
    private fun draw(rows: List<ChatMessage>): List<Conversation> {
        var drawn: List<Conversation> = emptyList()
        runTest { drawn = DisplayVm(this).display(rows) }
        return drawn
    }

    /** As DuplicateIdRowNeverPaysOrActsTest.DisplayVm, with nothing paid. */
    private inner class DisplayVm(
        private val test: TestScope,
    ) {
        private val testDispatcher = test.coroutineContext[kotlin.coroutines.ContinuationInterceptor] as CoroutineDispatcher

        suspend fun display(rows: List<ChatMessage>): List<Conversation> {
            val prefs =
                ScanPrefs(
                    mapOf(
                        "getDisappearingTtls" to { _ -> MutableStateFlow(emptyMap<String, Any>()) },
                        "getDisplayName" to { _ -> "Synthetic Contact" },
                        "getExpiredMessageIds" to { _ -> emptySet<String>() },
                        "getOrPutMessageExpiryAnchorMillis" to { a -> a[1] },
                        "getOrPutPendingTxFirstSeenMillis" to { a -> a[1] },
                        "getConversationMode" to { _ -> ConversationMode.VAULT },
                        "getPendingMessages" to { _ -> emptyList<Any>() },
                        "getNostrReactions" to { _ -> emptyList<Any>() },
                        "getHiddenMessageIds" to { _ -> emptySet<String>() },
                        "getPaidRequestIds" to { _ -> emptySet<String>() },
                    ),
                )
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
            PaymentHarness.setField(vm, "paidRequestIds", MutableStateFlow(emptySet<String>()))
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
                    "toString" -> "Zc2829Repository"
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
                    "toString" -> "Zc2829Synchronizer"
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
        val CONTACT: String = SyntheticUnifiedAddress.mainnet(28_291)
        val ME: String = SyntheticUnifiedAddress.mainnet(28_293)
        const val SAME_REASON = "synthetic zc2829 dinner"
        val DISPLAY_KEYS = Regex("""val displayKeys\s*=\s*remember\(displayMessages\)\s*\{\s*RowIds\.lazyKeys\(displayMessages\b""")
    }
}
