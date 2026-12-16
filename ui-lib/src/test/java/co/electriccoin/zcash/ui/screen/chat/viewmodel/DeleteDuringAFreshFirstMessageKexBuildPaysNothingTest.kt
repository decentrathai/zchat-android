package co.electriccoin.zcash.ui.screen.chat.viewmodel

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ZC-1987 (found 17 Nov 2026 by code reading in the ZC-1975 lane; register medium; money-path rule 2) — a FRESH first
 * message to a new contact (no existingPendingId: typed, asked, Pay) builds its own key exchange first. The user deletes the
 * message while that build runs. Delete (hideMessage -> cancelKexOwedOnlyFor) returns early for the SENDING row, and the
 * send's re-read (resumedRowDeleted) answers only for a resumed or queued row (existingPendingId != null), so the build
 * returns, the KEX is submitted and the message after it too.
 *
 * Wanted: after the delete nothing is paid (neither the KEX nor the message), now or at later blocks, and no owed-KEX mark
 * is left for the deleted message. Control: the same held build with no delete pays the KEX and the message. Real
 * ChatViewModel send, delete and block tick over [FundsConfirmingChat]; every address, key and txid is synthetic. Not
 * pinned here: the same delete while the fresh send's KEX waits for a block after a transient "funds confirming" failure
 * (the fixture has no synchronizer height to wait on).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DeleteDuringAFreshFirstMessageKexBuildPaysNothingTest {
    private val sendScopes = SendHarnessScopes()

    private companion object {
        const val PEER = "usyntheticzc1987freshkexbuild01"
        const val TYPED = "synthetic fresh first words deleted while the key exchange builds"
        const val BLOCKS = 2

        /** The key exchange and the message. */
        const val BOTH_LEGS = 2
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
    fun `control - with no delete the fresh send's held key exchange build pays the key exchange and the message`() =
        runBlocking {
            val (world, vm) = freshSendHeldInItsKexBuild()
            try {
                world.funds.firstBuildGate.complete(Unit)
                assertTrue(
                    "fixture: the fresh first message did not pay its key exchange and message " +
                        "(${world.seam.submits.get()} submits, ${HandshakeHarness.sendMessageState(vm)})",
                    PaymentHarness.eventually(FundsConfirmingChat.SETTLE_MS) { world.seam.submits.get() >= BOTH_LEGS },
                )
            } finally {
                world.funds.firstBuildGate.complete(Unit)
            }
        }

    @Test
    fun `a fresh first message deleted while its key exchange is built pays neither the key exchange nor the message`() =
        runBlocking {
            val (world, vm) = freshSendHeldInItsKexBuild()
            try {
                vm.hideMessage(world.row()!!.id)
                world.funds.firstBuildGate.complete(Unit)
                world.paymentsSettled()
                assertEquals(
                    "a fresh first message the user deleted while its key exchange was built was still paid " +
                        "(paid: ${world.funds.paid.map { it.second }})",
                    0,
                    world.seam.submits.get(),
                )
                repeat(BLOCKS) {
                    world.block(vm)
                    world.paymentsSettled()
                }
                assertEquals("a later block paid for the deleted fresh first message", 0, world.seam.submits.get())
                assertFalse(
                    "an owed-KEX mark was left for the deleted fresh first message (writes ${world.chat.kexOwedWrites})",
                    PEER in world.chat.kexOwed,
                )
            } finally {
                world.funds.firstBuildGate.complete(Unit)
            }
        }

    /**
     * A fresh first message with the plan Fundable: typed, asked its price, Pay. Its send parks in the first proposal build,
     * its own key exchange's, with nothing paid yet.
     */
    private suspend fun freshSendHeldInItsKexBuild(): Pair<FundsConfirmingChat, ChatViewModel> {
        val world = FundsConfirmingChat(PEER).apply { plan = "Fundable" }
        world.funds.parkFirstBuild = true
        val vm = world.screen().also(::canHideMessages)
        world.chat.typeAndSend(vm, TYPED)
        world.question(vm)
        vm.confirmPaidAction()
        withTimeout(HandshakeHarness.TIMEOUT_MS) { world.funds.firstBuildEntered.await() }
        val row = world.row()
        assertNotNull("fixture: the fresh first message has no row while its key exchange builds", row)
        assertTrue("fixture: the parked build is not the fresh row's send", LiveSenders.isLive(row!!.id))
        assertTrue("fixture: the parked build is not the key exchange (no owed mark)", PEER in world.chat.kexOwed)
        assertEquals("fixture: something was paid before the build answered", 0, world.seam.submits.get())
        return world to vm
    }
}
