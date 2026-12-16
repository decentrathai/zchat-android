package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.model.GroupMember
import co.electriccoin.zcash.ui.screen.chat.model.MemberStatus
import co.electriccoin.zcash.ui.screen.chat.model.ZMSGGroupProtocol
import co.electriccoin.zcash.ui.screen.chat.viewmodel.AdminCheck.X_OLD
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant

/**
 * ZC-691 (spec draft 4 section 2.2 writer 1, "A join through the fallback chat (CVM:27855) always asks"; Fable audit
 * 3 finding 4; section 7 pair 2 test 13) — an invitation whose `inviter` text holds no chat on this phone, and whose
 * `k2` some other chat's session unwraps (the #197 fallback), stores that chat's key with no letter, so the group
 * asks once joined, even when that chat is verified: neither `j` (not the chat at the claimed address) nor `p` (not
 * at the creator address) can be written for it.
 *
 * The invitation names [X_OLD] and is wrapped under the session with [FALLBACK] (a `u1…` address text, as the fallback
 * only tries those). It waits for Join; the case takes the waiting record away as Join does, then runs a real pass.
 *
 * At `1bde12231` the case fails: the fallback chat's key is trusted by itself (state OK) and the removal it signs is
 * applied. Nothing is paid. All addresses, keys, ids and times are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FallbackJoinAlwaysAsksTest {
    private val sendScopes = SendHarnessScopes()
    private val scheduler = TestCoroutineScheduler()

    private companion object {
        /** A chat whose session unwraps the invitation, under another address text than the invitation names. */
        const val FALLBACK = "u1syntheticzc691fallback0001"
    }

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
    fun `a join through the fallback chat asks, even with that chat verified`() =
        runTest {
            val sp = SourcePhone()
            val chat = sp.base.link(FALLBACK)
            sp.p.verified += FALLBACK
            val seam = HandshakeSeam(FALLBACK)
            val vm = Src.chatVm(sp, seam)
            val invite = AnnounceDriver.gi(X_OLD, sp.base.sessionWith(FALLBACK), AnnounceDriver.newGroupKey(), 1, GID)
            AnnounceDriver.receive(
                vm,
                invite,
                Instant.ofEpochMilli(AdminCheck.T),
                AnnounceDriver.txId(1),
                minedHeight = AdminCheck.HEIGHT + 1,
            )
            assertTrue("fixture: the invitation made no group record", sp.infos.containsKey(GID))
            assertEquals("fixture: the fallback did not store the unwrapping chat's key", chat.publicKey, Src.info(sp).creatorPublicKey)
            assertNull("a join through the fallback chat wrote a source", Src.rawSource(sp))
            sp.base.needsJoin.remove(GID)
            // The roster a compact invite seeds holds the inviter and this phone; M is a member the admin could remove.
            val member = GroupMember(address = M, joinedAt = Instant.ofEpochMilli(AdminCheck.T), status = MemberStatus.ACTIVE)
            val rows = sp.base.roster(GID) + member
            sp.base.rosters[GID] = ZMSGGroupProtocol.serializeGroupMembers(rows)

            val passes = Src.startPasses(vm, backgroundScope)
            try {
                runCurrent()
                assertNull("a pass wrote a source for the fallback chat", Src.rawSource(sp))
                assertEquals("a group joined through the fallback chat does not ask", UNPROVEN, Src.state(vm))
                Src.onChain(vm, Src.kick(sp, chat, naming = FALLBACK))
                assertEquals("the fallback chat's key removed a member", MemberStatus.ACTIVE, sp.base.status(GID, M))
                assertEquals(0, seam.proposalRequests.get())
            } finally {
                passes.cancelAndJoin()
            }
        }
}
