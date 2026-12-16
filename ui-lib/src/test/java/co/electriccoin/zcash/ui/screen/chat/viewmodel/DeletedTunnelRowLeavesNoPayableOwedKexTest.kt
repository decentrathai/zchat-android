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
 * ZC-2172 (register, medium, money; GPT money review part 2, finding 1, confirmed at 2014ea9ec) — a first message to a new
 * contact waits in Tunnel for a secure connection (a `tunnel-wait-` row) with the KEX owed for it on disk (nothing paid). The
 * user deletes it and the hide is not saved. ZC-2156 removes the row from the disk first, and only after the claim lock does
 * the delete withdraw the setup (setAutomaticSetupWithdrawn). When that write is not saved, or the process dies between the
 * two, the owed mark stands with no row: owedKexOnlyForDeletedRows answers false for no rows ("unsent.isEmpty() -> false"),
 * so the next block (retryOwedKeyExchanges, payOwedKex) pays the KEX for the deleted message. The ZC-2160 tombstone does not
 * help once the row is gone.
 *
 * Wanted: after either cut-off, a restart and blocks with funds, no KEX is paid (nothing at all: the user's only message to
 * the contact was deleted and nothing else asked for a key exchange). Control: the same delete with every write saved pays
 * nothing.
 *
 * Real ChatViewModel delete and block tick over [FundsConfirmingChat] (its owed-KEX state from [waitingFirstMessageOwingKex],
 * the waiting row swapped for a Tunnel-wait row of the same contact) with [StoreFaults] and [ProcessDeath]. Every address,
 * key and txid is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DeletedTunnelRowLeavesNoPayableOwedKexTest {
    private val sendScopes = SendHarnessScopes()

    private companion object {
        const val PEER = "usyntheticzc2172tunnelowedkex001"
        const val TYPED = "synthetic zc2172 tunnel words deleted before the connection"
        const val TUNNEL_ROW = "tunnel-wait-synthetic-zc2172"
        const val STORE_SET_SETUP_WITHDRAWN = "setAutomaticSetupWithdrawn"
        const val STORE_REMOVE_PENDING = "removePendingMessage"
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
    fun `control - a saved delete of the tunnel-wait row pays no KEX after the restart`() =
        runBlocking {
            val faults = StoreFaults()
            val (world, vm) = tunnelRowOwingKex(faults)
            vm.hideMessage(TUNNEL_ROW)
            restartAndBlocks(world, vm, faults)
            assertEquals("fixture: a saved delete paid something", 0, world.seam.submits.get())
        }

    @Test
    fun `a tunnel-wait delete whose hide and setup withdraw are not saved pays no KEX after the restart`() =
        runBlocking {
            val faults = StoreFaults()
            val (world, vm) = tunnelRowOwingKex(faults)
            faults.dropped += STORE_HIDE_MESSAGE
            faults.dropped += STORE_SET_SETUP_WITHDRAWN
            vm.hideMessage(TUNNEL_ROW)
            faults.dropped.clear()
            assertFalse("fixture: the unsaved hide reached the disk's hidden list", TUNNEL_ROW in faults.hidden)
            restartAndBlocks(world, vm, faults)
            assertNoKexPaid(world, "the setup-withdrawn write was not saved")
        }

    @Test
    fun `a tunnel-wait delete whose hide is not saved and that dies right after the row's removal pays no KEX`() =
        runBlocking {
            val faults = StoreFaults()
            val (world, vm) = tunnelRowOwingKex(faults)
            val death = ProcessDeath().apply { dieAfter += STORE_REMOVE_PENDING }
            vm.overProcessDeath(death)
            faults.dropped += STORE_HIDE_MESSAGE
            runCatching { vm.hideMessage(TUNNEL_ROW) }
            faults.dropped.clear()
            assertTrue("fixture: the delete did not reach the row's removal", death.died)
            assertFalse("fixture: the unsaved hide reached the disk's hidden list", TUNNEL_ROW in faults.hidden)
            restartAndBlocks(world, vm, faults)
            assertNoKexPaid(world, "the process died between the row's removal and the setup withdraw")
        }

    /**
     * [waitingFirstMessageOwingKex]'s state (the KEX owed for the contact's first message, nothing paid), with the waiting
     * row replaced by a Tunnel row waiting for its secure connection, as the Tunnel send stores it.
     */
    private suspend fun tunnelRowOwingKex(faults: StoreFaults): Pair<FundsConfirmingChat, ChatViewModel> {
        val (world, vm, rowId) = waitingFirstMessageOwingKex(PEER, TYPED, faults)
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
    ) {
        val fresh = world.restart(vm).also(::canHideMessages).overStore(faults)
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
