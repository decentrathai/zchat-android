package co.electriccoin.zcash.ui.screen.chat.viewmodel

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ZC-2113 (Fable money review of fix/2131-money, 17 Nov 2026; money-path rule 2) — a first message to a new contact waits
 * for its funds with the KEX owed for it on disk (ZC-2001's state, nothing paid), and the user deletes it.
 * withdrawKexOwedOnlyFor clears the mark with setKexOwed(peer, false), which returns commit()'s Boolean, and ignores it.
 * When that one commit is not saved (returns false) while the row's removal is, the mark survives with no row behind it;
 * after the restart a block's guard finds no unsent row to judge and pays the KEX alone for a message the user deleted.
 *
 * Wanted: after the restart and two blocks (the funds now spendable) no submit. The expected fix keeps the row on disk
 * hidden when the clear is not saved, so the block guard still has a row to judge; this test asserts only the money.
 * Control: the same delete with the clear saved pays nothing. The store's hidden list survives the restart
 * ([StoreFaults.hidden] stands for the disk). Real ChatViewModel send, delete and block tick over [FundsConfirmingChat];
 * every address, key and txid is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DeleteWhoseOwedKexClearIsNotSavedPaysNoLoneKexTest {
    private val sendScopes = SendHarnessScopes()

    private companion object {
        const val PEER = "usyntheticzc2113clearnotsaved01"
        const val TYPED = "synthetic waiting first words, deleted while the mark's clear is lost"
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
    fun `control - a delete whose owed-KEX clear is saved pays nothing after the restart`() =
        runBlocking {
            val faults = StoreFaults()
            val (world, vm, rowId) = waitingFirstMessageOwingKex(PEER, TYPED, faults)
            vm.hideMessage(rowId)
            assertNull("fixture: the deleted waiting row is still on disk", world.row())
            assertNoPaymentAfterRestart(world, vm, faults, "the clear was saved")
        }

    @Test
    fun `a delete whose owed-KEX clear is not saved pays no lone KEX after the restart`() =
        runBlocking {
            val faults = StoreFaults()
            val (world, vm, rowId) = waitingFirstMessageOwingKex(PEER, TYPED, faults)
            // That one commit fails: setKexOwed(peer, false) reports false and writes nothing; every other write is saved.
            faults.dropped += STORE_SET_KEX_OWED
            vm.hideMessage(rowId)
            faults.dropped.clear()
            assertTrue("fixture: the lost clear did not leave the mark on disk", PEER in world.chat.kexOwed)
            assertNoPaymentAfterRestart(world, vm, faults, "the clear's commit returned false")
        }

    private suspend fun assertNoPaymentAfterRestart(
        world: FundsConfirmingChat,
        vm: ChatViewModel,
        faults: StoreFaults,
        why: String,
    ) {
        val fresh = world.restart(vm).also(::canHideMessages).overStore(faults)
        world.plan = "Fundable"
        repeat(BLOCKS_AFTER_DELETE) {
            world.block(fresh)
            world.paymentsSettled()
        }
        assertEquals(
            "a block paid a key exchange for a first message the user deleted ($why; row on disk: ${world.row() != null}; " +
                "mark on disk: ${PEER in world.chat.kexOwed}; paid: ${world.funds.paid.map { it.second }})",
            0,
            world.seam.submits.get(),
        )
    }
}
