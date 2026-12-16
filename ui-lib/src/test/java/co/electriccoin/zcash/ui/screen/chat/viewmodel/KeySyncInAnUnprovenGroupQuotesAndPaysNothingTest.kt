package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.A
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Collections

/**
 * ZC-691 (spec draft 4 sections 2.3 "Money fix", 2.5 and 5; Fable audit 3 finding 1; skill money-path rules 1 and 2;
 * section 7 pair 1 test 4) — in a group whose admin key has no proven source, the "sync keys" tap quotes nothing,
 * sends nothing and pays nothing: the admin's answer would be refused by the gate, so the request could only cost.
 *
 * The phone is [Src.adminAtAddress] (a finished chat at the admin's address holds the stored key, no source; the
 * admin can be reached over the relays and on the chain). Money is observed at the three places it could leave: the
 * price question (`paidActionConfirmation`), the relay publisher, and the wallet seam's proposals.
 *
 * - (a) the tap (`GroupViewModel.requestGroupKeySync(groupId)`): no question, nothing published, no proposal;
 * - (b) the quoted request itself (`requestGroupKeySync(groupId, quoted)`, a plan that names the admin as paid): no
 *   relay copy, no proposal;
 * - (c) source: `adminNotConfirmed` (GVM:5758) asks `GroupAdminCheck.needsConfirmation` and names no state by hand;
 * - (d) the admin has no relay route, so the only way left is a paid on-chain request: the tap asks no price, and
 *   nothing is proposed or published (Fable audit 3 finding 1: quoted and paid to the chat that holds the unproven key);
 * - (guard) the same tap in a group whose key carries `c` reaches the admin (a question or a free request): the
 *   money assertions above are not met by a tap that never does anything. It passes at `1bde12231` too.
 *
 * At `1bde12231` (a), (b), (c) and (d) fail: `adminNotConfirmed` names `UNKNOWN` and `ORPHANED` only, and the stored
 * key is trusted, so the request is sent free over the relays to the chat that holds an unproven key, or, with no
 * relay route, quoted as a paid on-chain request to it. No case spends: the seam counts every proposal and each case
 * asserts none. All addresses, keys, ids and times are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class KeySyncInAnUnprovenGroupQuotesAndPaysNothingTest {
    private val sendScopes = SendHarnessScopes()
    private val scheduler = TestCoroutineScheduler()
    private val published: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())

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

    private suspend fun screen(sp: SourcePhone): Pair<GroupViewModel, GroupPaidOnceFixture> {
        val f = GroupPaidOnceFixture().also { it.scheduler = scheduler }
        return Src.groupVm(sp, f) to f
    }

    @Test
    fun `a - the tap in an unproven group asks no price, sends nothing and pays nothing`() =
        runBlocking {
            val sp = Src.adminAtAddress()
            val (vm, f) = screen(sp)

            f.awaitNewJobs(vm) { vm.requestGroupKeySync(Src.GID) }

            assertNull("the key request in an unproven group asked a price", vm.paidActionConfirmation.value)
            assertEquals("the key request in an unproven group was published", emptyList<Pair<String, String>>(), published.toList())
            assertEquals("a payment was proposed for a key request the gate would refuse", 0, f.seam.proposalRequests.get())
            assertEquals("the group with an unproven key does not read UNPROVEN", UNPROVEN, Src.state(vm))
        }

    @Test
    fun `b - the quoted request in an unproven group sends nothing and pays nothing`() =
        runBlocking {
            val sp = Src.adminAtAddress()
            val (vm, f) = screen(sp)

            AdminCheck.requestKeySyncQuoted(vm, f, recipients = listOf(A), paid = setOf(A))

            assertEquals("the quoted key request in an unproven group was published", emptyList<Pair<String, String>>(), published.toList())
            assertEquals("the quoted key request in an unproven group was paid", 0, f.seam.proposalRequests.get())
        }

    @Test
    fun `d - with no relay route the tap in an unproven group asks no on-chain price and pays nothing`() =
        runBlocking {
            val sp = Src.adminAtAddress()
            sp.base.nostrKeys.remove(A)
            val (vm, f) = screen(sp)

            f.awaitNewJobs(vm) { vm.requestGroupKeySync(Src.GID) }

            assertNull("a paid key request was quoted in an unproven group", vm.paidActionConfirmation.value)
            assertEquals("a payment was proposed for a key request the gate would refuse", 0, f.seam.proposalRequests.get())
            assertEquals("the key request in an unproven group was published", emptyList<Pair<String, String>>(), published.toList())
        }

    @Test
    fun `c - source - adminNotConfirmed asks needsConfirmation`() {
        val body = AdminCheckSource.memberOf("viewmodel/GroupViewModel.kt", "adminNotConfirmed")
        assertTrue("adminNotConfirmed does not ask GroupAdminCheck.needsConfirmation", body.contains("needsConfirmation("))
        assertFalse("adminNotConfirmed still names the states by hand", body.contains("AdminKeyState.UNKNOWN"))
    }

    @Test
    fun `guard - the same tap in a group whose key carries c reaches the admin`() =
        runBlocking {
            val sp = Src.adminAtAddress()
            Src.putSource(sp, "c")
            val (vm, f) = screen(sp)

            f.awaitNewJobs(vm) { vm.requestGroupKeySync(Src.GID) }

            assertTrue(
                "fixture: the tap in a trusted group neither asked a price nor sent a request, so (a) proves nothing",
                vm.paidActionConfirmation.value != null || published.isNotEmpty(),
            )
            assertEquals("the tap paid before its question", 0, f.seam.proposalRequests.get())
        }
}
