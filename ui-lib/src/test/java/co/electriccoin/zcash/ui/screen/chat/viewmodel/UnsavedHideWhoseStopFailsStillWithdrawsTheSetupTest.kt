package co.electriccoin.zcash.ui.screen.chat.viewmodel

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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

/**
 * ZC-2157 (register, medium, money; Fable review of 49c07eaec) — a double fault in the ZC-2150 unsaved-hide fallback. The
 * user deletes a first message that waits for its funds and owes its KEX; the hide is not saved, so the delete keeps the
 * row on disk as a stopped FAILED row (commitPendingMessage) and withdraws the automatic setup after the lock. When that
 * FAILED rewrite throws as well, the exception leaves the lock and the catch at the end of cancelKexOwedOnlyForDeletedRow
 * takes it: withdrawAutomaticSetup is never tried, and the row stays waiting, priced and not hidden. After a restart a
 * block's resume (resumeFundsWaitRows) pays the message the user deleted.
 *
 * Wanted: the setup-withdrawn mark is written also when the stopped-row rewrite throws, and no payment of any kind follows
 * the restart and two blocks. Real ChatViewModel send, delete and block tick over [FundsConfirmingChat], with
 * [StoreFaults] standing for the disk's hidden list and failing the one rewrite. Every address, key and txid is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class UnsavedHideWhoseStopFailsStillWithdrawsTheSetupTest {
    private val sendScopes = SendHarnessScopes()

    private companion object {
        const val PEER = "usyntheticzc2157doublefault0001"
        const val TYPED = "synthetic waiting first words, deleted while the hide and the stop both fail"
        const val STORE_COMMIT_PENDING = "commitPendingMessage"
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
    fun `a delete whose hide is not saved and whose stopped-row rewrite throws still withdraws the setup`() =
        runBlocking {
            val faults = StoreFaults()
            val (world, vm, rowId) = waitingFirstMessageOwingKex(PEER, TYPED, faults)
            deleteWithBothFaults(faults, vm, rowId)
            assertTrue(
                "a delete whose hide was not saved and whose FAILED rewrite threw left the automatic setup standing (no " +
                    "setup-withdrawn mark; row on disk: ${world.row()?.status}): a block can pay the owed KEX",
                world.chat.prefs.isAutomaticSetupWithdrawn(PEER),
            )
        }

    @Test
    fun `a delete whose hide is not saved and whose stopped-row rewrite throws pays nothing after the restart`() =
        runBlocking {
            val faults = StoreFaults()
            val (world, vm, rowId) = waitingFirstMessageOwingKex(PEER, TYPED, faults)
            deleteWithBothFaults(faults, vm, rowId)
            val fresh = world.restart(vm).also(::canHideMessages).overStore(faults)
            world.plan = "Fundable"
            repeat(BLOCKS_AFTER_DELETE) {
                world.block(fresh)
                world.paymentsSettled()
            }
            assertEquals(
                "a block paid for a first message the user deleted while its hide was not saved and its stop threw (row " +
                    "on disk: ${world.row()?.status}; mark on disk: ${PEER in world.chat.kexOwed}; setup withdrawn: " +
                    "${world.chat.prefs.isAutomaticSetupWithdrawn(PEER)}; paid: ${world.funds.paid.map { it.second }})",
                0,
                world.seam.submits.get(),
            )
        }

    private fun deleteWithBothFaults(
        faults: StoreFaults,
        vm: ChatViewModel,
        rowId: String,
    ) {
        // The hide does not reach the disk (hideMessage reports false), and the fallback's FAILED rewrite throws.
        faults.dropped += STORE_HIDE_MESSAGE
        faults.failing += STORE_COMMIT_PENDING
        vm.hideMessage(rowId)
        faults.dropped.clear()
        faults.failing.clear()
        assertFalse("fixture: the unsaved hide reached the disk's hidden list", rowId in faults.hidden)
    }
}
