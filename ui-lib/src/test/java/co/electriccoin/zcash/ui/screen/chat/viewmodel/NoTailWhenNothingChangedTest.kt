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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Collections

/**
 * ZC-691 (spec draft 4 section 2.3, "The tail runs only when a letter was written"; section 7 pair 3 test 18) — the
 * tail (the recorded pass number, the pass signal, the re-armed roster query, the hand-over of kept re-invites) runs
 * for a group whose source a pass just wrote, and for no other group.
 *
 * One phone with three groups, each with a finished chat at its creator address that holds its stored key and has a
 * relay key:
 * - [GID] (admin [A]): no source, A's chat verified: the pass writes `p` and runs its tail;
 * - [G2] (admin [B]): its key already carries `c`, B's chat verified: nothing changes;
 * - [G3] (admin [C]): no source, C's chat not verified: nothing is written, nothing runs.
 *
 * Expected: exactly one roster query, [GID]'s to A; a recorded pass number for [GID] only; [G2]'s and [G3]'s records and
 * announce states unchanged.
 *
 * At `1bde12231` the case fails at [GID]'s source: nothing writes one, so no tail runs for any group.
 * Nothing is paid. All addresses, keys, ids and times are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NoTailWhenNothingChangedTest {
    private val sendScopes = SendHarnessScopes()
    private val scheduler = TestCoroutineScheduler()
    private val published: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())

    private companion object {
        const val G2 = "zgrp_691b2b2b2b2b2b2b2b2b2b2b"
        const val G3 = "zgrp_691c3c3c3c3c3c3c3c3c3c3c"
        const val B = "usyntheticzc691adminb0000001"
        const val C = "usyntheticzc691adminc0000001"
        val B_NOSTR = "b7".repeat(32)
        val C_NOSTR = "c8".repeat(32)
    }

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

    @Test
    fun `only the group whose source a pass wrote runs the tail`() =
        runTest {
            val sp = Src.adminAtAddress()
            sp.p.verified += A
            val b = sp.base.link(B)
            sp.base.nostrKeys[B] = B_NOSTR
            Src.putGroup(sp, B, b.publicKey, groupId = G2)
            Src.putSource(sp, "c", groupId = G2)
            sp.p.verified += B
            val c = sp.base.link(C)
            sp.base.nostrKeys[C] = C_NOSTR
            Src.putGroup(sp, C, c.publicKey, groupId = G3)
            val untouched = listOf(G2, G3).associateWith { sp.infos.getValue(it) to Src.announce(sp, it) }
            val seam = HandshakeSeam(A)
            val vm = Src.chatVm(sp, seam)
            val passes = Src.startPasses(vm, backgroundScope)
            try {
                runCurrent()
                runCurrent()

                assertEquals("the verified chat at the admin's address was not proven", "p", Src.letter(sp))
                assertTrue("the proven group's pass number was not recorded", AdminCheck.confirmedAtPass(GID) != null)
                assertNull("a group that was already trusted ran the tail", AdminCheck.confirmedAtPass(G2))
                assertNull("a group that stayed unproven ran the tail", AdminCheck.confirmedAtPass(G3))
                val anyQuery = listOf(GID, G2, G3).map { ZMSGGroupProtocol.createGroupRosterQueryMessage(it) }.toSet()
                val queries = published.filter { it.first in anyQuery }
                assertEquals(
                    "the roster queries are not exactly the proven group's one",
                    listOf(ZMSGGroupProtocol.createGroupRosterQueryMessage(GID) to A_NOSTR),
                    queries,
                )
                for ((groupId, before) in untouched) {
                    assertEquals("$groupId's record changed", before.first, sp.infos.getValue(groupId))
                    assertEquals("$groupId's announce state changed", before.second, Src.announce(sp, groupId))
                }
                assertEquals(0, seam.proposalRequests.get())
            } finally {
                passes.cancelAndJoin()
            }
        }
}
