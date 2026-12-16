package co.electriccoin.zcash.ui.screen.chat.viewmodel

import cash.z.ecc.android.sdk.Synchronizer
import cash.z.ecc.android.sdk.model.BlockHeight
import co.electriccoin.zcash.ui.common.repository.Transaction
import co.electriccoin.zcash.ui.common.repository.TransactionRepository
import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ChatListState
import co.electriccoin.zcash.ui.screen.chat.model.ChatMessage
import co.electriccoin.zcash.ui.screen.chat.model.Conversation
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
import co.electriccoin.zcash.ui.screen.chat.model.PaymentRequestInfo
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.net.URLDecoder
import java.time.Instant
import java.util.Base64
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * ZC-2820 (Fable's review of the ZC-2798 fix 4b5b79e7a, findings 1 to 4).
 *
 * ZC-2798 keeps two different messages that share one id both visible: [RowIds.unique] shows the later one under
 * `<id>#<n>`. That id is not display-only: the chat screen hands `message.id` to every action (Pay, ChatDetailView ~3149;
 * a reaction, ~1976; Delete, ~3648; Retry, ~3801), so the actions run under an id no row and no contact knows.
 *
 * Must hold (either fix passes: the `<id>#<n>` row is inert, or the row keeps its real id for its actions):
 *  - Finding 1, money (mandatory): a payment request is paid at most once, whatever row the user taps and however the
 *    rows are ordered, and never under a display id: no proposal, no paid marker and no started record names an id no
 *    stored row holds. A reaction targets only a real id, a Delete hides only a real id, and a row drawn with Retry has an
 *    id its Retry finds.
 *  - Finding 2: [RowIds.rekey] merges only into the user's own copy of the message (outgoing, same text, same file). An
 *    incoming row that holds the same id is kept as it was, and the user's own row stays: both visible.
 *  - Finding 3: a merge never turns a delivered row (SENT) into FAILED, in memory or in the store write, at either rename
 *    site (ChatViewModel.publishNostrAndRenderLocal ~8058 and the payment request path ~25962).
 *  - Finding 4: two publishes with one rumor id leave one row in `pendingMessages` (both rename sites, through their real
 *    callers sendMessage and sendPaymentRequest), and [RowIds.lazyKeys] gives one key per row.
 *
 * The actions run through the real ChatViewModel entry points ([PaymentHarness]); the rows they act on are the ones the
 * real render pass draws (conversationRenderFlow, then displayChatList). Every address, key, id and text is synthetic; the
 * settlement seam is fake, so nothing is sent or paid.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DuplicateIdRowNeverPaysOrActsTest {
    private val sendScopes = SendHarnessScopes()
    private val tag = "zc2820-${UUID.randomUUID().toString().take(8)}"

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

    // ── Finding 1: a row shown under <id>#<n> ───────────────────────────────────────────────────────────────

    @Test
    fun `Pay on the second request row under one id pays nothing under a display id`() =
        runBlocking {
            val world = PayWorld(twoRequests())
            val drawn = draw(world.raw, world.prefs.paid)
            val second = drawn.filter { it.isPaymentRequest }.getOrNull(1) ?: throw AssertionError("fixture: one request row drawn")

            world.pay(second)

            world.assertPaidOnlyUnderRealIds("Pay on the second request row (shown as ${second.id.mask()})")
        }

    @Test
    fun `a payment request is paid at most once whatever row is tapped and however the rows are ordered`() =
        runBlocking {
            val world = PayWorld(twoRequests())
            // The user taps Pay on every request row that offers it, then the rows come back in the other order (a
            // reload, another row gone) and the user taps Pay on every row that offers it again.
            for (order in listOf(world.raw, world.raw.reversed())) {
                draw(order, world.prefs.paid)
                    .filter { it.isPaymentRequest && !it.isOutgoing && it.paymentRequest?.isPaid != true }
                    .forEach { world.pay(it) }
            }

            world.assertPaidOnlyUnderRealIds("every Pay the chat offered, in both row orders")
            assertTrue(
                "one request id was paid ${world.seam.submits.get()} times (submits); a payment request is paid at most once",
                world.seam.submits.get() <= 1,
            )
        }

    @Test
    fun `a reaction on the second row under one id targets only a real id`() =
        runBlocking {
            val world = PayWorld(twoIncomingTexts())
            val drawn = draw(world.raw, emptySet())
            val second = drawn.filter { it.peerAddress == CONTACT }.getOrNull(1) ?: throw AssertionError("fixture: one row drawn")

            // A Shielded chat: a reaction is one paid transaction (the cost is confirmed, as after the question).
            world.vm.sendReaction(CONTACT, second.id, "👍", costConfirmed = true)
            awaitIdle(world.vm)

            val reactions = world.memos().filter { it.startsWith(REACTION_MEMO_PREFIX) }
            val target = reactions.map { it.removePrefix(REACTION_MEMO_PREFIX).substringBefore('|') }
            assertTrue(
                "the reaction on the row shown as ${second.id.mask()} targets ${target.map { it.mask() }}, an id the contact " +
                    "never had (real ids ${world.realIds.map { it.mask() }}); it must send nothing or target the real id",
                target.all { it in world.realIds },
            )
        }

    @Test
    fun `Delete on the second row under one id hides only a real id`() =
        runBlocking {
            val world = PayWorld(twoIncomingTexts())
            val drawn = draw(world.raw, emptySet())
            val second = drawn.filter { it.peerAddress == CONTACT }.getOrNull(1) ?: throw AssertionError("fixture: one row drawn")

            world.vm.hideMessage(second.id)
            awaitIdle(world.vm)

            val hidden = world.hides.toSet() + world.hiddenInMemory()
            assertTrue(
                "Delete on the row shown as ${second.id.mask()} stored a hide under ${hidden.map { it.mask() }}; the real " +
                    "row (${world.realIds.map { it.mask() }}) is neither hidden nor tombstoned",
                hidden.all { it in world.realIds },
            )
        }

    @Test
    fun `a row drawn with Retry under one id has an id its Retry finds`() =
        runBlocking {
            val world = PayWorld(twoFailedOwnSends())
            val drawn = draw(world.raw, emptySet())
            val withRetry = drawn.filter { retryDrawn(it) }
            assertTrue("fixture: no row is drawn with Retry", withRetry.isNotEmpty())

            val dead = withRetry.filter { it.id !in world.realIds }
            assertTrue(
                "Retry is drawn on ${dead.map { it.id.mask() }}, ids no row holds, so the tap does nothing; a row shown " +
                    "under a display id must not offer Retry (or its Retry must use the real id)",
                dead.isEmpty(),
            )
        }

    // ── Finding 2: rekey and an incoming row under the same id ──────────────────────────────────────────────

    @Test
    fun `rekey keeps an incoming row that holds the target id and keeps the user's own row`() {
        val toId = "nmsg-$tag-rumor"
        val incoming = incoming(toId, "synthetic contact reply")
        val own = ownRelaySend("nostr-out-$tag", "synthetic own message", MessageStatus.SENDING)

        val out = RowIds.rekey(listOf(incoming, own), own.id, toId) { it.copy(isPending = false, status = MessageStatus.SENT) }

        assertTrue("the contact's row was changed or dropped: ${out.map { it.text }}", out.any { it == incoming })
        val mine = out.filter { it.isOutgoing && it.text == own.text }
        assertEquals("the user's own row was dropped by the re-key: ${out.map { it.text }}", 1, mine.size)
        assertEquals("the user's own row did not take its result", MessageStatus.SENT, mine.single().status)
        val shown = RowIds.unique(out).map { it.text }
        assertTrue("both messages must stay visible: $shown", incoming.text in shown && own.text in shown)
    }

    @Test
    fun `rekey still merges into the user's own copy of the same message`() {
        val toId = "nmsg-$tag-rumor"
        val held = ownRelaySend(toId, "synthetic own message", MessageStatus.SENT)
        val own = ownRelaySend("nostr-out-$tag", "synthetic own message", MessageStatus.SENDING)

        val out = RowIds.rekey(listOf(held, own), own.id, toId) { it.copy(isPending = false, status = MessageStatus.SENT) }

        assertEquals("two copies of one own message must be one row: ${out.map { it.id.mask() }}", 1, out.size)
        assertEquals(toId, out.single().id)
    }

    @Test
    fun `a relay send whose rumor id an incoming row holds keeps both rows at the real rename site`() =
        runBlocking {
            val relay = RelayWorld()
            val incoming = incoming(relay.sharedId, "synthetic contact reply")
            relay.setPending(listOf(incoming))
            relay.answers += NostrChatBridge.PublishResult(acks = 1, messageId = relay.rumor)

            relay.vm.sendMessage(PEER, OWN_TEXT)
            awaitIdle(relay.vm)

            val rows = PaymentHarness.pendingMessages(relay.vm)
            assertTrue(
                "the contact's row under the same id was changed or dropped: ${rows.map { it.isOutgoing to it.text }}",
                rows.any { it == incoming },
            )
            assertEquals(
                "the user's own message was dropped by the re-key: ${rows.map { it.isOutgoing to it.text }}",
                1,
                rows.count { it.isOutgoing && it.text == OWN_TEXT },
            )
        }

    // ── Findings 3 and 4: two publishes with one rumor id ───────────────────────────────────────────────────

    @Test
    fun `two relay sends with one rumor id leave one row and the delivered one stays sent`() =
        runBlocking {
            val relay = RelayWorld()
            relay.answers += NostrChatBridge.PublishResult(acks = 1, messageId = relay.rumor)
            relay.answers += NostrChatBridge.PublishResult(acks = 0, messageId = relay.rumor, readableAcks = 0)

            relay.vm.sendMessage(PEER, OWN_TEXT)
            awaitIdle(relay.vm)
            relay.vm.sendMessage(PEER, OWN_TEXT)
            awaitIdle(relay.vm)

            relay.assertOneSentRow("two sends of one text (publishNostrAndRenderLocal)")
        }

    @Test
    fun `two payment requests with one rumor id leave one row and the delivered one stays sent`() =
        runBlocking {
            val relay = RelayWorld()
            relay.answers += NostrChatBridge.PublishResult(acks = 1, messageId = relay.rumor)
            // Only a public relay took the second: FAILED, and still re-keyed to the shared id (ZC-393).
            relay.answers += NostrChatBridge.PublishResult(acks = 0, messageId = relay.rumor, readableAcks = 1)

            relay.vm.sendPaymentRequest(PEER, REQUEST_AMOUNT, REQUEST_REASON)
            awaitIdle(relay.vm)
            relay.vm.sendPaymentRequest(PEER, REQUEST_AMOUNT, REQUEST_REASON)
            awaitIdle(relay.vm)

            relay.assertOneSentRow("two payment requests (sendPaymentRequest)")
        }

    @Test
    fun `lazyKeys gives every row its own key and never one of the screen's own keys`() {
        val id = "nmsg-$tag-k"
        val rows =
            listOf(
                incoming(id, "a"),
                incoming(id, "b"),
                incoming("$id#k2", "c"),
                incoming(id, "d"),
                incoming("header", "e"),
            )
        val reserved = setOf("header")

        val keys = RowIds.lazyKeys(rows, reserved)

        assertEquals("one key per row", rows.size, keys.size)
        assertEquals("a key repeats: $keys", keys.size, keys.toSet().size)
        assertTrue("a row took one of the screen's own keys: $keys", keys.none { it in reserved })
        assertEquals("a row with a unique id keeps it as its key", id, keys.first())
    }

    // ---------------------------------------------------------------- fixture

    /** The chat screen's Retry condition (ChatDetailView, "Retry affordance (Bug 8b)"). */
    private fun retryDrawn(m: ChatMessage): Boolean = m.isOutgoing && m.effectiveStatus == MessageStatus.FAILED && !m.optimistic

    private fun twoRequests(): List<ChatMessage> {
        val id = "nmsg-$tag-request"
        return listOf(
            request(id, 1_000_000L, "synthetic lunch", T0 + 10_000),
            request(id, 2_000_000L, "synthetic taxi", T0 + 20_000),
        )
    }

    private fun twoIncomingTexts(): List<ChatMessage> {
        val id = "nmsg-$tag-text"
        return listOf(incoming(id, "synthetic first text"), incoming(id, "synthetic second text").copy(timestamp = at(T0 + 40_000)))
    }

    private fun twoFailedOwnSends(): List<ChatMessage> {
        val id = "nmsg-$tag-own"
        return listOf(
            ownRelaySend(id, "synthetic own first", MessageStatus.FAILED),
            ownRelaySend(id, "synthetic own second", MessageStatus.FAILED).copy(timestamp = at(T0 + 50_000)),
        )
    }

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

    private fun incoming(
        id: String,
        text: String,
    ) = ChatMessage(
        id = id,
        txId = null,
        text = text,
        timestamp = at(T0 + 30_000),
        isOutgoing = false,
        peerAddress = CONTACT,
        status = MessageStatus.SENT,
    )

    private fun ownRelaySend(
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

    /** One chat screen (a Shielded chat) over [raw] as its rows, and the store it writes its hides and payments to. */
    private inner class PayWorld(
        val raw: List<ChatMessage>,
    ) {
        val prefs = PaymentPrefs(CONTACT)
        val seam = PaymentSeam(CONTACT)
        val hides: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val realIds: Set<String> = raw.map { it.id }.toSet()
        val vm: ChatViewModel =
            runBlocking { paymentViewModel(prefs, seam) }.also { vm ->
                PaymentHarness.setField(vm, "zchatPreferences", withHides(prefs.proxy))
                PaymentHarness.setField(vm, "pendingMessages", MutableStateFlow(raw))
                PaymentHarness.setField(vm, "hiddenMessages", MutableStateFlow<Set<String>>(emptySet()))
            }

        /** A tap on the row's Pay and on the confirm dialog's Pay (ChatDetailView: onPayRequest(amount, message.id)). */
        suspend fun pay(row: ChatMessage) {
            val pr = row.paymentRequest ?: throw AssertionError("fixture: not a request row")
            vm.fulfillPaymentRequest(CONTACT, pr.amountZatoshi, row.id)
            awaitIdle(vm)
        }

        fun memos(): List<String> = seam.proposalUris.flatMap { memosOf(it) }

        @Suppress("UNCHECKED_CAST")
        fun hiddenInMemory(): Set<String> =
            (
                ChatViewModel::class.java
                    .getDeclaredField("hiddenMessages")
                    .apply { isAccessible = true }
                    .get(vm) as MutableStateFlow<Set<String>>
            ).value

        fun assertPaidOnlyUnderRealIds(what: String) {
            val memoIds = memos().filter { it.startsWith(FULFIL_MEMO_PREFIX) }.map { it.removePrefix(FULFIL_MEMO_PREFIX) }
            val named = (prefs.paid + prefs.started.keys + memoIds).toSet()
            val strangers = named - realIds
            assertTrue(
                "$what: a payment, paid marker or started record is under ${strangers.map { it.mask() }}, an id no row holds " +
                    "(real ids ${realIds.map { it.mask() }}; paid ${prefs.paid.map { it.mask() }}, started " +
                    "${prefs.started.keys.map { it.mask() }}, submits ${seam.submits.get()}); the requester cannot match it " +
                    "and the row keeps offering Pay",
                strangers.isEmpty(),
            )
        }

        private fun withHides(inner: ZchatPreferences): ZchatPreferences =
            Proxy.newProxyInstance(ZchatPreferences::class.java.classLoader, arrayOf(ZchatPreferences::class.java)) {
                p,
                method,
                args,
                ->
                when (method.name) {
                    "hideMessage" -> {
                        hides += args!![0] as String
                        true
                    }
                    "getHiddenMessageIds" -> hides.toSet()
                    "hashCode" -> System.identityHashCode(p)
                    "equals" -> p === args?.get(0)
                    "toString" -> "Zc2820Prefs"
                    else ->
                        try {
                            if (args == null) method.invoke(inner) else method.invoke(inner, *args)
                        } catch (e: InvocationTargetException) {
                            throw e.targetException
                        }
                }
            } as ZchatPreferences
    }

    /** An Open chat over a fake relay publisher that answers [answers] in turn, all with one rumor id. */
    private inner class RelayWorld {
        val rumor = "$tag-rumor"
        val sharedId = "nmsg-$rumor"
        val answers: MutableList<NostrChatBridge.PublishResult> = Collections.synchronizedList(mutableListOf())
        val prefs = PaymentPrefs(PEER, mode = ConversationMode.OPEN, peerNostrPubkey = PEER_KEY)
        val seam = PaymentSeam(PEER)
        val vm: ChatViewModel = runBlocking { paymentViewModel(prefs, seam) }

        init {
            NostrChatBridge.registerPublisher { _, _ ->
                if (answers.isEmpty()) error("fixture: an unplanned publish") else answers.removeAt(0)
            }
        }

        fun setPending(rows: List<ChatMessage>) = PaymentHarness.setField(vm, "pendingMessages", MutableStateFlow(rows))

        fun assertOneSentRow(what: String) {
            val rows = PaymentHarness.pendingMessages(vm).filter { it.isOutgoing }
            assertEquals(
                "$what: the rows are ${rows.map { it.id.mask() to it.status }}; two publishes with one rumor id must " +
                    "leave one row under ${sharedId.mask()}",
                listOf(sharedId),
                rows.map { it.id },
            )
            val keys = RowIds.lazyKeys(PaymentHarness.pendingMessages(vm))
            assertEquals("$what: a LazyColumn key repeats: $keys", keys.size, keys.toSet().size)
            assertEquals(
                "$what: the delivered row shows ${rows.single().status} after the merge; a merge never turns SENT into FAILED",
                MessageStatus.SENT,
                rows.single().status,
            )
            val stored = prefs.pending[sharedId] ?: throw AssertionError("$what: nothing stored under ${sharedId.mask()}")
            assertEquals(
                "$what: the store holds ${stored.status} for the delivered row; a restart shows it not sent",
                MessageStatus.SENT.name,
                stored.status,
            )
        }
    }

    private fun memosOf(uri: String): List<String> =
        Regex("""[?&]memo(?:\.\d+)?=([A-Za-z0-9_%=-]+)""")
            .findAll(uri)
            .mapNotNull { m ->
                runCatching {
                    val raw = URLDecoder.decode(m.groupValues[1], "UTF-8").trimEnd('=')
                    String(Base64.getUrlDecoder().decode(raw), Charsets.UTF_8)
                }.getOrNull()
            }.toList()

    private fun clearProcessClaims() {
        @Suppress("UNCHECKED_CAST")
        (
            ChatViewModel::class.java
                .getDeclaredField("fulfilInFlight")
                .apply { isAccessible = true }
                .get(null) as MutableSet<String>
        ).clear()
    }

    /** The contact's chat as the screen draws it: [rows] through the real render pass and display, with [paid] paid. */
    private fun draw(
        rows: List<ChatMessage>,
        paid: Set<String>,
    ): List<ChatMessage> {
        var drawn: List<Conversation> = emptyList()
        runTest { drawn = DisplayVm(this).display(rows, paid.toSet()) }
        return drawn.single { it.peerAddress == CONTACT }.messages
    }

    /** As ChatNeverShowsTwoRowsWithOneIdTest.DisplayVm, with the paid set the pass reads. */
    private inner class DisplayVm(
        private val test: TestScope,
    ) {
        private val testDispatcher = test.coroutineContext[kotlin.coroutines.ContinuationInterceptor] as CoroutineDispatcher

        suspend fun display(
            rows: List<ChatMessage>,
            paid: Set<String>,
        ): List<Conversation> {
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
                        "getPaidRequestIds" to { _ -> paid },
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
            PaymentHarness.setField(vm, "paidRequestIds", MutableStateFlow(paid))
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
                    "toString" -> "Zc2820Repository"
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
                    "toString" -> "Zc2820Synchronizer"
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
        val CONTACT: String = SyntheticUnifiedAddress.mainnet(28_201)
        val ME: String = SyntheticUnifiedAddress.mainnet(28_203)
        const val PEER = "usyntheticzc2820relaypeer0001"
        const val PEER_KEY = "synthetic-zc2820-relay-key"
        const val OWN_TEXT = "synthetic zc2820 same text twice"
        const val REQUEST_AMOUNT = 25_000_000L
        const val REQUEST_REASON = "synthetic zc2820 rent"
        const val FULFIL_MEMO_PREFIX = "ZREQ_FULFILL|"
        const val REACTION_MEMO_PREFIX = "ZREACT|"
    }
}
