package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.model.MemberStatus
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.A
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.GID
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.M
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.UNPROVEN
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.Z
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
 * ZC-691 (spec draft 4 sections 0 and 2.1; section 7 pair 1 test 2) — someone who planted a key while the phone ran
 * 2.12.4 and sent their own invitation first passes the phone's record of the creating invitation. For a group that
 * came from 2.12.4 that record only names whom to confirm: it never proves the admin.
 *
 * - (a) the stored key is the planter's ([Z]), and the creating invitation in the wallet's history is Z's own (its
 *   `k2` unwraps under the session with Z): after a history pass the group reads `UNPROVEN`, no source is written,
 *   and Z's removal changes nothing;
 * - (b) the card names Z's chat as the chat to check (source `INVITATION`): the record names whom to confirm;
 * - (c) the same with Z's key planted at the creator address [A] itself (the chat at A holds it, not verified) and
 *   the invitation sent from A's chat: still `UNPROVEN` after a pass, no source, the removal changes nothing.
 *
 * At `1bde12231` all three fail: the stored key is trusted (state `OK`), the removal is applied, and the card loads
 * no candidate. Nothing is paid. All addresses, keys, ids and times are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlantedKeyPlusOwnInviteFirstStillAsksTest {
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

    private val created: Instant = Instant.ofEpochMilli(AdminCheck.T)

    @Test
    fun `a - the planter's own creating invite does not prove the planted key`() =
        runTest {
            val (sp, planter) = Src.planted()
            sp.p.creatingInvite(sp.base.sessionWith(Z), created, inviter = Z)
            val seam = HandshakeSeam(Z)
            val vm = Src.chatVm(sp, seam)
            val passes = Src.startPasses(vm, backgroundScope)
            try {
                runCurrent()
                assertEquals("the planter's own invitation made its planted key the admin's", UNPROVEN, Src.state(vm))
                assertNull("a source was written for the planted key", Src.rawSource(sp))
                Src.onChain(vm, Src.kick(sp, planter, naming = Z))
                assertEquals("the planted key removed a member", MemberStatus.ACTIVE, sp.base.status(GID, M))
                assertEquals(0, seam.proposalRequests.get())
            } finally {
                passes.cancelAndJoin()
            }
        }

    @Test
    fun `b - the card names the invitation's chat as the chat to check`() =
        runTest {
            val (sp, _) = Src.planted()
            sp.p.creatingInvite(sp.base.sessionWith(Z), created, inviter = Z)
            val f = GroupPaidOnceFixture().also { it.scheduler = scheduler }
            val screen = Src.groupVm(sp, f)

            val card = AdminCheck.loadCandidate(screen, f) ?: throw AssertionError("the card names no chat to check")
            assertEquals(Z, AdminCheck.property(card, "address"))
            assertEquals("INVITATION", AdminCheck.property(card, "source").toString())
        }

    @Test
    fun `c - a key planted at the admin's address with its own invite first still asks`() =
        runTest {
            val sp = SourcePhone()
            val planterAtA = sp.base.link(A)
            Src.putGroup(sp, A, planterAtA.publicKey)
            sp.p.creatingInvite(sp.base.sessionWith(A), created, inviter = A)
            val seam = HandshakeSeam(A)
            val vm = Src.chatVm(sp, seam)
            val passes = Src.startPasses(vm, backgroundScope)
            try {
                runCurrent()
                assertEquals("a planted key at the admin's address with its own invite first is trusted", UNPROVEN, Src.state(vm))
                assertNull("a source was written for an unverified chat", Src.rawSource(sp))
                Src.onChain(vm, Src.kick(sp, planterAtA, naming = A))
                assertEquals("the planted key removed a member", MemberStatus.ACTIVE, sp.base.status(GID, M))
                assertEquals(0, seam.proposalRequests.get())
            } finally {
                passes.cancelAndJoin()
            }
        }
}
