package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.model.ZMSGGroupProtocol
import co.electriccoin.zcash.ui.screen.chat.viewmodel.AdminCheck.CONFIRMED
import co.electriccoin.zcash.ui.screen.chat.viewmodel.AdminCheck.T
import co.electriccoin.zcash.ui.screen.chat.viewmodel.AdminCheck.Y
import co.electriccoin.zcash.ui.screen.chat.viewmodel.AdminCheck.Y_NOSTR
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.A
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.A_NOSTR
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.GID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.time.Instant
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * ZC-2323 (ZC-691 review, GPT cross-family finding 2, confirmed by Fable; spec draft 4 section 2.3 "The tail" step 3
 * and section 6 rows "A write refused: nothing changes; the next sweep tries again" and "Roster query not sent: the
 * next open of the group sends it") — the member-list re-arm (`rosterQueryAtMs = 0`) must not be lost after the
 * group's proof is durable. Today it is a second commit after the proof's: when that one commit is lost (refused and
 * the process restarts, or a kill between the two), the group stays proven, the sweep never looks at it again, its old
 * query time stands, and no open of the group ever asks for the member list again.
 *
 * A roster query went to the admin long ago (`rosterQueryAtMs` = [T]); the relays take nothing at first (no ack: the
 * proof's own query is lost); the first announce write that re-arms the query (`rosterQueryAtMs = 0`) is lost
 * ([AdminCheckPhone.loseAnnounceWrite]: nothing stored, answers false). Then the process restarts (process state reset,
 * a new view model) and the store takes writes again. Either fix keeps the promise: the proof and the re-arm land
 * together, or the proof is not durable and the next sweep (or Confirm tap) does both.
 *
 * - tail: the phone is [Src.adminAtAddress] with the chat at [A] marked as verified, so the first sweep writes `p`;
 *   after the restart the passes run again: the source is `p`, `rosterQueryAtMs` is 0, and the open sends one query;
 * - Confirm: the phone is [AdminCheck.driftedPhone] ready for the confirmation of [Y] (as in
 *   [ConfirmReArmsTheMemberListQueryTest]); after the restart, a group left confirmed (`c`) has `rosterQueryAtMs` 0;
 *   a group left unconfirmed is confirmed again and then has it; the open sends one query.
 *
 * At 970f52d41 both fail at "rosterQueryAtMs is 0": `afterCreatorKeyProven` (CVM:27135) and `confirmGroupAdmin`
 * (CVM:28575-28578) write the re-arm after the durable proof and only log its refusal. Nothing is paid. All
 * addresses, keys, ids and times are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MemberListReArmIsNotLostAfterTheProofTest {
    private val sendScopes = SendHarnessScopes()
    private val scheduler = TestCoroutineScheduler()
    private val lost: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())
    private val published: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())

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

    /** Loses the first re-arm of [GID]'s member-list query; counts the lost writes in [lostReArms]. */
    private fun loseFirstReArm(
        p: AdminCheckPhone,
        lostReArms: AtomicInteger,
    ) {
        p.loseAnnounceWrite = { groupId, state ->
            groupId == GID && state.rosterQueryAtMs == 0L && lostReArms.get() == 0 && lostReArms.incrementAndGet() == 1
        }
    }

    /** A restart: the process state goes, the disk stays; the relays still take nothing. */
    private fun restart() {
        AutoSpendVm.resetProcessState()
        AdminCheck.forgetConfirmedPasses()
    }

    /** The letter of [GID]'s stored `creator_pub_src` as the store's JSON holds it, or null. */
    private fun storedLetter(p: AdminCheckPhone): String? =
        p.base.infos[GID]
            ?.let { JSONObject(it) }
            ?.optString(Src.SRC_KEY, "")
            ?.takeIf { it.isNotEmpty() }
            ?.substringBefore(':')

    @Test
    fun `tail - a lost re-arm after the proof is not left for good`() =
        runTest {
            val sp = Src.adminAtAddress()
            sp.base.states[GID] = Src.announce(sp).copy(rosterQueryAtMs = T)
            sp.p.verified += A
            val lostReArms = AtomicInteger()
            loseFirstReArm(sp.p, lostReArms)
            AdminCheck.relayRecorder(lost, acks = 0)

            val first = Src.chatVm(sp, HandshakeSeam(A))
            val passes = Src.startPasses(first, backgroundScope)
            try {
                runCurrent()
            } finally {
                passes.cancelAndJoin()
            }
            assertEquals("fixture: the re-arm was not attempted (or not lost)", 1, lostReArms.get())

            restart()
            val seam = HandshakeSeam(A)
            val second = Src.chatVm(sp, seam)
            val again = Src.startPasses(second, backgroundScope)
            try {
                runCurrent()
                assertEquals("the verified chat at the admin's address was not proven after the restart", "p", Src.letter(sp))
                assertEquals(
                    "the group is proven but its member-list query was never re-armed (rosterQueryAtMs keeps its old time)",
                    0L,
                    Src.announce(sp).rosterQueryAtMs,
                )
            } finally {
                again.cancelAndJoin()
            }

            NostrChatBridge.unregisterPublisher()
            AdminCheck.relayRecorder(published)
            val f = GroupPaidOnceFixture().also { it.scheduler = scheduler }
            val screen = Src.groupVm(sp, f)
            AnnounceDriver.loadedConversation(screen, f, GID)

            val query = ZMSGGroupProtocol.createGroupRosterQueryMessage(GID)
            assertEquals("the open did not send the member-list query", listOf(query to A_NOSTR), published.filter { it.first == query })
            assertEquals(0, seam.proposalRequests.get())
            assertEquals(0, f.seam.proposalRequests.get())
        }

    @Test
    fun `Confirm - a lost re-arm after the confirmation is not left for good`() =
        runBlocking {
            val p = AdminCheck.driftedPhone()
            p.creatingInvite(p.base.sessionWith(Y), Instant.ofEpochMilli(T))
            p.verified += Y
            p.base.nostrKeys[Y] = Y_NOSTR
            p.base.states[GID] = p.base.state(GID).copy(rosterQueryAtMs = T)
            val lostReArms = AtomicInteger()
            loseFirstReArm(p, lostReArms)
            AdminCheck.relayRecorder(lost, acks = 0)

            val first = AdminCheck.chatVm(p, HandshakeSeam(Y))
            AdminCheck.confirm(first, Y, p.admin.publicKey)
            HandshakeHarness.awaitIdle(first)
            assertEquals("fixture: the re-arm was not attempted (or not lost)", 1, lostReArms.get())

            restart()
            val seam = HandshakeSeam(Y)
            val second = AdminCheck.chatVm(p, seam)
            if (storedLetter(p) != "c") {
                // The confirmation was not made durable without its re-arm: the user taps Confirm again.
                assertEquals("the second Confirm was refused", CONFIRMED, AdminCheck.confirm(second, Y, p.admin.publicKey))
                HandshakeHarness.awaitIdle(second)
            }
            assertEquals("fixture: the group was not confirmed", "c", storedLetter(p))
            assertEquals(
                "the group is confirmed but its member-list query was never re-armed (rosterQueryAtMs keeps its old time)",
                0L,
                p.base.state(GID).rosterQueryAtMs,
            )

            NostrChatBridge.unregisterPublisher()
            AdminCheck.relayRecorder(published)
            val f = GroupPaidOnceFixture().also { it.scheduler = scheduler }
            val screen = AdminCheck.groupVm(p, f)
            AnnounceDriver.loadedConversation(screen, f, GID)

            val query = ZMSGGroupProtocol.createGroupRosterQueryMessage(GID)
            assertEquals("the open did not send the member-list query", listOf(query to Y_NOSTR), published.filter { it.first == query })
            assertEquals(0, seam.proposalRequests.get())
            assertEquals(0, f.seam.proposalRequests.get())
        }
}
