package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.A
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant

/**
 * ZC-691 (spec draft 4 section 2.2 writer 1; section 7 pair 2 test 12) — a join on 2.13.1 writes `j` with the creator
 * key, in the record's own write, only when the invitation's `k2` was unwrapped by the chat at the claimed inviter
 * address, that chat is a completed key exchange (`hasCompletedKeyExchange`, CVM:28139), and it has no pre-update mark
 * and no claim mark. Otherwise the key is written with no letter, and the group asks once it is joined.
 *
 * The invitation is a compact `GROUP_INVITE` from [A] read on the chain ([AnnounceDriver.gi]: `inviter` = A, `k2`
 * wrapped under the session with A). It waits for Join (ZC-922); a case that looks at the joined group's state takes
 * the waiting record away as Join does.
 *
 * - (a) a completed, unmarked chat at [A]: the record holds A's key with `j`; once joined the group reads OK;
 * - (b) the chat at [A] carries a pre-update mark: the key is written with no letter; once joined the group asks;
 * - (c) a claim mark: the same;
 * - (d) a key change pending at [A] (not a completed key exchange): the same.
 *
 * At `1bde12231` all four fail: (a) writes no source; (b) to (d) read OK once joined. Nothing is paid (the seam fails
 * the case on any proposal). All addresses, keys, ids and times are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class JoinNeedsACompleteUnmarkedChatAtTheClaimedAddressTest {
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

    /** A phone with a chat at [A] and no group; [mark] sets what the case puts on that chat. */
    private suspend fun joined(mark: (SourcePhone) -> Unit = {}): Pair<SourcePhone, ChatViewModel> {
        val sp = SourcePhone()
        val admin = sp.base.link(A)
        sp.p.adminKeys = admin
        mark(sp)
        val seam = HandshakeSeam(A)
        val vm = Src.chatVm(sp, seam)
        val invite = AnnounceDriver.gi(A, sp.base.sessionWith(A), AnnounceDriver.newGroupKey(), 1, GID)
        AnnounceDriver.receive(vm, invite, Instant.ofEpochMilli(AdminCheck.T), AnnounceDriver.txId(1), minedHeight = AdminCheck.HEIGHT + 1)
        assertTrue("fixture: the invitation made no group record", sp.infos.containsKey(GID))
        assertEquals("fixture: the join did not store A's key", admin.publicKey, Src.info(sp).creatorPublicKey)
        assertEquals("a join proposed a payment", 0, seam.proposalRequests.get())
        return sp to vm
    }

    /** The stored state Join leaves: the waiting record goes. */
    private fun tapJoin(sp: SourcePhone) {
        sp.base.needsJoin.remove(GID)
    }

    @Test
    fun `a - a completed, unmarked chat at the claimed address writes j with the key`() =
        runBlocking {
            val (sp, vm) = joined()
            assertEquals("the join through a completed, unmarked chat at the inviter's address wrote no j", "j", Src.letter(sp))
            tapJoin(sp)
            assertEquals(Src.OK, Src.state(vm))
        }

    private fun asksAfterJoin(
        what: String,
        mark: (SourcePhone) -> Unit,
    ) = runBlocking {
        val (sp, vm) = joined(mark)
        assertNull("the join wrote a source with $what", Src.rawSource(sp))
        tapJoin(sp)
        assertEquals("a group joined through a chat with $what does not ask", UNPROVEN, Src.state(vm))
    }

    @Test
    fun `b - a pre-update mark writes no letter`() = asksAfterJoin("a pre-update mark") { it.legacyMarks[A] = "synthetic-legacy-mark" }

    @Test
    fun `c - a claim mark writes no letter`() = asksAfterJoin("a claim mark") { it.claims[A] = "synthetic-claim" }

    @Test
    fun `d - a key change pending writes no letter`() = asksAfterJoin("a key change pending") { it.p.base.keyChanged += A }
}
