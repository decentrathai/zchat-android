package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap

/**
 * ZC-2001 (Fable money review 3 of 69599097b..37ed32fbd, finding 1, 17 Nov 2026; register medium; money-path rule 2) — a
 * first message to a new contact waits for its funds. It was resumed once, which wrote the KEX owed for it, and its key
 * exchange has not gone out (the process was killed after the mark): the waiting row and the mark are on disk. Delete
 * (cancelKexOwedOnlyFor) removes the row first and only then reads the hidden list and clears the mark. When Delete stops
 * between the two (the hidden-list read throws, or the process dies right after the row's removal is committed), the mark
 * stays with no row behind it. A later block's guard (owedKexOnlyForDeletedRows) finds no unsent row, answers "not only for
 * deleted rows", and the block pays the KEX alone for a message the user deleted.
 *
 * Wanted: after the faulted delete and two blocks (the funds now spendable) no submit, and no owed-KEX mark of the contact
 * without an unsent row of it on disk. Controls: a delete with no fault leaves no mark and pays nothing; with no delete a
 * block pays the waiting message (the blocks of this fixture do pay). Real ChatViewModel send, delete and block tick over
 * [FundsConfirmingChat] and [StoreFaults]; every address, key and txid is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PartialDeleteLeavesNoOrphanOwedKexTest {
    private val sendScopes = SendHarnessScopes()

    private companion object {
        const val PEER = "usyntheticzc2001partialdelete01"
        const val TYPED = "synthetic waiting first words, deleted halfway"
        const val BLOCKS = 2
        const val REMOVE_ROW = "removePendingMessage"
        const val SET_KEX_OWED = "setKexOwed"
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
    fun `control - with no delete a block pays the waiting first message once its funds can be spent`() =
        runBlocking {
            val (world, vm, _) = waitingFirstMessage()
            world.plan = "Fundable"
            world.block(vm)
            assertTrue(
                "fixture: a block did not pay the waiting first message (${world.seam.submits.get()} submits)",
                PaymentHarness.eventually(FundsConfirmingChat.SETTLE_MS) { world.seam.submits.get() >= 1 },
            )
        }

    @Test
    fun `control - a delete with no fault leaves no owed mark and pays nothing`() =
        runBlocking {
            val (world, vm, rowId) = waitingFirstMessage()
            vm.hideMessage(rowId)
            assertNull("fixture: the deleted waiting row is still on disk", world.row())
            assertNoPaymentAndNoOrphanMark(world, vm, "a delete with no fault")
        }

    @Test
    fun `a delete whose hidden-list read throws leaves no orphan owed mark for a later block to pay`() =
        runBlocking {
            val (world, vm, rowId) = waitingFirstMessage()
            val faults = StoreFaults()
            vm.overStore(faults)
            faults.failing += GET_HIDDEN
            vm.hideMessage(rowId)
            // One failed read; the store reads again at the blocks (getStringSet does not throw in production).
            faults.failing.clear()
            assertNoPaymentAndNoOrphanMark(world, vm, "the delete's hidden-list read threw")
        }

    @Test
    fun `a process death right after the delete removed the row leaves no orphan owed mark for a later block to pay`() =
        runBlocking {
            val (world, vm, rowId) = waitingFirstMessage()
            val dies = DyingStore()
            vm.overDyingStore(dies)
            dies.dieAfter += REMOVE_ROW
            // The kill: the call never returns in the dying process, so what it throws there goes nowhere.
            runCatching { vm.hideMessage(rowId) }
            assertTrue("fixture: the delete did not reach the row's removal", dies.died)
            assertNull("fixture: the row's removal was not committed", world.row())
            val fresh = world.restart(vm).also(::canHideMessages)
            assertNoPaymentAndNoOrphanMark(world, fresh, "the process died right after the delete removed the row")
        }

    /**
     * The review's state: a first message accepted while its funds confirm (a waiting row) is resumed at a block, its send
     * writes the owed mark, and the process is killed right after that write (before our key, the KEX's paid stamp or any
     * build; nothing paid). In the new process the stored row still reads as waiting for funds, with the mark beside it,
     * and the funds confirm again.
     */
    private suspend fun waitingFirstMessage(): Triple<FundsConfirmingChat, ChatViewModel, String> {
        val world = FundsConfirmingChat(PEER)
        val vm = world.screen().also(::canHideMessages)
        val row = world.acceptWhileConfirming(vm, TYPED)
        assertEquals("fixture: the waiting Pay paid something", 0, world.seam.submits.get())
        val killed = DyingStore().apply { dieAfter += SET_KEX_OWED }
        vm.overDyingStore(killed)
        world.plan = "Fundable"
        world.block(vm)
        assertTrue(
            "fixture: the resumed send did not write the owed mark",
            PaymentHarness.eventually(FundsConfirmingChat.SETTLE_MS) { killed.died },
        )
        assertTrue("fixture: the owed mark is not on disk", PEER in world.chat.kexOwed)
        world.plan = "WaitForFunds"
        val fresh = world.restart(vm).also(::canHideMessages)
        assertTrue("fixture: after the restart the row is not waiting (${world.row()?.status})", world.isWaiting(row.id))
        assertTrue("fixture: after the restart the owed mark is gone", PEER in world.chat.kexOwed)
        assertEquals("fixture: something was paid before the delete", 0, world.seam.submits.get())
        return Triple(world, fresh, row.id)
    }

    private suspend fun assertNoPaymentAndNoOrphanMark(
        world: FundsConfirmingChat,
        vm: ChatViewModel,
        why: String,
    ) {
        world.plan = "Fundable"
        repeat(BLOCKS) {
            world.block(vm)
            world.paymentsSettled()
        }
        assertEquals(
            "a block paid a key exchange for a first message the user deleted ($why; paid: ${world.funds.paid.map { it.second }})",
            0,
            world.seam.submits.get(),
        )
        val rows = world.chat.prefs.getPendingMessages()
        val unsentRowLeft = rows.any { it.peerAddress == PEER && it.isOutgoing }
        assertFalse(
            "an owed-KEX mark was left with no row behind it ($why; writes ${world.chat.kexOwedWrites})",
            PEER in world.chat.kexOwed && !unsentRowLeft,
        )
    }

    /**
     * A store write that commits and then the process dies: every later store call of that process is lost. ZC-2084: a
     * later call ends its coroutine as cancelled (a dead process runs nothing more, and reports nothing), so a job the
     * dead screen still starts (the block's retryPendingTunnelZboots) neither reaches the store nor throws an uncaught
     * error into the next test of this JVM. Writes are lost exactly as before; only the failure is not reported.
     */
    private class DyingStore {
        val dieAfter: MutableSet<String> = ConcurrentHashMap.newKeySet()

        @Volatile var died: Boolean = false
    }

    private fun ChatViewModel.overDyingStore(dies: DyingStore): ChatViewModel {
        val inner = storeOf(this)
        val wrapped =
            Proxy.newProxyInstance(
                ZchatPreferences::class.java.classLoader,
                arrayOf(ZchatPreferences::class.java),
            ) { _, method, args ->
                if (dies.died) throw CancellationException("synthetic process death: ${method.name} never ran")
                val result =
                    try {
                        method.invoke(inner, *(args ?: emptyArray()))
                    } catch (e: InvocationTargetException) {
                        throw e.targetException
                    }
                if (method.name in dies.dieAfter) {
                    dies.died = true
                    throw IllegalStateException("synthetic process death right after ${method.name}")
                }
                result
            } as ZchatPreferences
        PaymentHarness.setField(this, "zchatPreferences", wrapped)
        return this
    }
}
