package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * ZC-2191 (register, medium, money; Fable's re-review of ee5a60d3d..73552a5d3) — the ZC-2187 state: a New Chat first
 * message in Tunnel waits for its funds, its Delete dies right after the tombstone, so the setup withdraw never ran. After
 * the restart a block resumes the stop (endTombstonedWaitingRow) and writes the setup withdraw first; the row ends only once
 * that write is saved.
 *
 * But the conversation-mode file is a real SharedPreferences: a commit() that fails still changes the live value
 * (ZchatPreferences, the comment at markPendingRowDeleted). Block N: the commit fails, the row keeps waiting, and the live
 * value already reads "withdrawn". Block N+1: the resume reads the live value first, sees "withdrawn", writes nothing and
 * ends the row. The next process reads no mark on disk, the row no longer holds the contact's KEX back, and opening the
 * chat (ensureNostrBootstrapSent) pays a KEX for a message the user deleted.
 *
 * Wanted: 0 submits through the blocks, the restart, a chat open, the contact's answer and another open. Control: the same
 * path over the same two-layer store with every commit saved pays nothing.
 *
 * Real ZchatComposeVM and ChatViewModel over [OneDecisionWorld], [Tombstones] and [ProcessDeath]; the setup-withdrawn mark
 * in two layers ([SetupMarks], as AnUnsavedZbootWithdrawalIsWrittenAgainByEveryLookTest holds the quote). Synthetic data.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TombstonedRowEndedOnAnUnsavedSetupWithdrawPaysNoKexTest {
    private val sendScopes = SendHarnessScopes()

    private companion object {
        const val STORE_MARK_ROW_DELETED = "markPendingRowDeleted"
        const val BLOCKS_AFTER_FAILED_COMMIT = 2
    }

    @Before
    fun setUp() {
        LiveSenders.resetForTest()
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        FirstMessagePlanChat.resetOwedKexState()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
        FirstMessagePlanChat.resetOwedKexState()
        LiveSenders.resetForTest()
    }

    @Test
    fun `a resumed stop whose setup withdraw commit failed but changed the live value pays no KEX after a restart`() =
        runBlocking {
            val (world, tombs, marks, dead) = deletedDyingAfterItsTombstone()
            val fresh = coldStart(world, dead, tombs, marks)
            world.fundsConfirmed()
            marks.commitsFail = true
            world.funds.block(fresh)
            world.funds.paymentsSettled()
            marks.commitsFail = false
            assertTrue("fixture: the resume did not try to withdraw the setup", marks.withdrawWrites.get() >= 1)
            assertTrue("fixture: the failed commit did not change the live value", world.peer in marks.live)
            assertFalse("fixture: the failed commit reached the disk", world.peer in marks.disk)
            assertNothingPays(world, fresh, tombs, marks, "the resume's setup withdraw commit failed once")
        }

    @Test
    fun `control - the same resumed stop with every commit saved pays no KEX after a restart`() =
        runBlocking {
            val (world, tombs, marks, dead) = deletedDyingAfterItsTombstone()
            val fresh = coldStart(world, dead, tombs, marks)
            world.fundsConfirmed()
            world.funds.block(fresh)
            world.funds.paymentsSettled()
            assertTrue("fixture: the resume's setup withdraw was not saved", world.peer in marks.disk)
            assertNothingPays(world, fresh, tombs, marks, "control: every commit saved")
        }

    private data class Deleted(
        val world: OneDecisionWorld,
        val tombs: Tombstones,
        val marks: SetupMarks,
        val dead: ChatViewModel,
    )

    /** New Chat in Tunnel, Pay while the funds confirm, Delete dying right after the tombstone: nothing paid, no mark. */
    private suspend fun deletedDyingAfterItsTombstone(): Deleted {
        val world = OneDecisionWorld()
        world.memory.answers["getQuotedChatSetupPeers"] = setOf(world.peer)
        world.memory.consent = true
        world.fundsStillConfirming()
        val form = world.newChatIn(ConversationMode.TUNNEL)
        world.tap(form)
        world.pay(form)
        val row = world.funds.row()
        assertNotNull("fixture: Pay saved no waiting row", row)
        assertNotNull("fixture: the waiting row has no accepted price", row!!.acceptedPriceZatoshi)
        assertEquals("fixture: Pay paid while the funds confirm", 0, world.submits())
        val tombs = Tombstones()
        val marks = SetupMarks()
        val vm = world.chatScreen().overTombstones(tombs).overSetupMarks(marks)
        val death = ProcessDeath().apply { dieAfter += STORE_MARK_ROW_DELETED }
        vm.overProcessDeath(death)
        runCatching { vm.hideMessage(row.id) }
        assertTrue("fixture: the delete did not reach its tombstone", death.died)
        assertTrue("fixture: the tombstone was not written", row.id in tombs.ids)
        assertTrue("fixture: the row is not on disk waiting after the death", world.funds.isWaiting(row.id))
        assertFalse("fixture: the setup withdraw was written before the death", world.peer in marks.disk)
        return Deleted(world, tombs, marks, vm)
    }

    /** The next process: the screen over the same disk, the live setup marks read back from it. */
    private suspend fun coldStart(
        world: OneDecisionWorld,
        old: ChatViewModel,
        tombs: Tombstones,
        marks: SetupMarks,
    ): ChatViewModel {
        marks.restart()
        val after = world.funds.restart(old)
        PaymentHarness.setField(after, "zchatPreferences", world.store)
        PaymentHarness.setField(after, "accountDataSource", world.accounts)
        canHideMessages(after)
        return after.overTombstones(tombs).overSetupMarks(marks)
    }

    private suspend fun assertNothingPays(
        world: OneDecisionWorld,
        first: ChatViewModel,
        tombs: Tombstones,
        marks: SetupMarks,
        why: String,
    ) {
        repeat(BLOCKS_AFTER_FAILED_COMMIT) {
            world.funds.block(first)
            world.funds.paymentsSettled()
        }
        assertEquals("a block paid for the Tunnel first message the user deleted ($why)", 0, world.submits())
        val next = coldStart(world, first, tombs, marks)
        world.funds.block(next)
        world.funds.paymentsSettled()
        world.openChat(next)
        world.funds.paymentsSettled()
        assertEquals(
            "opening the chat after a restart paid a key exchange for the Tunnel first message the user deleted ($why; " +
                "row on disk: ${world.funds.row()?.let { "${it.status}, pending ${it.isPending}" }}; setup withdrawn on " +
                "disk: ${world.peer in marks.disk}; withdraw writes ${marks.withdrawWrites.get()}; paid " +
                "${world.wallet.paid.size} time(s))",
            0,
            world.submits(),
        )
        world.contactAnswered()
        world.funds.block(next)
        world.openChat(next)
        world.funds.paymentsSettled()
        assertEquals("the contact's answer paid a setup for the Tunnel first message the user deleted ($why)", 0, world.submits())
    }

    /**
     * The setup-withdrawn mark as the conversation-mode file keeps it: [live] is what this process reads, [disk] what the
     * next one will. While [commitsFail], a write changes the live value and answers "not saved"; the disk keeps what it had.
     */
    private class SetupMarks {
        val live: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val disk: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val withdrawWrites = AtomicInteger(0)

        @Volatile var commitsFail = false

        fun restart() {
            live.clear()
            live += disk
        }

        fun write(
            peer: String,
            withdrawn: Boolean,
        ): Boolean {
            if (withdrawn) withdrawWrites.incrementAndGet()
            if (withdrawn) live += peer else live -= peer
            if (commitsFail) return false
            if (withdrawn) disk += peer else disk -= peer
            return true
        }
    }

    private fun ChatViewModel.overSetupMarks(marks: SetupMarks): ChatViewModel {
        val inner = storeOf(this)
        val wrapped =
            Proxy.newProxyInstance(
                ZchatPreferences::class.java.classLoader,
                arrayOf(ZchatPreferences::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "isAutomaticSetupWithdrawn" -> args!![0] as String in marks.live
                    "setAutomaticSetupWithdrawn" -> marks.write(args!![0] as String, args[1] as Boolean)
                    else ->
                        try {
                            method.invoke(inner, *(args ?: emptyArray()))
                        } catch (e: InvocationTargetException) {
                            throw e.targetException
                        }
                }
            } as ZchatPreferences
        PaymentHarness.setField(this, "zchatPreferences", wrapped)
        return this
    }
}
