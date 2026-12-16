package co.electriccoin.zcash.ui.screen.chat.viewmodel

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

/**
 * ZC-2187 (register, high, money; Fable's review of 2014ea9ec..ee5a60d3d) — a New Chat first message in Tunnel, accepted
 * while its funds confirm, waits as a `pending_` row with its accepted price (ZchatComposeVM.saveWaitingFirstMessage). The
 * user deletes it: the ZC-2160 tombstone is written first and the process dies right after it, so neither the hide, the
 * row's removal nor the setup withdraw (setAutomaticSetupWithdrawn) is saved. After the restart a block ends the
 * tombstoned waiting row (ZC-2170, endTombstonedWaitingRow): FAILED, no accepted price, so firstMessageOwnsKex no longer
 * holds the contact's KEX back. Opening the chat (ensureNostrBootstrapSent) then pays a KEX, and the contact's answer a
 * ZBOOT, for a message the user deleted.
 *
 * Wanted: after the restart, blocks with funds, a chat open, the contact's answer and another open, nothing is paid. Controls:
 * the same delete with every write saved, and a death right after the setup withdraw was saved, pay nothing.
 *
 * Real ZchatComposeVM and ChatViewModel over [OneDecisionWorld], with the tombstones on a disk of their own ([Tombstones]) and
 * [ProcessDeath]. Every address, key and txid is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TombstonedTunnelRowEndedAfterADeathPaysNoSetupTest {
    private val sendScopes = SendHarnessScopes()

    private companion object {
        const val STORE_MARK_ROW_DELETED = "markPendingRowDeleted"
        const val STORE_SET_SETUP_WITHDRAWN = "setAutomaticSetupWithdrawn"
        const val BLOCKS = 2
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
    fun `a tunnel first message deleted while waiting for funds, dying right after its tombstone, pays no setup`() =
        runBlocking {
            val (world, rowId) = waitingTunnelFirstMessage()
            val tombs = Tombstones()
            val vm = world.chatScreen().overTombstones(tombs)
            val death = ProcessDeath().apply { dieAfter += STORE_MARK_ROW_DELETED }
            vm.overProcessDeath(death)
            runCatching { vm.hideMessage(rowId) }
            assertTrue("fixture: the delete did not reach its tombstone", death.died)
            assertTrue("fixture: the tombstone was not written", rowId in tombs.ids)
            assertTrue("fixture: the row is not on disk waiting after the death", world.funds.isWaiting(rowId))
            assertFalse("fixture: the setup withdraw was saved", world.store.isAutomaticSetupWithdrawn(world.peer))
            val fresh = coldStart(world, vm, tombs)
            assertNothingPays(world, fresh, "the process died right after the tombstone, before the setup withdraw")
        }

    @Test
    fun `control - the same tunnel delete with every write saved pays no setup after a restart`() =
        runBlocking {
            val (world, rowId) = waitingTunnelFirstMessage()
            val tombs = Tombstones()
            val vm = world.chatScreen().overTombstones(tombs)
            vm.hideMessage(rowId)
            assertTrue("fixture: the saved delete did not withdraw the setup", world.store.isAutomaticSetupWithdrawn(world.peer))
            val fresh = coldStart(world, vm, tombs)
            assertNothingPays(world, fresh, "control: every write of the delete was saved")
        }

    @Test
    fun `control - a tunnel delete dying right after its setup withdraw was saved pays no setup`() =
        runBlocking {
            val (world, rowId) = waitingTunnelFirstMessage()
            val tombs = Tombstones()
            val vm = world.chatScreen().overTombstones(tombs)
            val death = ProcessDeath().apply { dieAfter += STORE_SET_SETUP_WITHDRAWN }
            vm.overProcessDeath(death)
            runCatching { vm.hideMessage(rowId) }
            assertTrue("fixture: the delete did not reach its setup withdraw", death.died)
            assertTrue("fixture: the setup withdraw was not saved", world.store.isAutomaticSetupWithdrawn(world.peer))
            val fresh = coldStart(world, vm, tombs)
            assertNothingPays(world, fresh, "control: the process died right after the setup withdraw was saved")
        }

    /** New Chat in Tunnel, Pay while the funds confirm: a `pending_` row with its accepted price, nothing paid. */
    private suspend fun waitingTunnelFirstMessage(): Pair<OneDecisionWorld, String> {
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
        assertTrue("fixture: the row is not waiting", world.funds.isWaiting(row.id))
        assertEquals("fixture: Pay paid while the funds confirm", 0, world.submits())
        return world to row.id
    }

    private suspend fun coldStart(
        world: OneDecisionWorld,
        vm: ChatViewModel,
        tombs: Tombstones,
    ): ChatViewModel {
        val after = world.funds.restart(vm)
        PaymentHarness.setField(after, "zchatPreferences", world.store)
        PaymentHarness.setField(after, "accountDataSource", world.accounts)
        canHideMessages(after)
        return after.overTombstones(tombs)
    }

    private suspend fun assertNothingPays(
        world: OneDecisionWorld,
        vm: ChatViewModel,
        why: String,
    ) {
        world.fundsConfirmed()
        repeat(BLOCKS) {
            world.funds.block(vm)
            world.funds.paymentsSettled()
        }
        assertEquals("a block paid for the Tunnel first message the user deleted ($why)", 0, world.submits())
        world.openChat(vm)
        world.funds.paymentsSettled()
        assertEquals(
            "opening the chat paid a key exchange for the Tunnel first message the user deleted ($why; row on disk: " +
                "${world.funds.row()?.let { "${it.status}, pending ${it.isPending}, price kept ${it.acceptedPriceZatoshi != null}" }}; " +
                "setup withdrawn: ${world.store.isAutomaticSetupWithdrawn(world.peer)}; paid ${world.wallet.paid.size} time(s))",
            0,
            world.submits(),
        )
        world.contactAnswered()
        world.funds.block(vm)
        world.openChat(vm)
        world.funds.paymentsSettled()
        assertEquals("the contact's answer paid a setup for the Tunnel first message the user deleted ($why)", 0, world.submits())
    }
}
