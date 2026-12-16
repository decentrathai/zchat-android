package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant

/**
 * ZC-691 (spec draft 4 sections 2.3 tail step 4 and 2.4; section 7 pair 3 test 20) — a re-invite that waited while
 * the group's admin was not proven is offered for Join once the admin is proven, whether it came over the relays (its
 * kept copy is handed over, then `offerKeptReinvite` runs for the inactive group) or on the chain (an Undecided
 * invite is read again at every pass).
 *
 * The phone is [Src.adminAtAddress] with the group not active (removed at [removedAt]); the chat at [A] holds the
 * stored key, with no source. In each case the re-invite comes from [A] (its `k2` unwraps under A's session), then the
 * user marks A's chat as verified and the real passes run.
 *
 * - (a) over the relays: not offered before the proof; offered (a Join record) after it;
 * - (b) on the chain (a transaction in the wallet's history): the same.
 *
 * At `1bde12231` both fail at "not offered before the proof": the stored key is trusted, so the invite is offered at
 * once. Nothing is paid. All addresses, keys, ids and times are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReinviteIsOfferedAfterProofTest {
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
    fun `a - over the relays - the waiting re-invite is offered after the proof`() =
        runTest {
            val sp = removedPhone()
            val seam = HandshakeSeam(A)
            val vm = Src.chatVm(sp, seam)
            val passes = Src.startPasses(vm, backgroundScope)
            try {
                runCurrent()
                AdminCheck.relayDeliver(vm, reinvite(sp), A, "synthetic-zc691-reinvite-relay", inviteTime)
                runCurrent()
                assertNull("a relay re-invite was offered before the admin was proven", sp.base.needsJoin[GID])

                vm.markE2EVerified(A)
                runCurrent()

                assertEquals("the verified chat at the admin's address did not prove the admin", "p", Src.letter(sp))
                assertTrue("the waiting relay re-invite was not offered after the proof", sp.base.needsJoin[GID] != null)
                assertEquals(0, seam.proposalRequests.get())
            } finally {
                passes.cancelAndJoin()
            }
        }

    @Test
    fun `b - on the chain - the waiting re-invite is offered after the proof`() =
        runTest {
            val sp = removedPhone()
            sp.p.history.received(reinvite(sp), inviteTime, 5)
            val seam = HandshakeSeam(A)
            val vm = Src.chatVm(sp, seam)
            val passes = Src.startPasses(vm, backgroundScope)
            try {
                runCurrent()
                assertNull("an on-chain re-invite was offered before the admin was proven", sp.base.needsJoin[GID])

                vm.markE2EVerified(A)
                runCurrent()

                assertEquals("the verified chat at the admin's address did not prove the admin", "p", Src.letter(sp))
                assertTrue("the waiting on-chain re-invite was not offered after the proof", sp.base.needsJoin[GID] != null)
                assertEquals(0, seam.proposalRequests.get())
            } finally {
                passes.cancelAndJoin()
            }
        }
}
