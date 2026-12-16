package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.model.AutomaticSetupKind
import co.electriccoin.zcash.ui.screen.chat.model.HandshakePaidRecord
import co.electriccoin.zcash.ui.screen.chat.model.QuotedChatSetup
import co.electriccoin.zcash.ui.screen.chat.viewmodel.OwnedCoveredLegChat.KEX
import co.electriccoin.zcash.ui.screen.chat.viewmodel.OwnedCoveredLegChat.LEG
import co.electriccoin.zcash.ui.screen.chat.viewmodel.OwnedCoveredLegChat.OTHER_LEG
import co.electriccoin.zcash.ui.screen.chat.viewmodel.OwnedCoveredLegChat.OWNER_ROW
import co.electriccoin.zcash.ui.screen.chat.viewmodel.OwnedCoveredLegChat.calledFrom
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ZC-2233 (high; GPT cross-family review of the ZC-2216 Rev 2 fix, confirmed against 8f4350183) — the covered KEX is paid
 * only while the leg captured for the payment is still the record's KEX leg when the leg is used up.
 *
 * At 8f4350183 the HandshakeMarkerGuard `stamp` of `sendKexOnce` sets
 * `legUsed = storeQuotedChatSetup(peer, quotedChatSetup(peer)?.copy(kex = null))`. When the record has gone since
 * `payment.coveredKexLeg` was captured (removed, or refused because its owner row was deleted), storing null succeeds,
 * legUsed is true and the KEX is paid on a leg that no longer stands; when the record now holds another KEX leg, that
 * leg is used up and the KEX is paid at the captured one. Wanted (money-path rules 1 and 2): the stamp refuses, nothing is
 * paid, no paid record is stamped, and a record that changed is left as it is.
 *
 * The owner row's delete is its tombstone ([Tombstones]): the fixture store's hideMessage saves nothing.
 * The change lands at the stamp itself: the first record read inside sendKexOnce's guard lambdas (the stamp; the
 * alreadyDelivered lambda reads no record, and unstamp runs only after it) first changes the store. The guard in
 * [CoveredSetupWithAnUnresolvedOwnerPaysNothingTest] shows the same chat pays the covered KEX once when nothing changes.
 *
 * Real ChatViewModel over [OneDecisionWorld] ([OwnedCoveredLegChat]); everything is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CoveredKexLegGoneAtTheStampPaysNothingTest {
    private val sendScopes = SendHarnessScopes()

    private enum class Change { RECORD_REMOVED, OWNER_ROW_DELETED, OTHER_KEX_LEG }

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
    fun `a covered KEX whose record was removed before its stamp pays nothing`() =
        runBlocking { goneAtTheStampPaysNothing(Change.RECORD_REMOVED, PEER_SEED) }

    @Test
    fun `a covered KEX whose owner row was deleted before its stamp pays nothing`() =
        runBlocking { goneAtTheStampPaysNothing(Change.OWNER_ROW_DELETED, PEER_SEED + 1) }

    @Test
    fun `a covered KEX whose record holds another KEX leg at its stamp pays nothing and leaves that leg`() =
        runBlocking { goneAtTheStampPaysNothing(Change.OTHER_KEX_LEG, PEER_SEED + 2) }

    private suspend fun goneAtTheStampPaysNothing(
        change: Change,
        peerSeed: Int,
    ) {
        val (world, vm) = OwnedCoveredLegChat.world(peerSeed)
        OwnedCoveredLegChat.ownerRowOnDisk(world, OwnedCoveredLegChat.selectedKey(world))
        val other = QuotedChatSetup(kex = OTHER_LEG, ownerRow = OWNER_ROW).encode()
        val changed = AtomicBoolean(false)
        // The delete is kept as a Delete keeps it: the row's ZC-2160 tombstone (this fixture's hideMessage saves nothing).
        val tombs = Tombstones()
        vm.overTombstones(tombs)
        val deletedReads = AtomicBoolean(false)
        vm.overHook { name, args, inner ->
            if (name == "getQuotedChatSetup" &&
                args.firstOrNull() == world.peer &&
                calledFrom("sendKexOnce\$lambda") &&
                changed.compareAndSet(false, true)
            ) {
                when (change) {
                    Change.RECORD_REMOVED -> inner.setQuotedChatSetup(world.peer, null)
                    Change.OWNER_ROW_DELETED -> {
                        tombs.ids += OWNER_ROW
                        deletedReads.set(
                            OWNER_ROW in inner.getDeletedPendingRowIds() || OWNER_ROW in inner.getHiddenMessageIds(),
                        )
                    }
                    Change.OTHER_KEX_LEG -> inner.setQuotedChatSetup(world.peer, other)
                }
            }
        }
        OwnedCoveredLegChat.openChat(world, vm)
        val paid = kinds(world)
        val record = world.store.getHandshakePaidRecord(HandshakePaidRecord.slot(AutomaticSetupKind.KEX, world.peer))
        val legs = world.store.getQuotedChatSetup(world.peer)
        val state = "$change; paid: $paid; paid record stamped: ${record != null}; legs on disk: $legs; leg captured: $LEG"
        assertTrue("fixture: the covered KEX never reached its stamp ($state)", changed.get())
        if (change == Change.OWNER_ROW_DELETED) {
            assertTrue("fixture: the owner row does not read as deleted after its delete ($state)", deletedReads.get())
        }
        assertEquals("the covered KEX was paid on a leg that no longer stood at its stamp ($state)", 0, paid.count { it == KEX })
        assertEquals("something was paid on a covered leg that no longer stood ($state)", 0, world.submits())
        assertNull("a paid record was stamped for a covered KEX whose leg no longer stood ($state)", record)
        if (change == Change.OTHER_KEX_LEG) {
            assertEquals("the stamp used up a KEX leg other than the one the payment was for ($state)", other, legs)
        }
    }

    private companion object {
        const val PEER_SEED = 22_330
    }
}
