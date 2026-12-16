package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.model.ZMSGGroupProtocol
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.A
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.A_NOSTR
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
import org.junit.Before
import org.junit.Test
import java.util.Collections

/**
 * ZC-691 (spec draft 4 section 2.3 "The tail" step 3, section 6 row "Roster query not sent"; section 7 pair 3 test 17)
 * — when a group becomes trusted the phone re-arms its member-list query (`rosterQueryAtMs = 0`) and sends one free
 * relay roster query to the admin; if that query does not go, the next open of the group sends it.
 *
 * The phone is [Src.adminAtAddress]; a roster query went to the admin long ago (`rosterQueryAtMs` set), so an open
 * alone would not ask again. The relays take nothing at first (the publisher reports no ack: the query is lost).
 *
 * - the user marks A's chat as verified, the real passes run: the source is `p` and `rosterQueryAtMs` is 0 again;
 * - the relays work again, and the group screen opens: exactly one roster query goes to the admin's relay key.
 *
 * At `1bde12231` the case fails at the re-arm: nothing proves the admin, so `rosterQueryAtMs` keeps its old time and
 * the open asks nothing. Nothing is paid. All addresses, keys, ids and times are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MemberListIsAskedAgainAfterProofTest {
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
    fun `the member list is asked again after the proof - lost, re-armed, sent on open`() =
        runTest {
            val sp = Src.adminAtAddress()
            sp.base.states[GID] = Src.announce(sp).copy(rosterQueryAtMs = AdminCheck.T)
            AdminCheck.relayRecorder(lost, acks = 0)
            val seam = HandshakeSeam(A)
            val vm = Src.chatVm(sp, seam)
            val passes = Src.startPasses(vm, backgroundScope)
            try {
                runCurrent()
                vm.markE2EVerified(A)
                runCurrent()
                assertEquals("the verified chat at the admin's address did not prove the admin", "p", Src.letter(sp))
                assertEquals("the proof did not re-arm the member-list query", 0L, Src.announce(sp).rosterQueryAtMs)
            } finally {
                passes.cancelAndJoin()
            }

            NostrChatBridge.unregisterPublisher()
            AdminCheck.relayRecorder(published)
            val f = GroupPaidOnceFixture().also { it.scheduler = scheduler }
            val screen = Src.groupVm(sp, f)
            AnnounceDriver.loadedConversation(screen, f, GID)

            val query = ZMSGGroupProtocol.createGroupRosterQueryMessage(GID)
            assertEquals("the open did not send the lost roster query", listOf(query to A_NOSTR), published.filter { it.first == query })
            assertEquals(0, seam.proposalRequests.get())
            assertEquals(0, f.seam.proposalRequests.get())
        }
}
