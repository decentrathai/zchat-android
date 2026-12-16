package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.model.ZMSGGroupProtocol
import co.electriccoin.zcash.ui.screen.chat.viewmodel.AdminCheck.CONFIRMED
import co.electriccoin.zcash.ui.screen.chat.viewmodel.AdminCheck.GID
import co.electriccoin.zcash.ui.screen.chat.viewmodel.AdminCheck.T
import co.electriccoin.zcash.ui.screen.chat.viewmodel.AdminCheck.Y
import co.electriccoin.zcash.ui.screen.chat.viewmodel.AdminCheck.Y_NOSTR
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.time.Instant
import java.util.Collections

/**
 * ZC-691 review follow-up (Fable review of ae96055a6, finding 3; spec draft 4 section 2.3 "The tail" step 3 and
 * section 6 row "Roster query not sent") — the Confirm tap re-arms the member-list query as the proof's tail does
 * (`afterCreatorKeyProven`: `rosterQueryAtMs = 0`, then one free relay roster query), so a query that does not go is
 * sent by the next open of the group.
 *
 * At ae96055a6 `confirmGroupAdmin` (CVM:28567-28571) records the pass, raises the signal and launches the roster query,
 * but leaves `rosterQueryAtMs` as it was: when the relays take nothing, the group's old query time stands and the open
 * asks nothing.
 *
 * The phone is [AdminCheck.driftedPhone] ready for the confirmation of the chat at [Y] (its creating invite in the
 * history, the safety number compared); a roster query went out long ago (`rosterQueryAtMs` = [T]); the relays take
 * nothing at first (no ack: the Confirm's query is lost). After CONFIRMED: `rosterQueryAtMs` is 0; then the relays work
 * and the group screen opens: one roster query goes to [Y]'s relay key.
 *
 * Nothing is paid. All addresses, keys, ids and times are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ConfirmReArmsTheMemberListQueryTest {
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

    @Test
    fun `Confirm re-arms the member-list query - lost, re-armed, sent on open`() =
        runBlocking {
            val p = AdminCheck.driftedPhone()
            p.creatingInvite(p.base.sessionWith(Y), Instant.ofEpochMilli(T))
            p.verified += Y
            p.base.nostrKeys[Y] = Y_NOSTR
            p.base.states[GID] = p.base.state(GID).copy(rosterQueryAtMs = T)
            AdminCheck.relayRecorder(lost, acks = 0)
            val seam = HandshakeSeam(Y)
            val vm = AdminCheck.chatVm(p, seam)

            val outcome = AdminCheck.confirm(vm, Y, p.admin.publicKey)
            HandshakeHarness.awaitIdle(vm)

            assertEquals("fixture: the confirmation was refused", CONFIRMED, outcome)
            assertEquals(
                "Confirm did not re-arm the member-list query (rosterQueryAtMs = 0) as the proof's tail does",
                0L,
                p.base.state(GID).rosterQueryAtMs,
            )

            NostrChatBridge.unregisterPublisher()
            AdminCheck.relayRecorder(published)
            val f = GroupPaidOnceFixture().also { it.scheduler = scheduler }
            val screen = AdminCheck.groupVm(p, f)
            AnnounceDriver.loadedConversation(screen, f, GID)

            val query = ZMSGGroupProtocol.createGroupRosterQueryMessage(GID)
            assertEquals("the open did not send the lost roster query", listOf(query to Y_NOSTR), published.filter { it.first == query })
            assertEquals(0, seam.proposalRequests.get())
            assertEquals(0, f.seam.proposalRequests.get())
        }
}
