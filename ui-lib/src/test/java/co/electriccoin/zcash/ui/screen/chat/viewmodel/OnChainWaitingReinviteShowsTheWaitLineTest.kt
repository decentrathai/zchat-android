package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.model.ReinviteWaitLine
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.A
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.GID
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
 * ZC-2300 (ZC-691 review, Fable review of 1bde12231..3f891edff; spec draft 4 sections 2.4 "A removed group whose
 * re-invite waits shows one line" and 3 "Inactive group with a waiting re-invite") — a group this phone is no longer
 * in, whose stored admin key is not proven, receives a valid re-invite ON THE CHAIN from the admin's chat: the invite
 * waits (`offerGroupReopen` answers Undecided, CVM:29313-29315) and the group's settings must show the waiting line,
 * in the same process, as they do for a re-invite kept from the relays.
 *
 * The phone is [Src.adminAtAddress] with the group not active (removed at [removedAt]); the chat at [A] is finished
 * and holds the stored key, not verified, with no source. The re-invite from [A] is a mined transaction in the
 * wallet's history; the real passes read it. The line is read through the group screen's
 * `GroupViewModel.groupReinviteWait(groupId)`.
 *
 * - on the chain: the invite is not offered (it waits), and the line is [ReinviteWaitLine.WAITS_FOR_VERIFY];
 * - guard (as GroupAdminCandidateRowsTest's "no kept invite" row): no re-invite at all, no line.
 *
 * At 970f52d41 the on-chain case fails at the line: `GroupAdminCheck.reinviteWaitLine` (GAC:608) shows it only for a
 * kept relay invite (`keptAdminChanges` INVITE), and an on-chain invite is never kept there. Nothing is paid. All
 * addresses, keys, ids and times are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OnChainWaitingReinviteShowsTheWaitLineTest {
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

    private val removedAt = AdminCheck.T + 1_000L
    private val inviteTime: Instant = Instant.ofEpochMilli(AdminCheck.T + 60_000L)

    private fun removedPhone(): SourcePhone =
        Src.adminAtAddress(active = false).also { sp ->
            sp.base.states[GID] = Src.announce(sp).copy(inactiveSince = removedAt)
        }

    private fun reinvite(sp: SourcePhone): String = AnnounceDriver.gi(A, sp.base.sessionWith(A), AnnounceDriver.newGroupKey(), 2, GID)

    @Test
    fun `on the chain - a waiting re-invite of a removed group shows the waiting line`() =
        runTest {
            val sp = removedPhone()
            sp.p.history.received(reinvite(sp), inviteTime, 5)
            val seam = HandshakeSeam(A)
            val vm = Src.chatVm(sp, seam)
            val passes = Src.startPasses(vm, backgroundScope)
            try {
                runCurrent()
                assertNull("fixture: the on-chain re-invite was offered before the admin was proven", sp.base.needsJoin[GID])
                assertNull("fixture: the admin was proven without the verified tap or an answer", Src.rawSource(sp))

                val f = GroupPaidOnceFixture().also { it.scheduler = scheduler }
                val screen = Src.groupVm(sp, f)
                assertEquals(
                    "a waiting on-chain re-invite of a removed group shows no waiting line",
                    ReinviteWaitLine.WAITS_FOR_VERIFY,
                    screen.groupReinviteWait(GID)?.first,
                )
                assertEquals(0, seam.proposalRequests.get())
                assertEquals(0, f.seam.proposalRequests.get())
            } finally {
                passes.cancelAndJoin()
            }
        }

    @Test
    fun `guard - a removed group with no re-invite at all shows no line`() =
        runTest {
            val sp = removedPhone()
            val vm = Src.chatVm(sp, HandshakeSeam(A))
            val passes = Src.startPasses(vm, backgroundScope)
            try {
                runCurrent()
                val f = GroupPaidOnceFixture().also { it.scheduler = scheduler }
                val screen = Src.groupVm(sp, f)
                assertNull("a removed group with no re-invite shows the waiting line", screen.groupReinviteWait(GID))
            } finally {
                passes.cancelAndJoin()
            }
        }
}
