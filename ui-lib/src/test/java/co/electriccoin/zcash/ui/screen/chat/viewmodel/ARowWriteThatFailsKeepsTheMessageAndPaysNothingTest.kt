package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ChatMessage
import co.electriccoin.zcash.ui.screen.chat.model.ChatSendCopy
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import co.electriccoin.zcash.ui.screen.chat.model.ZFILEMessage
import co.electriccoin.zcash.ui.screen.chat.model.ZFILEType
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.awaitIdle
import co.electriccoin.zcash.ui.screen.chat.viewmodel.PaymentHarness.firstOutputAmount
import co.electriccoin.zcash.ui.screen.chat.viewmodel.PaymentHarness.paymentViewModel
import co.electriccoin.zcash.ui.screen.chat.viewmodel.PaymentHarness.zec
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.installClocks
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.priceQuestion
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.state
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * ZC-2642, ZC-2650 round 2 (money; money-path rule 2; Fable review of cbbeb6e72, findings 1, 3 and 4; GPT finding 1).
 * Since the row-first fix (ae45b5444) a fresh message's row is written with `commitPendingMessage` before anything owed
 * for it. When that write fails (the store cannot save), ChatViewModel ~:22760 removes the row from the chat, and the
 * queued path ~:19855 does too and, while another send is Sending, shows nothing at all.
 *
 * Decided (orchestrator, round 2): when the row write fails, the send keeps a FAILED row in the chat (retryable once
 * storage works; its payload, a ZFILE included, kept), and nothing is marked, owed, allowed or paid. The queued path shows
 * a one-shot storage notice even while another send is Sending, without changing that send's state. (The switched-row
 * Retry's case is in QueuedTunnelMessagesStayOffRelaysAfterShieldedSwitchTest, B2-8, whose fixture it needs.)
 *
 * The failing store: [CommitFails], every `commitPendingMessage` of the contact's rows throws while [CommitFails.fails].
 * Worlds: [ReRoutedFirstMessageChat] (a new contact, the question quotes our ZBOOT) and [PaymentHarness] (a keyed contact).
 * Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ARowWriteThatFailsKeepsTheMessageAndPaysNothingTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() {
        LiveSenders.resetForTest()
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        ReRoutedFirstMessageChat.resetProcessState()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
        ReRoutedFirstMessageChat.resetProcessState()
        LiveSenders.resetForTest()
    }

    @Test
    fun `a first message whose row write fails keeps a FAILED retryable row and marks, owes, allows and pays nothing`() =
        runBlocking<Unit> {
            val peer = "usynthetic2642rowwritefails"
            val world = ReRoutedFirstMessageChat(peer, consent = true)
            val store = ZbootOwnerRowStore(world)
            world.relaysUp()
            val vm = store.on(world.viewModel())
            val now = AtomicLong(CLOCK_START_MS)
            assertTrue("fixture: ChatViewModel has no paidQuestionClock", installClocks(vm) { now.get() })
            val failing = CommitFails(store.prefs, peer)
            PaymentHarness.setField(vm, "zchatPreferences", failing.prefs)

            assertTrue("fixture: the first message was not accepted", world.chat.typeAndSend(vm, FIRST_TEXT))
            val asked = priceQuestion(vm) ?: throw AssertionError("fixture: no first-message question: ${state(vm)}")
            assertTrue("fixture: the question does not quote our ZBOOT", asked.confirmation.includesRelayIdentity)
            now.addAndGet(ChatViewModel.PAID_QUESTION_REPLACE_GUARD_MS + 1)
            vm.confirmPaidAction(asked.questionId)
            assertTrue(
                "fixture: the send did not end (state ${state(vm)})",
                PaymentHarness.eventually(WAIT_MS) { state(vm) !is SendMessageState.Sending },
            )
            awaitIdle(vm)
            assertTrue("fixture: the row write was never tried", failing.failed > 0)

            assertEquals("a first message whose row was not stored asked the SDK for a payment", 0, world.proposals())
            assertFalse("a first message whose row was not stored wrote the owed-KEX mark", world.chat.owedMarkWritten())
            assertFalse("a first message whose row was not stored left a KEX owed", world.prefs.isKexOwed(peer))
            assertFalse("a first message whose row was not stored created our key", world.chat.keyCreated())
            assertFalse("a first message whose row was not stored left its quoted-ZBOOT allowance standing", peer in world.quoted)
            assertKeptFailed(vm, peer, FIRST_TEXT, "a first message whose row write failed")
        }

    @Test
    fun `a fresh send whose row write fails stays in the chat FAILED and its Retry pays once when storage works`() =
        runBlocking<Unit> {
            val prefs = PaymentPrefs(PEER)
            val seam = PaymentSeam(PEER)
            val vm = paymentViewModel(prefs, seam)
            val failing = CommitFails(prefs.proxy, PEER)
            PaymentHarness.setField(vm, "zchatPreferences", failing.prefs)

            assertTrue("fixture: the send was not accepted", vm.sendMessage(PEER, PLAIN_TEXT, CHOSEN))
            awaitIdle(vm)
            assertTrue("fixture: the row write was never tried", failing.failed > 0)
            assertEquals("a send whose row was not stored reached the SDK", 0, seam.submits.get())
            val kept = assertKeptFailed(vm, PEER, PLAIN_TEXT, "a fresh send whose row write failed")
            assertEquals("the kept row lost its chosen amount", CHOSEN, kept.sendAmountZatoshi)

            failing.fails = false
            assertTrue("the Retry of the kept row was refused once storage works (${state(vm)})", vm.retryMessage(PEER, kept.id))
            awaitIdle(vm)
            assertEquals("the Retry of the kept row did not pay exactly once once storage works", 1, seam.submits.get())
            assertEquals(zec(CHOSEN), firstOutputAmount(seam.proposalUris.last()))
        }

    @Test
    fun `a fresh file send whose row write fails keeps its ZFILE payload in a FAILED row and pays nothing`() =
        runBlocking<Unit> {
            val prefs = PaymentPrefs(PEER)
            val seam = PaymentSeam(PEER)
            val vm = paymentViewModel(prefs, seam)
            val failing = CommitFails(prefs.proxy, PEER)
            PaymentHarness.setField(vm, "zchatPreferences", failing.prefs)
            val zfile = syntheticZfile()

            assertTrue("fixture: the file send was not accepted (${state(vm)})", vm.sendMessage(PEER, zfile, CHOSEN))
            awaitIdle(vm)
            assertTrue("fixture: the row write was never tried", failing.failed > 0)
            assertEquals("a file send whose row was not stored reached the SDK", 0, seam.submits.get())
            val rows = PaymentHarness.pendingMessages(vm).filter { it.isOutgoing && it.peerAddress == PEER }
            val kept = rows.singleOrNull { it.fileZfileContent == zfile }
            assertTrue(
                "a file send whose row write failed lost its ZFILE payload: no row keeps it (rows ${rows.map { it.id to it.status }})",
                kept != null,
            )
            assertEquals("the kept file row is not FAILED", MessageStatus.FAILED, kept!!.status)
            assertFalse("the kept file row still shows as sending", kept.isPending)
            assertTrue("the kept file row offers no Retry", ChatSendCopy.failureReasonFor(kept) != null)
        }

    @Test
    fun `a queued send whose row write fails while another send runs shows the storage notice once and keeps that send's state`() =
        runBlocking<Unit> {
            val prefs = PaymentPrefs(PEER)
            val seam = PaymentSeam(PEER)
            val vm = paymentViewModel(prefs, seam)
            val failing = CommitFails(prefs.proxy, PEER)
            PaymentHarness.setField(vm, "zchatPreferences", failing.prefs)
            // Another send is running: this Pay is queued behind it (ChatViewModel ~:19871).
            PaymentHarness.setSendMessageState(vm, SendMessageState.Sending)
            val scope = CoroutineScope(Job() + Dispatchers.Unconfined)
            try {
                val notices = NoticeWatch(vm, scope)

                val accepted = vm.sendMessage(PEER, PLAIN_TEXT, CHOSEN)
                awaitIdle(vm)

                assertTrue("fixture: the row write was never tried", failing.failed > 0)
                assertFalse("a queued send whose row was not stored reported accepted (the screen would clear the text)", accepted)
                assertEquals("a queued send whose row was not stored was queued", 0, queuedCount(vm))
                assertEquals("a queued send whose row was not stored reached the SDK", 0, seam.submits.get())
                assertTrue(
                    "the running send's state changed (${state(vm)})",
                    state(vm) is SendMessageState.Sending,
                )
                val seen = notices.storageNotices()
                assertTrue(
                    "a queued send whose row was not stored showed no storage notice while another send was Sending (notice or " +
                        "event flows of ChatViewModel: ${notices.watched}; storage notices seen: $seen)",
                    seen.values.any { it == 1 },
                )
                assertTrue("the storage notice of one failed send was shown more than once: $seen", seen.values.all { it <= 1 })
            } finally {
                scope.cancel()
            }
        }

    /** The one outgoing row of [peer] with [text]: shown FAILED, not pending, with a reason and Retry. */
    private fun assertKeptFailed(
        vm: ChatViewModel,
        peer: String,
        text: String,
        what: String,
    ): ChatMessage {
        val rows = PaymentHarness.pendingMessages(vm).filter { it.isOutgoing && it.peerAddress == peer }
        val kept = rows.singleOrNull { it.text == text }
        assertTrue("$what is gone from the chat: no row keeps its text (rows ${rows.map { it.id to it.status }})", kept != null)
        assertEquals("$what: the kept row is not FAILED", MessageStatus.FAILED, kept!!.status)
        assertFalse("$what: the kept row still shows as sending", kept.isPending)
        assertFalse("$what: the kept row says it may have been sent", kept.sendMayHaveGoneOut)
        assertTrue("$what: the kept row offers no Retry", ChatSendCopy.failureReasonFor(kept) != null)
        return kept
    }

    /** [inner], whose `commitPendingMessage` of [peer]'s rows throws while [fails]. */
    private class CommitFails(
        private val inner: ZchatPreferences,
        private val peer: String,
    ) {
        @Volatile var fails = true

        @Volatile var failed = 0

        val prefs: ZchatPreferences =
            Proxy.newProxyInstance(
                ZchatPreferences::class.java.classLoader,
                arrayOf(ZchatPreferences::class.java),
            ) { p, method, args ->
                when (method.name) {
                    "toString" -> "CommitFails"
                    "hashCode" -> System.identityHashCode(p)
                    "equals" -> p === args?.get(0)
                    else -> {
                        val row = args?.firstOrNull() as? ZchatPreferences.PendingMessageData
                        if (fails && method.name == "commitPendingMessage" && row?.peerAddress == peer) {
                            failed++
                            throw IllegalStateException("synthetic durable write failure")
                        }
                        try {
                            method.invoke(inner, *(args ?: emptyArray()))
                        } catch (e: InvocationTargetException) {
                            throw e.targetException
                        }
                    }
                }
            } as ZchatPreferences
    }

    /**
     * What ChatViewModel's one-shot notices carry: every instance flow or channel whose name says notice or event (the
     * running send's [SendMessageState] is not one), installed if the allocation left it unset, watched from now on.
     * [storageNotices]: by field, how many values carried [ChatSendCopy.STORAGE_PAUSED_PAID_STEP].
     */
    private class NoticeWatch(
        vm: ChatViewModel,
        scope: CoroutineScope,
    ) {
        private val counts = ConcurrentHashMap<String, Int>()
        private val channels = mutableMapOf<String, ReceiveChannel<*>>()
        val watched = mutableListOf<String>()

        init {
            for (field in ChatViewModel::class.java.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || !NAME.containsMatchIn(field.name)) continue
                field.isAccessible = true
                val type = field.type
                when {
                    SharedFlow::class.java.isAssignableFrom(type) -> {
                        val flow =
                            (field.get(vm) as SharedFlow<*>?) ?: when {
                                StateFlow::class.java.isAssignableFrom(type) -> MutableStateFlow<Any?>(null)
                                else -> MutableSharedFlow<Any?>(extraBufferCapacity = 16)
                            }.also { field.set(vm, it) }
                        watched += field.name
                        scope.launch { flow.collect { record(field.name, it) } }
                    }
                    ReceiveChannel::class.java.isAssignableFrom(type) -> {
                        val channel = (field.get(vm) as ReceiveChannel<*>?) ?: Channel<Any?>(Channel.UNLIMITED).also { field.set(vm, it) }
                        watched += field.name
                        channels[field.name] = channel
                    }
                }
            }
        }

        private fun record(
            name: String,
            value: Any?,
        ) {
            if (value?.toString()?.contains(ChatSendCopy.STORAGE_PAUSED_PAID_STEP) == true) counts.merge(name, 1, Int::plus)
        }

        fun storageNotices(): Map<String, Int> {
            for ((name, channel) in channels) {
                while (true) record(name, channel.tryReceive().getOrNull() ?: break)
            }
            return counts.toMap()
        }

        private companion object {
            val NAME = Regex("notice|event", RegexOption.IGNORE_CASE)
        }
    }

    private companion object {
        const val PEER = "usyntheticrowwritefailspeer1"
        const val CHOSEN = 50_000L
        const val CLOCK_START_MS = 1_000_000L
        const val WAIT_MS = 5_000L
        const val FIRST_TEXT = "synthetic first words whose row could not be stored"
        const val PLAIN_TEXT = "synthetic message whose row could not be stored"

        fun queuedCount(vm: ChatViewModel): Int =
            (
                ChatViewModel::class.java
                    .getDeclaredField("messageQueue")
                    .apply { isAccessible = true }
                    .get(vm) as List<*>
            ).size

        fun syntheticZfile(): String =
            ZFILEMessage(
                hash = "0123456789abcdef0123456789abcdef",
                type = ZFILEType.JPEG,
                size = 4_096L,
                url = "https://nostr.download/" + "ab".repeat(32),
                wrappedKey = "c3ludGhldGljLXdyYXBwZWQta2V5",
                blurhash = "",
            ).serialize()
    }
}
