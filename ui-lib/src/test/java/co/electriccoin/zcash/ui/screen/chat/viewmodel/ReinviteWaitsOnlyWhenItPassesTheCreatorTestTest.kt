package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.A
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.GID
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.Z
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant

/**
 * ZC-691 (spec draft 4 section 2.4; Fable audit 3 finding 2c and nit 10; section 7 pair 3 test 19) — a re-invite to a
 * group this phone was removed from waits (Undecided) instead of being refused only when the group's key has no source
 * AND the invite passes the creator test under the stored key. Everything else is Refused and marked seen, as today.
 *
 * The phone is [Src.adminAtAddress] with the group not active (removed at [removedAt]); the chat at [A] holds the
 * stored key, with no source.
 *
 * - (a) a relay re-invite sealed by [A] whose `k2` unwraps under A's session: not offered for Join, its id not
 *   recorded as used, and its copy kept (`keepRelayReinvite` keeps it for an inactive group too);
 * - (b, guard) a relay re-invite sealed by another finished chat ([Z]) whose `k2` unwraps under Z's session: it fails
 *   the creator test, so it is Refused: not offered, not kept, and its id is recorded as used;
 * - (c, guard) an Open group's sealed plaintext-key re-invite from its creator still passes and is offered, as today;
 * - (d) the kept re-invites of an inactive group follow the 90-day rule at the end of a pass: one kept 91 days ago
 *   leaves, one kept now stays.
 *
 * At `1bde12231` (a) and (d) fail: the stored key is trusted, so (a)'s invite is offered at once, and the end of a pass
 * drops every kept entry of an inactive group. (b) and (c) hold there too. Nothing is paid.
 * All addresses, keys, ids and times are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReinviteWaitsOnlyWhenItPassesTheCreatorTestTest {
    private val sendScopes = SendHarnessScopes()
    private val scheduler = TestCoroutineScheduler()
    private val net = RelayNet()

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher(scheduler))
        AutoSpendVm.resetProcessState()
        AdminCheck.forgetConfirmedPasses()
        NostrChatBridge.unregisterPublisher()
        MA3.resetRuntime()
    }

    @After
    fun tearDown() {
        NostrChatBridge.unregisterPublisher()
        MA3.resetRuntime()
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

    private fun reinvite(
        sp: SourcePhone,
        from: String,
    ): String = AnnounceDriver.gi(from, sp.base.sessionWith(from), AnnounceDriver.newGroupKey(), 2, GID)

    @Test
    fun `a - a re-invite that passes the creator test under an unproven key waits`() =
        runBlocking {
            val sp = removedPhone()
            val vm = Src.chatVm(sp)

            AdminCheck.relayDeliver(vm, reinvite(sp, A), A, "synthetic-zc691-reinvite-a", inviteTime)

            assertNull("a re-invite under an unproven key was offered for Join", sp.base.needsJoin[GID])
            assertFalse("a waiting re-invite was recorded as used", "synthetic-zc691-reinvite-a" in Src.announce(sp).usedInviteIds)
            assertEquals(
                "the waiting re-invite's copy was not kept",
                listOf("synthetic-zc691-reinvite-a"),
                AdminCheck.keptChanges(sp.p).filter { it.getString("t") == "GI" }.map { it.getString("id") },
            )
        }

    @Test
    fun `b - guard - a re-invite that fails the creator test is refused and recorded`() =
        runBlocking {
            val sp = removedPhone()
            sp.base.link(Z)
            val vm = Src.chatVm(sp)

            AdminCheck.relayDeliver(vm, reinvite(sp, Z), Z, "synthetic-zc691-reinvite-z", inviteTime)

            assertNull("a re-invite from another chat was offered", sp.base.needsJoin[GID])
            assertTrue(
                "a re-invite from another chat was not recorded as used",
                "synthetic-zc691-reinvite-z" in Src.announce(sp).usedInviteIds,
            )
            assertEquals(
                "a re-invite from another chat was kept",
                emptyList<String>(),
                AdminCheck.keptChanges(sp.p).map { it.getString("id") },
            )
        }

    @Test
    fun `c - guard - an Open group's sealed plaintext re-invite from its creator is still offered`() =
        runBlocking {
            net.register()
            val (phone, chat) = OpenGroup.plainMember(OpenGroup.X)
            MA3.relay(chat, OpenGroup.sealedKick(OpenGroup.X, newEpoch = 2, gk = null), sender = OpenGroup.C, timeMs = MA3.now() - 100_000L)
            assertFalse("fixture: the creator's sealed kick did not remove the phone", phone.info(OpenGroup.GID).isActive)

            MA3.relay(chat, OpenGroup.plainInvite(keyEpoch = 2, key = AnnounceDriver.newGroupKey()), sender = OpenGroup.C)

            assertTrue("an Open group's sealed plaintext re-invite was not offered", phone.needsJoin[OpenGroup.GID] != null)
        }

    @Test
    fun `d - the 90-day rule applies to an inactive group's kept re-invites`() =
        runTest {
            val sp = removedPhone()
            val now = System.currentTimeMillis()
            val day = 24L * 60 * 60 * 1_000
            val payload = reinvite(sp, A).substringAfter("$GID:")
            AdminCheck.putKept(
                sp.p,
                listOf(
                    AdminCheck.keptEntry("synthetic-zc691-old", "GI", 2, payload, A, at = inviteTime.toEpochMilli(), kept = now - 91 * day),
                    AdminCheck.keptEntry("synthetic-zc691-new", "GI", 3, payload, A, at = inviteTime.toEpochMilli() + 1, kept = now),
                ),
            )
            assertEquals("fixture: the two entries were not stored", 2, AdminCheck.keptChanges(sp.p).size)
            val vm = Src.chatVm(sp)
            val passes = Src.startPasses(vm, backgroundScope)
            try {
                runCurrent()
                assertEquals(
                    "the kept re-invites of an inactive group do not follow the 90-day rule",
                    listOf("synthetic-zc691-new"),
                    AdminCheck.keptChanges(sp.p).map { it.getString("id") },
                )
            } finally {
                passes.cancelAndJoin()
            }
        }
}
