package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.model.MemberStatus
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.A
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.GID
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.M
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.UNPROVEN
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

/**
 * ZC-691 (spec draft 4 sections 0 and 6, row "Restore from the recovery phrase"; Fable audit 3 finding 7; section 7
 * pair 2 test 14) — after a restore from the recovery phrase every restored contact key carries the pre-update mark
 * (CVM:14663), so every group asks until its admin's chat is verified, and the admin's on-chain changes wait until then.
 *
 * The restored phone holds a group that had been joined on 2.13 (its used invite id, `self_join_n` 0) and the chat at
 * its creator address [A], which holds the stored key and carries the restore's pre-update mark.
 *
 * - before: after a pass no source, the group reads `UNPROVEN`, and the admin's on-chain removal changes nothing;
 * - the user marks A's chat as verified (the tap removes the mark and sets the flag): the next pass writes `p`, the
 *   group reads OK, and the removal, read again, applies.
 *
 * At `1bde12231` the case fails at the first state: the restored key is trusted by itself. Nothing is paid.
 * All addresses, keys, ids and times are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RestoredGroupsAskUntilVerifiedTest {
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

    @Test
    fun `a restored group asks until its admin's chat is verified`() =
        runTest {
            val sp = Src.adminAtAddress()
            Src.joinedOn213(sp)
            sp.legacyMarks[A] = "synthetic-restored-key-mark"
            val seam = HandshakeSeam(A)
            val vm = Src.chatVm(sp, seam)
            val removal = Src.kick(sp, sp.p.admin, naming = A)
            val passes = Src.startPasses(vm, backgroundScope)
            try {
                runCurrent()
                assertNull("a restored group got a source before its admin's chat was verified", Src.rawSource(sp))
                assertEquals("a restored group does not ask", UNPROVEN, Src.state(vm))
                Src.onChain(vm, removal)
                assertEquals(
                    "a restored group applied the admin's removal before the chat was verified",
                    MemberStatus.ACTIVE,
                    sp.base.status(GID, M),
                )

                vm.markE2EVerified(A)
                runCurrent()

                assertNull("fixture: the tap did not remove the restore's mark", sp.legacyMarks[A])
                assertEquals("the verified chat did not prove the restored group's admin", "p", Src.letter(sp))
                assertEquals(Src.OK, Src.state(vm))
                Src.onChain(vm, removal, n = 7)
                assertEquals("the removal read again after the proof was not applied", MemberStatus.LEFT, sp.base.status(GID, M))
                assertEquals(0, seam.proposalRequests.get())
            } finally {
                passes.cancelAndJoin()
            }
        }
}
