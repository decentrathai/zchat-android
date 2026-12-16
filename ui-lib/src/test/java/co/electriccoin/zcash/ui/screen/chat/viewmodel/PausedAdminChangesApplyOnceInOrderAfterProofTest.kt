package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.model.MemberStatus
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.A
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.GID
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.M
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.time.Instant

/**
 * ZC-691 (spec draft 4 sections 1 "After", 2.3 "Paused" and "The tail"; section 7 pair 3 test 16) — while a group's
 * admin is not proven, the admin's relay removals and key changes are kept, not applied; once the admin is proven, they
 * are applied as far as the phone has them, once, in order (epoch, then the removal before the key change).
 *
 * The phone is [Src.adminAtAddress] (`UNPROVEN`). Over the relays, sealed by the admin's chat at [A], arrive a removal
 * of M to epoch 2 and a key change to epoch 3 (in the wrong order). Then the user marks A's chat as verified and the
 * real passes run.
 *
 * - before the proof nothing is applied: M is ACTIVE, the epoch is 1, no key at 2 or 3;
 * - after it: M has LEFT, the epoch is 3 with the key change's key, the epoch was written exactly as 2 then 3, and
 *   two more passes change nothing.
 *
 * At `1bde12231` the case fails at "before": the stored key is trusted, so both changes are applied at once.
 * Nothing is paid. All addresses, keys, ids and times are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PausedAdminChangesApplyOnceInOrderAfterProofTest {
    private val sendScopes = SendHarnessScopes()
    private val scheduler = TestCoroutineScheduler()

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher(scheduler))
        AutoSpendVm.resetProcessState()
        AdminCheck.forgetConfirmedPasses()
        NostrChatBridge.unregisterPublisher()
    }

    @After
    fun tearDown() {
        NostrChatBridge.unregisterPublisher()
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
        AdminCheck.forgetConfirmedPasses()
    }

    private fun epochWrites(sp: SourcePhone): List<Any?> =
        sp.p.callLog
            .filter { it.first == "setGroupKeyEpoch" }
            .map { it.second[1] }

    @Test
    fun `the paused removal and key change apply once, in order, after the proof`() =
        runTest {
            val sp = Src.adminAtAddress()
            val seam = HandshakeSeam(A)
            val vm = Src.chatVm(sp, seam)
            val kickKey = AnnounceDriver.newGroupKey()
            val rotatedKey = AnnounceDriver.newGroupKey()
            val removal = Src.kick(sp, sp.p.admin, naming = A, epoch = 2, newKey = kickKey)
            val keyChange = AdminCheck.keyNaming(sp.p, naming = A, newEpoch = 3, newKey = rotatedKey, wrapFor = A)
            val relayTime = Instant.ofEpochMilli(AdminCheck.T + 60_000L)
            val passes = Src.startPasses(vm, backgroundScope)
            try {
                runCurrent()
                AdminCheck.relayDeliver(vm, keyChange, A, "synthetic-zc691-key-3", relayTime.plusSeconds(1))
                AdminCheck.relayDeliver(vm, removal, A, "synthetic-zc691-kick-2", relayTime)
                runCurrent()

                assertEquals("a removal was applied while the admin was not proven", MemberStatus.ACTIVE, sp.base.status(GID, M))
                assertEquals("a key change was applied while the admin was not proven", 1, sp.base.epochs[GID])
                assertNull(sp.p.groupKey(3))

                vm.markE2EVerified(A)
                runCurrent()

                assertEquals("the verified chat at the admin's address did not prove the admin", "p", Src.letter(sp))
                assertEquals("the paused removal was not applied after the proof", MemberStatus.LEFT, sp.base.status(GID, M))
                assertEquals("the paused key change was not applied after the proof", 3, sp.base.epochs[GID])
                assertEquals(rotatedKey, sp.p.groupKey(3))
                assertEquals("the paused changes were not applied once, in order", listOf<Any?>(2, 3), epochWrites(sp))

                sp.p.history.received("synthetic zc691 note", Instant.ofEpochMilli(AdminCheck.T + 300_000L), 41)
                runCurrent()
                assertEquals("a later pass applied a change again", listOf<Any?>(2, 3), epochWrites(sp))
                assertEquals(0, seam.proposalRequests.get())
            } finally {
                passes.cancelAndJoin()
            }
        }
}
