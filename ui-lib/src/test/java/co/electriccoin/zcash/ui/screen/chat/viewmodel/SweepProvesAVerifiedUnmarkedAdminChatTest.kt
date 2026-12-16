package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.model.MemberStatus
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.A
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.GID
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.M
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.UNPROVEN
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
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

/**
 * ZC-691 (spec draft 4 sections 2.2 writers 2 and 3, 6; section 7 pair 2 test 6) — the sweep before each pass loop
 * writes `p` for a group whose stored key the chat at its creator address holds, when that chat is finished, marked
 * as verified, has no pre-update mark and no claim mark, and has no key change pending. The verified tap writes nothing
 * itself: it raises the pass signal, and the next sweep does the work.
 *
 * The phone is [Src.adminAtAddress]; passes are the real ones ([Src.startPasses]).
 *
 * - (a) the tap, then a pass: the source is `p`, the group reads OK, and the admin's removal applies;
 * - (b) each condition missing in turn, the others met (the chat verified): no source, and the group still asks:
 *   a chat request still waiting for Accept, no verified flag, a pre-update mark, a claim mark, and a key change
 *   pending; (b, guard) another key at the creator address: no source (the group reads ORPHANED there already);
 * - (c) the tap only raises the signal: with no pass running, the record is unchanged and the signal went up;
 * - (d) a kill after the tap: the verified flag is on disk, a new process's first pass writes `p`.
 *
 * At `1bde12231` (a), (c), (d) and (b) but for its guard fail: nothing ever writes a source, the stored key is trusted
 * by itself, and the tap raises no signal. Nothing is paid. All addresses, keys, ids and times are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SweepProvesAVerifiedUnmarkedAdminChatTest {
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

    /** Runs [body] with [vm]'s real history passes collected; the first pass has run when [body] starts. */
    private suspend fun TestScope.withPasses(
        vm: ChatViewModel,
        body: suspend () -> Unit,
    ) {
        val passes = Src.startPasses(vm, backgroundScope)
        try {
            runCurrent()
            body()
        } finally {
            passes.cancelAndJoin()
        }
    }

    @Test
    fun `a - the verified tap and a pass prove the admin`() =
        runTest {
            val sp = Src.adminAtAddress()
            val seam = HandshakeSeam(A)
            val vm = Src.chatVm(sp, seam)
            withPasses(vm) {
                vm.markE2EVerified(A)
                runCurrent()

                assertEquals("the sweep did not prove the verified, unmarked chat at the admin's address", "p", Src.letter(sp))
                assertEquals(Src.OK, Src.state(vm))
                Src.onChain(vm, Src.kick(sp, sp.p.admin, naming = A))
                assertEquals("the proven admin's removal was not applied", MemberStatus.LEFT, sp.base.status(GID, M))
                assertEquals(0, seam.proposalRequests.get())
            }
        }

    /** One condition missing ([miss]), the chat otherwise verified: after a pass no source is written and the group asks. */
    private fun missing(
        what: String,
        stillAsks: Set<String> = setOf(UNPROVEN),
        miss: (SourcePhone) -> Unit,
    ) = runTest {
        val sp = Src.adminAtAddress()
        sp.p.verified += A
        miss(sp)
        val vm = Src.chatVm(sp)
        withPasses(vm) {
            assertNull("the sweep wrote a source with $what", Src.rawSource(sp))
            val state = Src.state(vm)
            assertTrue("the group stopped asking with $what (state $state)", state in stillAsks)
        }
    }

    @Test
    fun `b - not finished - a chat request still waiting for Accept`() =
        missing("a chat that waits for Accept") { it.p.base.awaitingAccept[A] = "synthetic-request" }

    @Test
    fun `b - not verified`() = missing("no verified flag") { it.p.verified -= A }

    @Test
    fun `b - a pre-update mark`() = missing("a pre-update mark") { it.legacyMarks[A] = "synthetic-legacy-mark" }

    @Test
    fun `b - a claim mark`() = missing("a claim mark") { it.claims[A] = "synthetic-claim" }

    @Test
    fun `b - a key change pending`() = missing("a key change pending") { it.p.base.keyChanged += A }

    @Test
    fun `b - guard - another key at the creator address`() =
        missing("another key at the creator address", stillAsks = setOf(UNPROVEN, "ORPHANED")) {
            it.p.base.peerKeys[A] = E2EEncryption.generateKeyPair().publicKey
        }

    @Test
    fun `c - the tap writes nothing itself and raises the pass signal`() =
        runBlocking {
            val sp = Src.adminAtAddress()
            val vm = Src.chatVm(sp)
            val record = sp.infos.getValue(GID)
            val before = Src.passSignal() ?: throw AssertionError("no pass signal")

            vm.markE2EVerified(A)

            assertTrue("fixture: the tap did not set the verified flag", A in sp.p.verified)
            assertEquals("the tap wrote the group record itself", record, sp.infos.getValue(GID))
            assertTrue("the tap did not raise the pass signal", (Src.passSignal() ?: before) > before)
        }

    @Test
    fun `d - a kill after the tap - the next process's first pass writes p`() =
        runTest {
            val sp = Src.adminAtAddress()
            // The tap's flag is on disk; the process that made it is gone.
            sp.p.verified += A
            AdminCheck.forgetConfirmedPasses()
            val vm = Src.chatVm(sp)
            withPasses(vm) {
                assertEquals("the first pass after a kill did not write p", "p", Src.letter(sp))
                assertEquals(Src.OK, Src.state(vm))
            }
        }
}
