package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ChatSendCopy
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.awaitIdle
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.installClocks
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.priceQuestion
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.state
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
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
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * ZC-2642, ZC-2650 (money; money-path rule 2; owner W-243: fixed in 2.13.1). A fresh first message's send, after Pay,
 * writes the owed-KEX mark (ChatViewModel ~:22722, `setKexOwed(peer, true)`, commit()), then stores the message's row
 * (~:22758, `addPendingMessage`, apply(): asynchronous, on disk only some time later), then names that row as the owner
 * of the ZBOOT allowance its take wrote (~:22767, `adoptStoredZbootOwner`, commit()). A process death anywhere from the
 * mark until the row is durable leaves the mark (and the allowance and its owner) on disk with no row. After the restart
 * a block or a chat open runs `retryOwedKeyExchanges` -> `payOwedKex(forSend = false)`, which pays the KEX (about
 * 17,000 zat) alone for a message that does not exist on disk, and creates our key with it.
 *
 * The register first had this re-added RED as the death between the mark and the row write (afcd3ed87, reverted from the
 * 2.13.1 branch by 10ae59805); ZC-2650 widens it to the apply() window: the row write returned but was not yet durable.
 *
 * Wanted: after a death at any point between Pay and the row being durable, the restart's chat open and blocks ask the
 * SDK for nothing (0 proposals, 0 submits) unless the row is on disk; nothing beyond the Pay's quote is ever asked for.
 * The control is the same send dying right after its owed-KEX mark while its row is already durable (written with
 * `commitPendingMessage`): the same triggers do pay its owed KEX, within the quote. Whether a row was durable is read at
 * the death, before the restart's triggers run (a row a trigger might write does not excuse a payment).
 *
 * The window the row-first order opens (Fable review of cbbeb6e72, finding 4): a death right after the row is durable
 * and before the owed-KEX mark is written. Wanted: after the restart nothing is owed (no mark, no key), nothing is paid,
 * and the row shows FAILED with its reason and Retry.
 *
 * The store: a write through `commitPendingMessage` and every other write is durable when it returns; a row written by
 * `addPendingMessage` (apply()) is visible in the process but lost by a death that comes before it is flushed. The death:
 * every store call after the trigger write throws, as a killed process writes nothing more; the restart is a new
 * ChatViewModel over the same disk with ChatViewModel's process-wide state cleared. World: [ReRoutedFirstMessageChat] (real
 * send path, standing consent, relays up, the contact's relay key unknown, so the question quotes our ZBOOT) with
 * [ZbootOwnerRowStore]. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AnOwedKexMarkCutOffBeforeItsRowIsStoredPaysNothingAfterARestartTest {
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
    fun `ZC-2642 a death right after the owed-KEX mark pays nothing after a restart unless the row is on disk`() =
        runBlocking { assertNothingPaidWithoutARow(SendThenDie("usynthetic2642deathafterthemark", DieAfter.OWED_MARK)) }

    @Test
    fun `ZC-2650 a death right after the row write returned but before its apply was flushed pays nothing after a restart`() =
        runBlocking { assertNothingPaidWithoutARow(SendThenDie("usynthetic2650deathafterrowapply", DieAfter.ROW_WRITE_LOST)) }

    @Test
    fun `ZC-2650 a death right after the allowance owner adopt with the row apply not flushed pays nothing after a restart`() =
        runBlocking { assertNothingPaidWithoutARow(SendThenDie("usynthetic2650deathafteradopt", DieAfter.OWNER_ADOPT_LOST)) }

    /**
     * ZC-2650, second window: a first message whose Pay lands while another send is running is queued: `writePendingRow`
     * (~:19837) stores its row with `addPendingMessage` (apply()), and the queue's `doSendMessage(existingPendingId)` later
     * writes the allowance owner and the owed-KEX mark (commit()). A death right after the mark, the row's apply not yet
     * flushed, leaves the mark with no row. (A Shielded attachment's first message and a quoted send take the same
     * `writePendingRow`.)
     */
    @Test
    fun `ZC-2650 a queued first message dying after its owed-KEX mark with its row apply not flushed pays nothing after a restart`() =
        runBlocking {
            assertNothingPaidWithoutARow(SendThenDie("usynthetic2650queueddeathaftermark", DieAfter.OWED_MARK, queued = true))
        }

    @Test
    fun `ZC-2642 a death between the durable row and the owed-KEX mark owes and pays nothing, the row shows FAILED with Retry`() =
        runBlocking {
            val run = SendThenDie("usynthetic2642deathbeforethemark", DieAfter.ROW_DURABLE_BEFORE_MARK)
            run.sendAndDie()
            val rowsAtDeath = run.rowIdsOnDisk()
            assertEquals("fixture: the message's row was not durable at the death ($rowsAtDeath)", 1, rowsAtDeath.size)
            assertFalse("fixture: the owed-KEX mark was written before the death", run.world.chat.owedMarkWritten())

            val paid = run.restartAndRunTheTriggers()

            assertEquals("a first message that died before its owed-KEX mark had a KEX paid after a restart", 0, paid)
            assertEquals("a submit after a restart for a message that died before its owed-KEX mark", 0, run.submitsAfterRestart())
            assertFalse("a KEX is owed after a restart for a message that died before its mark", run.world.prefs.isKexOwed(run.peer))
            assertFalse("our key was created after a restart for a message that died before its mark", run.world.chat.keyCreated())
            // The chat screen of the new process reads the stored rows (loadPendingMessagesFromPrefs, as on a start).
            PaymentHarness.loadPendingMessagesFromPrefs(run.fresh)
            val shown = PaymentHarness.pendingMessages(run.fresh).singleOrNull { it.id == rowsAtDeath.single() }
            assertTrue(
                "after a restart the stored row of a message that died before its mark is not shown FAILED with Retry: $shown",
                shown != null &&
                    shown.status == MessageStatus.FAILED &&
                    !shown.isPending &&
                    ChatSendCopy.failureReasonFor(shown) != null,
            )
            assertWithinTheQuote(run)
        }

    @Test
    fun `control - the same send dying right after its owed-KEX mark with its row durable has its owed KEX paid within the quote`() =
        runBlocking {
            val run = SendThenDie("usynthetic2642deathafterdurablerow", DieAfter.OWED_MARK_ROW_DURABLE)
            run.sendAndDie()
            assertTrue("fixture: the row did not reach the disk before the death", run.rowsOnDisk() > 0)

            val paid = run.restartAndRunTheTriggers()

            assertTrue("the owed KEX of a stored first message was not paid by a block or a chat open after a restart", paid >= 1)
            assertWithinTheQuote(run)
        }

    private suspend fun assertNothingPaidWithoutARow(run: SendThenDie) {
        run.sendAndDie()
        // Read at the death, before any trigger of the restart could write a row.
        val rows = run.rowIdsOnDisk().size
        val paid = run.restartAndRunTheTriggers()
        val submitted = run.submitsAfterRestart()
        if (rows == 0) {
            assertEquals(
                "after a restart, a first message that died at ${run.at} (before its row was durable) had its owed KEX " +
                    "paid by a block or a chat open ($paid payment(s) asked of the SDK, $submitted submit(s); rows on disk: " +
                    "$rows at the death; mark still owed: ${run.world.prefs.isKexOwed(run.peer)}; our key created: " +
                    "${run.world.chat.keyCreated()}): about 17,000 zat for a message that never existed on disk",
                0,
                paid,
            )
            assertEquals("a submit after a restart with no row on disk (death at ${run.at})", 0, submitted)
        }
        assertWithinTheQuote(run)
    }

    private fun assertWithinTheQuote(run: SendThenDie) {
        val quoted = run.quotedTransactions
        assertTrue(
            "the send and the restart asked the SDK for ${run.world.proposals()} payment(s), more than the $quoted the " +
                "Pay quoted (death at ${run.at})",
            run.world.proposals() <= quoted,
        )
    }

    private enum class DieAfter { OWED_MARK, ROW_WRITE_LOST, OWNER_ADOPT_LOST, OWED_MARK_ROW_DURABLE, ROW_DURABLE_BEFORE_MARK }

    private class SendThenDie(
        val peer: String,
        val at: DieAfter,
        private val queued: Boolean = false,
    ) {
        val world = ReRoutedFirstMessageChat(peer, consent = true)
        val store = ZbootOwnerRowStore(world)
        var quotedTransactions = Int.MAX_VALUE
        private var submitsBefore = 0

        lateinit var fresh: ChatViewModel

        fun rowsOnDisk(): Int = rowIdsOnDisk().size

        fun rowIdsOnDisk(): List<String> =
            world.chat.prefs
                .getPendingMessages()
                .filter { it.peerAddress == peer }
                .map { it.id }

        private fun submits(): Int =
            world.chat.fixture.seam.submits
                .get()

        fun submitsAfterRestart(): Int = submits() - submitsBefore

        suspend fun sendAndDie() {
            world.relaysUp()
            val vm = store.on(world.viewModel())
            val now = AtomicLong(CLOCK_START_MS)
            assertTrue("fixture: ChatViewModel has no paidQuestionClock", installClocks(vm) { now.get() })
            val death = Death(store.prefs, peer, at)
            PaymentHarness.setField(vm, "zchatPreferences", death.prefs)

            assertTrue("fixture: the first message was not accepted", world.chat.typeAndSend(vm, TEXT))
            val asked = priceQuestion(vm) ?: throw AssertionError("fixture: no first-message question: ${state(vm)}")
            quotedTransactions = asked.confirmation.onChainMessages
            now.addAndGet(ChatViewModel.PAID_QUESTION_REPLACE_GUARD_MS + 1)
            if (queued) {
                // Another send is running when the Pay lands: the first message is queued (its row stored), then run.
                sendingState(vm).value = SendMessageState.Sending
                vm.confirmPaidAction(asked.questionId)
                assertTrue(
                    "fixture: the Pay was not queued (state ${state(vm)})",
                    PaymentHarness.eventually(WAIT_MS) { queuedCount(vm) == 1 },
                )
                assertFalse("fixture: the queued Pay reached its owed-KEX mark before the queue ran", death.died)
                sendingState(vm).value = SendMessageState.Idle
                ChatViewModel::class.java
                    .getDeclaredMethod("processNextQueuedMessage")
                    .apply { isAccessible = true }
                    .invoke(vm)
            } else {
                vm.confirmPaidAction(asked.questionId)
            }
            assertTrue(
                "fixture: the send never reached the death point $at (state ${state(vm)})",
                PaymentHarness.eventually(WAIT_MS) { death.died },
            )
            assertEquals("fixture: something was paid before the death", 0, world.proposals())
            assertFalse("fixture: our key exists after the death", world.chat.keyCreated())
        }

        /** The restart (a new process, the same disk), then a chat open and two blocks. @return payments asked after it. */
        suspend fun restartAndRunTheTriggers(): Int {
            val before = world.proposals()
            submitsBefore = submits()
            ReRoutedFirstMessageChat.resetProcessState()
            LiveSenders.resetForTest()
            world.relaysUp()
            fresh = store.on(world.viewModel())
            fresh.retryOwedKeyExchange(peer)
            awaitIdle(fresh)
            world.chat.tick(fresh, FIRST_BLOCK)
            awaitIdle(fresh)
            world.chat.tick(fresh, FIRST_BLOCK + 1)
            awaitIdle(fresh)
            return world.proposals() - before
        }
    }

    /** The durable version of a row an apply() replaced (null: none). */
    private class Durable(
        val row: ZchatPreferences.PendingMessageData?,
    )

    /**
     * [inner] as the disk sees it: a row written by `addPendingMessage` (apply()) and not yet rewritten by
     * `commitPendingMessage` is lost at the death; [DieAfter.OWED_MARK_ROW_DURABLE] dies at the owed-KEX mark only while
     * a row of [peer] is durable (its last write was a commit);
     * every call after the [at] write throws: the process died right there.
     */
    private class Death(
        private val inner: ZchatPreferences,
        private val peer: String,
        private val at: DieAfter,
    ) {
        @Volatile var died = false

        /** Rows of [peer] whose last write was an apply(), with the durable version they replace (null: none). */
        private val unflushed = ConcurrentHashMap<String, Durable>()

        private fun durableRow(id: String): ZchatPreferences.PendingMessageData? = inner.getPendingMessages().firstOrNull { it.id == id }

        private fun durableRowOfPeer(): Boolean =
            inner.getPendingMessages().any { it.peerAddress == peer && !unflushed.containsKey(it.id) }

        private fun dieNow() {
            died = true
            for ((id, before) in unflushed) {
                val durable = before.row
                if (durable == null) inner.removePendingMessage(id) else inner.commitPendingMessage(durable)
            }
            unflushed.clear()
        }

        val prefs: ZchatPreferences =
            Proxy.newProxyInstance(
                ZchatPreferences::class.java.classLoader,
                arrayOf(ZchatPreferences::class.java),
            ) { p, method, args ->
                when (method.name) {
                    "toString" -> "Death"
                    "hashCode" -> System.identityHashCode(p)
                    "equals" -> p === args?.get(0)
                    else -> {
                        if (died) throw CancellationException("synthetic process death: ${method.name} never ran")
                        val row = args?.firstOrNull() as? ZchatPreferences.PendingMessageData
                        val peersRow = row != null && row.peerAddress == peer
                        if (peersRow && method.name == "addPendingMessage" && !unflushed.containsKey(row.id)) {
                            unflushed[row.id] = Durable(durableRow(row.id))
                        }
                        if (peersRow && method.name == "commitPendingMessage") unflushed.remove(row.id)
                        val result =
                            try {
                                method.invoke(inner, *(args ?: emptyArray()))
                            } catch (e: InvocationTargetException) {
                                throw e.targetException
                            }
                        val trigger =
                            when (at) {
                                DieAfter.OWED_MARK -> method.name == "setKexOwed" && args?.get(0) == peer && args[1] == true
                                DieAfter.OWED_MARK_ROW_DURABLE ->
                                    method.name == "setKexOwed" && args?.get(0) == peer && args[1] == true && durableRowOfPeer()
                                DieAfter.ROW_DURABLE_BEFORE_MARK -> peersRow && method.name == "commitPendingMessage"
                                DieAfter.ROW_WRITE_LOST ->
                                    peersRow && (method.name == "addPendingMessage" || method.name == "commitPendingMessage")
                                DieAfter.OWNER_ADOPT_LOST ->
                                    method.name == "setZbootQuotedRow" &&
                                        args?.get(0) == peer &&
                                        (args[1] as? String)?.let { id -> durableRow(id)?.peerAddress == peer } == true
                            }
                        if (trigger) dieNow()
                        result
                    }
                }
            } as ZchatPreferences
    }

    private companion object {
        @Suppress("UNCHECKED_CAST")
        fun sendingState(vm: ChatViewModel): MutableStateFlow<SendMessageState> =
            ChatViewModel::class.java
                .getDeclaredField("_sendMessageState")
                .apply { isAccessible = true }
                .get(vm) as MutableStateFlow<SendMessageState>

        fun queuedCount(vm: ChatViewModel): Int =
            (
                ChatViewModel::class.java
                    .getDeclaredField("messageQueue")
                    .apply { isAccessible = true }
                    .get(vm) as List<*>
            ).size

        const val CLOCK_START_MS = 1_000_000L
        const val WAIT_MS = 5_000L
        const val FIRST_BLOCK = 3_000_000L
        const val TEXT = "synthetic first words cut off before their row was durable"
    }
}
