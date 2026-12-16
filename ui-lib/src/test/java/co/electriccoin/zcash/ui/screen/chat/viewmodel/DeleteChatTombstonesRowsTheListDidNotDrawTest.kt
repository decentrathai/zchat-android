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
 * ZC-2171 (register, low, coverage; Fable's review of 2014ea9ec, ZC-2160) — ZC-2160's tests delete one row (hideMessage);
 * Delete chat (hideChat) tombstones too, both the rows the chat list draws and the stored unsent rows it did not (ZC-1365:
 * the list may have loaded before the chat screen wrote the row). Pinned here for a stored waiting first message the screen
 * never drew: Delete chat writes its tombstone, and with the chat's hide not saved and the stopped-row rewrite throwing,
 * nothing is paid after a restart and blocks.
 *
 * Real ChatViewModel send, Delete chat and block tick over [FundsConfirmingChat] with [StoreFaults]; tombstones on their own
 * disk ([Tombstones]). Every address, key and txid is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DeleteChatTombstonesRowsTheListDidNotDrawTest {
    private val sendScopes = SendHarnessScopes()

    private companion object {
        const val PEER = "usyntheticzc2171deletechat00001"
        const val TYPED = "synthetic zc2171 waiting words of a deleted chat"
        const val STORE_HIDE_MESSAGES = "hideMessages"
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
    fun `Delete chat tombstones a stored unsent row the list did not draw, and pays nothing after a restart`() =
        runBlocking {
            val faults = StoreFaults()
            val tombs = Tombstones()
            val (world, vm, rowId) = waitingFirstMessageOwingKex(PEER, TYPED, faults)
            vm.overTombstones(tombs)
            assertFalse(
                "fixture: the screen's chat list draws the row (the case pinned is a stored row the list did not draw)",
                chatListDraws(vm, rowId),
            )
            faults.dropped += STORE_HIDE_MESSAGES
            faults.failing += STORE_COMMIT_PENDING
            runCatching { vm.hideChat(PEER) }
            faults.dropped.clear()
            faults.failing.clear()
            assertFalse("fixture: the unsaved chat hide reached the disk's hidden list", rowId in faults.hidden)
            assertTrue("Delete chat wrote no tombstone for a stored unsent row the chat list did not draw", rowId in tombs.ids)
            val fresh =
                world
                    .restart(vm)
                    .also(::canHideMessages)
                    .overStore(faults)
                    .overTombstones(tombs)
            world.plan = "Fundable"
            repeat(BLOCKS_AFTER_DELETE) {
                world.block(fresh)
                world.paymentsSettled()
            }
            assertEquals(
                "a block paid for a row of a chat the user deleted (row on disk: ${world.row()?.status})",
                0,
                world.seam.submits.get(),
            )
        }

    /** Whether [vm]'s chat list (its Success state) draws [rowId]; a bare screen has no list. */
    private fun chatListDraws(
        vm: ChatViewModel,
        rowId: String,
    ): Boolean {
        val state =
            ChatViewModel::class.java
                .getDeclaredField("_chatListState")
                .apply { isAccessible = true }
                .get(vm)
                ?.let { (it as kotlinx.coroutines.flow.StateFlow<*>).value }
        return state.toString().contains(rowId)
    }
}
