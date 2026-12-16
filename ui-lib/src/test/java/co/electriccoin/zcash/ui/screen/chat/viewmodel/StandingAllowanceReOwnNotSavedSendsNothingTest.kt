package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.viewmodel.OwnedCoveredLegChat.kinds
import co.electriccoin.zcash.ui.screen.chat.viewmodel.OwnedCoveredLegChat.overHook
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * ZC-2232 (medium; GPT cross-family review of the ZC-2216 Rev 2 fix, confirmed against 8f4350183) — a first message whose
 * send must re-own a ZBOOT allowance that already stands is not sent when that re-own is not saved.
 *
 * At 8f4350183 `takeUnsentZbootQuote` keeps a standing allowance and writes `setZbootQuotedRow(peer, ownerRow)`; when that
 * returns false it only logs and returns true, so the message is sent (and its KEX paid) while the allowance stays
 * ownerless, against its own KDoc: "false only when the allowance had to be written and the store did not save it: the
 * message is then not sent and nothing is paid". Wanted: the failed re-own returns false; nothing is paid and the row
 * stays on disk, unsubmitted.
 *
 * The fixture: an in-chat first message accepted while its funds confirm (it waits as a row); meanwhile an ownerless
 * allowance of the same account stands (as a 2.13.0 build or another screen leaves it); the funds confirm and the
 * waiting row is sent (CoveredSetupNamesItsOwnerRowTest 2b's path, takeUnsentZbootQuote with the row's id).
 * A throwing re-own is kept beside it as a guard of the same rule.
 *
 * Real ChatViewModel over [OneDecisionWorld]; everything is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StandingAllowanceReOwnNotSavedSendsNothingTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() {
        LiveSenders.resetForTest()
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        FirstMessagePlanChat.resetOwedKexState()
        OwnedCoveredLegChat.forgetProcessZbootMemory()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
        FirstMessagePlanChat.resetOwedKexState()
        OwnedCoveredLegChat.forgetProcessZbootMemory()
        LiveSenders.resetForTest()
    }

    @Test
    fun `a standing allowance whose new owner row is not saved sends no message and pays nothing`() =
        runBlocking { reOwnFailsSendsNothing(throws = false, peerSeed = PEER_SEED) }

    @Test
    fun `guard - a standing allowance whose new owner row write throws sends no message and pays nothing`() =
        runBlocking { reOwnFailsSendsNothing(throws = true, peerSeed = PEER_SEED + 1) }

    private suspend fun reOwnFailsSendsNothing(
        throws: Boolean,
        peerSeed: Int,
    ) {
        val world = OneDecisionWorld(peer = SyntheticUnifiedAddress.mainnet(seed = peerSeed))
        world.memory.answers["getQuotedChatSetupPeers"] = setOf(world.peer)
        val vm = world.chatScreen()
        val row = world.funds.acceptWhileConfirming(vm, OneDecisionWorld.FIRST_WORDS)
        assertEquals("fixture: something was paid while the funds confirmed", 0, world.submits())
        // An ownerless allowance of this account stands.
        val x = OwnedCoveredLegChat.selectedKey(world)
        assertTrue("fixture: the allowance's account was not stored", world.store.setZbootQuotedAccount(world.peer, x))
        assertTrue("fixture: the allowance was not stored", world.store.setZbootQuoted(world.peer, true))
        val reOwns = AtomicInteger()
        vm.overHook { name, args, _ ->
            if (name == "setZbootQuotedRow" && args.firstOrNull() == world.peer && args.getOrNull(1) == row.id) {
                reOwns.incrementAndGet()
                if (throws) throw IllegalStateException("synthetic store failure: setZbootQuotedRow")
            }
        }
        if (!throws) world.memory.answers["setZbootQuotedRow"] = false
        world.fundsConfirmed()
        repeat(BLOCKS) {
            world.funds.block(vm)
            world.funds.paymentsSettled()
        }
        val onDisk = world.funds.row()
        val state =
            "re-own write ${if (throws) "throws" else "not saved"}, tried ${reOwns.get()} times; paid: ${kinds(world)}; " +
                "the row: ${onDisk?.let { "status ${it.status}, submit started ${it.submitStartedAtMillis != null}" } ?: "gone"}"
        assertTrue("fixture: the send never tried to re-own the standing allowance ($state)", reOwns.get() > 0)
        assertEquals("the message was sent though the standing allowance's new owner row was not saved ($state)", 0, world.submits())
        assertNotNull("the row of a message not sent left the disk ($state)", onDisk)
        assertTrue(
            "the row of a message not sent started a submit ($state)",
            onDisk!!.submitStartedAtMillis == null && onDisk.submittedTxIds.isEmpty(),
        )
    }

    private companion object {
        const val PEER_SEED = 22_320
        const val BLOCKS = 2
    }
}
