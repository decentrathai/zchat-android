package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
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
 * ZC-2188 (register, medium, money; Fable's review of 2014ea9ec..ee5a60d3d) — ZC-2172 again, with the owed mark's clear
 * lost too: a first message to a new contact waits in Tunnel for a secure connection (a `tunnel-wait-` row) with the KEX
 * owed for it on disk (nothing paid). The user deletes it; the hide is not saved, and the conversation-mode file, which
 * holds both the owed mark (setKexOwed) and the setup withdraw (setAutomaticSetupWithdrawn), commits neither write.
 * withdrawKexOwedOnlyFor answers false (the clear was not saved), yet the ZC-2156 branch removes the row from the disk all
 * the same. After the restart the mark stands with no row behind it (owedKexOnlyForDeletedRows: no rows, false) and no
 * withdrawn setup, so a block pays the KEX for the deleted message. The ZC-2160 tombstone (saved here, in its own file)
 * does not help once the row is gone.
 *
 * Wanted: after the restart and blocks with funds, no KEX is paid. Control: the same delete where only the owed mark's
 * clear is lost (the setup withdraw saved) pays nothing.
 *
 * Real ChatViewModel delete and block tick over [FundsConfirmingChat] (its owed-KEX state from [waitingFirstMessageOwingKex],
 * the waiting row swapped for a Tunnel-wait row of the same contact) with [StoreFaults] and [Tombstones]. Every address, key
 * and txid is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DeletedTunnelRowWhoseOwedClearIsNotSavedPaysNoKexTest {
    private val sendScopes = SendHarnessScopes()

    private companion object {
        const val PEER = "usyntheticzc2188tunnelowedclear01"
        const val TYPED = "synthetic zc2188 tunnel words deleted, mode file not saved"
        const val TUNNEL_ROW = "tunnel-wait-synthetic-zc2188"
        const val STORE_SET_SETUP_WITHDRAWN = "setAutomaticSetupWithdrawn"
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
    fun `a tunnel-wait delete whose hide, owed-mark clear and setup withdraw are all not saved pays no KEX after the restart`() =
        runBlocking {
            val faults = StoreFaults()
            val tombs = Tombstones()
            val (world, vm) = tunnelRowOwingKex(faults, tombs)
            faults.dropped += STORE_HIDE_MESSAGE
            faults.dropped += STORE_SET_KEX_OWED
            faults.dropped += STORE_SET_SETUP_WITHDRAWN
            vm.hideMessage(TUNNEL_ROW)
            faults.dropped.clear()
            assertFalse("fixture: the unsaved hide reached the disk's hidden list", TUNNEL_ROW in faults.hidden)
            assertTrue("fixture: the unsaved clear took the owed mark off the disk", PEER in world.chat.kexOwed)
            assertFalse("fixture: the unsaved setup withdraw reached the disk", world.chat.prefs.isAutomaticSetupWithdrawn(PEER))
            assertTrue("fixture: the delete wrote no tombstone", TUNNEL_ROW in tombs.ids)
            restartAndBlocks(world, vm, faults, tombs)
            assertNoKexPaid(world, "the owed mark's clear and the setup withdraw were both not saved")
        }

    @Test
    fun `control - a tunnel-wait delete whose hide and owed-mark clear are not saved but whose setup withdraw is pays no KEX`() =
        runBlocking {
            val faults = StoreFaults()
            val tombs = Tombstones()
            val (world, vm) = tunnelRowOwingKex(faults, tombs)
            faults.dropped += STORE_HIDE_MESSAGE
            faults.dropped += STORE_SET_KEX_OWED
            vm.hideMessage(TUNNEL_ROW)
            faults.dropped.clear()
            assertTrue("fixture: the unsaved clear took the owed mark off the disk", PEER in world.chat.kexOwed)
            restartAndBlocks(world, vm, faults, tombs)
            assertNoKexPaid(world, "control: only the owed mark's clear was not saved")
        }

    /**
     * [waitingFirstMessageOwingKex]'s state (the KEX owed for the contact's first message, nothing paid), with the waiting
     * row replaced by a Tunnel row waiting for its secure connection, as the Tunnel send stores it.
     */
    private suspend fun tunnelRowOwingKex(
        faults: StoreFaults,
        tombs: Tombstones,
    ): Pair<FundsConfirmingChat, ChatViewModel> {
        val (world, vm, rowId) = waitingFirstMessageOwingKex(PEER, TYPED, faults)
        vm.overTombstones(tombs)
        world.chat.prefs.removePendingMessage(rowId)
        world.chat.prefs.addPendingMessage(
            ZchatPreferences.PendingMessageData(
                id = TUNNEL_ROW,
                text = TYPED,
                timestampMillis = System.currentTimeMillis(),
                peerAddress = PEER,
                status = MessageStatus.SENDING.name,
                submitTracked = true,
            ),
        )
        assertTrue("fixture: the owed mark is not on disk", PEER in world.chat.kexOwed)
        assertTrue(
            "fixture: the Tunnel row is not on disk",
            world.chat.prefs
                .getPendingMessages()
                .any { it.id == TUNNEL_ROW },
        )
        return world to vm
    }

    private suspend fun restartAndBlocks(
        world: FundsConfirmingChat,
        vm: ChatViewModel,
        faults: StoreFaults,
        tombs: Tombstones,
    ) {
        val fresh =
            world
                .restart(vm)
                .also(::canHideMessages)
                .overStore(faults)
                .overTombstones(tombs)
        world.plan = "Fundable"
        repeat(BLOCKS_AFTER_DELETE * 2) {
            world.block(fresh)
            world.paymentsSettled()
        }
    }

    private fun assertNoKexPaid(
        world: FundsConfirmingChat,
        why: String,
    ) {
        assertEquals(
            "after the restart a block paid a key exchange for the Tunnel message the user deleted ($why; owed mark on " +
                "disk: ${PEER in world.chat.kexOwed}; setup withdrawn: ${world.chat.prefs.isAutomaticSetupWithdrawn(PEER)}; " +
                "rows left: ${world.chat.prefs.getPendingMessages().count { it.peerAddress == PEER }}; paid " +
                "${world.funds.paid.size} time(s))",
            0,
            world.seam.submits.get(),
        )
    }
}
