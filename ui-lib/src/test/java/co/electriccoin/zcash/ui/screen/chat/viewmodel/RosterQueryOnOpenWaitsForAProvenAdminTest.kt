package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.model.ZMSGGroupProtocol
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.A_NOSTR
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.GID
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.UNPROVEN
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
import java.util.Collections

/**
 * ZC-691 (spec draft 4 section 2.5, GVM `announceOnOpen` (~3591) "one change"; section 7 pair 3 test 21) — opening
 * the group screen sends no roster query while the group needs confirmation: the query would go to the chat that
 * holds an unproven key.
 *
 * - (a) [Src.adminAtAddress] (`UNPROVEN`, `rosterQueryAtMs` 0, the admin reachable over the relays): the open sends
 *   no roster query;
 * - (guard) the same group with its key carrying `c`: the open sends one roster query to the admin, as today. It passes
 *   at `1bde12231` too and pins that (a) is not met by an open that never asks.
 *
 * At `1bde12231` (a) fails: the stored key is trusted and the open sends the query. Nothing is paid.
 * All addresses, keys, ids and times are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RosterQueryOnOpenWaitsForAProvenAdminTest {
    private val sendScopes = SendHarnessScopes()
    private val scheduler = TestCoroutineScheduler()
    private val published: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())
    private val query = ZMSGGroupProtocol.createGroupRosterQueryMessage(GID)

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher(scheduler))
        AutoSpendVm.resetProcessState()
        AdminCheck.forgetConfirmedPasses()
        NostrChatBridge.unregisterPublisher()
        AdminCheck.relayRecorder(published)
    }

    @After
    fun tearDown() {
        NostrChatBridge.unregisterPublisher()
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
        AdminCheck.forgetConfirmedPasses()
    }

    private suspend fun open(sp: SourcePhone): GroupPaidOnceFixture {
        val f = GroupPaidOnceFixture().also { it.scheduler = scheduler }
        val screen = Src.groupVm(sp, f)
        AnnounceDriver.loadedConversation(screen, f, GID)
        return f
    }

    @Test
    fun `a - the open of an unproven group sends no roster query`() =
        runBlocking {
            val sp = Src.adminAtAddress()
            val f = GroupPaidOnceFixture().also { it.scheduler = scheduler }
            val screen = Src.groupVm(sp, f)

            AnnounceDriver.loadedConversation(screen, f, GID)

            assertEquals(
                "the open sent a roster query to an unproven admin",
                emptyList<Pair<String, String>>(),
                published.filter { it.first == query },
            )
            assertEquals(0, f.seam.proposalRequests.get())
            assertEquals("the group with an unproven key does not read UNPROVEN", UNPROVEN, Src.state(screen))
        }

    @Test
    fun `guard - the open of a group whose key carries c sends one roster query`() =
        runBlocking {
            val sp = Src.adminAtAddress()
            Src.putSource(sp, "c")

            val f = open(sp)

            assertEquals(
                "fixture: the open of a trusted group sent no roster query",
                listOf(query to A_NOSTR),
                published.filter { it.first == query },
            )
            assertEquals(0, f.seam.proposalRequests.get())
        }
}
