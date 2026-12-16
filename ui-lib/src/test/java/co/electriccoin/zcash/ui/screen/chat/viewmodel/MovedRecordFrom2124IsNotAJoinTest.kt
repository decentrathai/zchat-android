package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.model.GroupAdminCheck
import co.electriccoin.zcash.ui.screen.chat.model.GroupInfo
import co.electriccoin.zcash.ui.screen.chat.model.MemberStatus
import co.electriccoin.zcash.ui.screen.chat.model.ZMSGGroupProtocol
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
import java.time.Instant

/**
 * ZC-691 (spec draft 4 sections 0, 2.2 writers 2 and 6; skill compat-2124 rules 1 and 3; section 7 pair 2 test 10) — a
 * group record that 2.12.4 wrote, moved in place by the first start's one look, is not a join: 2.12.4 kept no used
 * invite ids, so the `j` rule never matches it. It asks once, unless its admin's chat was already marked as verified.
 *
 * The frozen 2.12.4 record ([Frozen2124Record], `serializeGroupInfo@v2.12.4:681-692`: no `creator_pub`) is moved by
 * [GroupAdminCheck.firstLook] with the key of the finished chat at its creator address [A]; 2.12.4 left no announce
 * state.
 *
 * - (a) the chat at [A] is not verified: after a pass no source, the group reads `UNPROVEN`, the admin's removal
 *   changes nothing;
 * - (b) the chat at [A] was marked as verified on 2.12.4: the first pass writes `p` and the removal applies.
 *
 * At `1bde12231` (a) and (b) fail: the moved key is trusted by itself (state OK, the removal applied in (a)), and
 * nothing writes a source in (b). Nothing is paid. All addresses, keys, ids and times are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MovedRecordFrom2124IsNotAJoinTest {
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

    /** A phone whose group is the frozen 2.12.4 record moved by the look (the chat at [A] holds the admin's key). */
    private fun movedPhone(): SourcePhone {
        val sp = Src.adminAtAddress()
        val record2124 =
            Frozen2124Record.serializeGroupInfo(
                GroupInfo(
                    groupId = GID,
                    name = AdminCheck.GROUP_NAME,
                    creatorAddress = A,
                    createdAt = Instant.ofEpochMilli(AdminCheck.T),
                    isActive = true,
                ),
            )
        val moved = GroupAdminCheck.firstLook(sp.prefs, ZMSGGroupProtocol.deserializeGroupInfo(record2124)!!)
        assertEquals("fixture: the look did not take the key of the chat at A", sp.p.admin.publicKey, moved.creatorPublicKey)
        sp.infos[GID] = ZMSGGroupProtocol.serializeGroupInfo(moved)
        sp.base.states.remove(GID)
        return sp
    }

    @Test
    fun `a - a moved 2_12_4 record is not a join and asks`() =
        runTest {
            val sp = movedPhone()
            val seam = HandshakeSeam(A)
            val vm = Src.chatVm(sp, seam)
            val passes = Src.startPasses(vm, backgroundScope)
            try {
                runCurrent()
                assertNull("a record moved from 2.12.4 got a source", Src.rawSource(sp))
                assertEquals("a record moved from 2.12.4 does not ask", UNPROVEN, Src.state(vm))
                Src.onChain(vm, Src.kick(sp, sp.p.admin, naming = A))
                assertEquals("a removal was applied before the admin was proven", MemberStatus.ACTIVE, sp.base.status(GID, M))
                assertEquals(0, seam.proposalRequests.get())
            } finally {
                passes.cancelAndJoin()
            }
        }

    @Test
    fun `b - a moved record whose admin's chat was verified on 2_12_4 is proven by the first pass`() =
        runTest {
            val sp = movedPhone()
            sp.p.verified += A
            val vm = Src.chatVm(sp)
            val passes = Src.startPasses(vm, backgroundScope)
            try {
                runCurrent()
                assertEquals("a moved record whose admin's chat was verified was not proven", "p", Src.letter(sp))
                Src.onChain(vm, Src.kick(sp, sp.p.admin, naming = A))
                assertEquals(MemberStatus.LEFT, sp.base.status(GID, M))
            } finally {
                passes.cancelAndJoin()
            }
        }
}
