package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ReinviteWaitLine
import co.electriccoin.zcash.ui.screen.chat.viewmodel.AdminCheck.CONFIRMED
import co.electriccoin.zcash.ui.screen.chat.viewmodel.AdminCheck.T
import co.electriccoin.zcash.ui.screen.chat.viewmodel.AdminCheck.Y
import co.electriccoin.zcash.ui.screen.chat.viewmodel.AdminCheck.Y_NOSTR
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.A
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.time.Instant
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * ZC-2328 (Fable delta review of 96e32b483, findings 2-5) — coverage of the ZC-691 delta's branches no case reached
 * (spec draft 4 sections 2.2 writer 4, 2.3 tail step 3, 2.4 and 6 rows "A write refused, or the wallet changed"):
 *
 * - the probe's answer where the member-list re-arm (not the record's write) is refused (ZC-2323 in `proveCreatorKey`):
 *   no record write, no source, the pre-update mark and its probe record stand; with the store working again the
 *   answer read again proves the group and releases the mark;
 * - the Confirm tap whose re-arm is refused: `STORE_REFUSED`, no record write, no `c`; the next tap confirms with `c`;
 * - ZC-2300's per-process marker of an on-chain waiting re-invite is scoped to its store instance and its wallet
 *   generation: another store with the same record shows no line, and a changed `walletScopeGeneration()` hides the
 *   line (it shows again with the generation back);
 * - the wallet changes inside `proveCreatorKey` (after the answer read its generation): REFUSED, so no write, no
 *   source, and the mark and its probe record stand.
 *
 * A refused re-arm is modelled with `loseAnnounceWrite` (nothing stored, the write answers false). These are coverage
 * cases for 96e32b483 and are expected to pass there. Nothing is paid. All addresses, keys, ids and times are
 * synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AdminProofRefusalBranchesTest {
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
    }

    @After
    fun tearDown() {
        NostrChatBridge.unregisterPublisher()
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
        AdminCheck.forgetConfirmedPasses()
    }

    private fun answer(vm: ChatViewModel) {
        val method =
            ChatViewModel::class.java
                .getDeclaredMethod("clearLegacyMarkByAnswer", String::class.java)
                .apply { isAccessible = true }
        try {
            method.invoke(vm, A)
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    private fun markedPhone(): SourcePhone =
        Src.adminAtAddress().also {
            it.legacyMarks[A] = "synthetic-legacy-mark"
            it.probes[A] = "synthetic-legacy-probe"
        }

    private fun assertMarkStands(
        sp: SourcePhone,
        why: String,
    ) {
        assertEquals("$why: the group record was written", 0, sp.p.durableWrites.size)
        assertNull("$why: a source was stored", Src.rawSource(sp))
        assertEquals("$why: the pre-update mark was released", "synthetic-legacy-mark", sp.legacyMarks[A])
        assertEquals("$why: the probe record was released", "synthetic-legacy-probe", sp.probes[A])
    }

    // ------------------------------------------------------------------ the answer, re-arm refused

    @Test
    fun `answer - a refused member-list re-arm writes no proof and keeps the mark, and the answer read again proves`() =
        runBlocking {
            val sp = markedPhone()
            sp.base.states[GID] = Src.announce(sp).copy(rosterQueryAtMs = T)
            val vm = Src.chatVm(sp)
            val lost = AtomicInteger()
            sp.p.loseAnnounceWrite = { groupId, _ -> (groupId == GID).also { if (it) lost.incrementAndGet() } }

            answer(vm)

            assertTrue("fixture: the re-arm was not tried", lost.get() > 0)
            assertMarkStands(sp, "a refused re-arm")

            sp.p.loseAnnounceWrite = null
            answer(vm)

            assertEquals("the answer read again did not prove the group", "p", Src.letter(sp))
            assertEquals("the answer read again did not re-arm the member-list query", 0L, Src.announce(sp).rosterQueryAtMs)
            assertNull("the answer read again did not release the mark", sp.legacyMarks[A])
        }

    // ------------------------------------------------------------------ Confirm, re-arm refused

    @Test
    fun `Confirm - a first tap whose re-arm is refused is STORE_REFUSED and stores no c, the next tap confirms`() =
        runBlocking {
            val p = AdminCheck.driftedPhone()
            p.creatingInvite(p.base.sessionWith(Y), Instant.ofEpochMilli(T))
            p.verified += Y
            p.base.nostrKeys[Y] = Y_NOSTR
            p.base.states[GID] = p.base.state(GID).copy(rosterQueryAtMs = T)
            AdminCheck.relayRecorder(published)
            val seam = HandshakeSeam(Y)
            val vm = AdminCheck.chatVm(p, seam)
            p.loseAnnounceWrite = { groupId, _ -> groupId == GID }

            val first = AdminCheck.confirm(vm, Y, p.admin.publicKey)
            HandshakeHarness.awaitIdle(vm)

            assertEquals("a Confirm whose re-arm was refused", "STORE_REFUSED", first)
            assertEquals("a Confirm whose re-arm was refused wrote the group record", 0, p.durableWrites.size)
            assertTrue(
                "a Confirm whose re-arm was refused stored a source",
                !JSONObject(p.base.infos.getValue(GID)).has(Src.SRC_KEY),
            )
            assertEquals("a refused Confirm moved the member-list query", T, p.base.state(GID).rosterQueryAtMs)

            p.loseAnnounceWrite = null
            val second = AdminCheck.confirm(vm, Y, p.admin.publicKey)
            HandshakeHarness.awaitIdle(vm)

            assertEquals("the next tap", CONFIRMED, second)
            assertEquals(
                "the next tap did not store c",
                "c",
                JSONObject(p.base.infos.getValue(GID)).getString(Src.SRC_KEY).substringBefore(':'),
            )
            assertEquals(0, seam.proposalRequests.get())
        }

    // ------------------------------------------------------------------ ZC-2300 marker scope

    @Test
    fun `ZC-2300 marker - another store or another wallet generation shows no waiting line`() =
        runTest {
            val removedAt = T + 1_000L
            val removed = {
                Src.adminAtAddress(active = false).also { sp ->
                    sp.base.states[GID] = Src.announce(sp).copy(inactiveSince = removedAt)
                }
            }
            val sp = removed()
            sp.p.history.received(
                AnnounceDriver.gi(A, sp.base.sessionWith(A), AnnounceDriver.newGroupKey(), 2, GID),
                Instant.ofEpochMilli(T + 60_000L),
                5,
            )
            val seam = HandshakeSeam(A)
            val vm = Src.chatVm(sp, seam)
            val passes = Src.startPasses(vm, backgroundScope)
            try {
                runCurrent()
            } finally {
                passes.cancelAndJoin()
            }
            val f = GroupPaidOnceFixture().also { it.scheduler = scheduler }
            assertEquals(
                "fixture: the on-chain re-invite shows no waiting line on its own store",
                ReinviteWaitLine.WAITS_FOR_VERIFY,
                Src.groupVm(sp, f).groupReinviteWait(GID)?.first,
            )

            val other = removed()
            assertNull(
                "another store with the same record shows the first store's waiting line",
                Src.groupVm(other, GroupPaidOnceFixture().also { it.scheduler = scheduler }).groupReinviteWait(GID),
            )

            sp.p.walletGeneration = 1L
            assertNull(
                "the waiting line of the earlier wallet is shown after the wallet changed",
                Src.groupVm(sp, GroupPaidOnceFixture().also { it.scheduler = scheduler }).groupReinviteWait(GID),
            )

            sp.p.walletGeneration = 0L
            assertEquals(
                "fixture: the line did not come back with the generation back (hidden for another reason)",
                ReinviteWaitLine.WAITS_FOR_VERIFY,
                Src.groupVm(sp, GroupPaidOnceFixture().also { it.scheduler = scheduler }).groupReinviteWait(GID)?.first,
            )
            assertEquals(0, seam.proposalRequests.get())
        }

    // ------------------------------------------------------------------ the answer, wallet changed

    @Test
    fun `answer - the wallet changing inside the proof is REFUSED and keeps the mark`() =
        runBlocking {
            val sp = markedPhone()
            val vm = Src.chatVm(sp)
            val changed = AtomicInteger()
            sp.p.onCall = { name ->
                if (name == "walletScopeGeneration" &&
                    Thread.holdsLock(ZchatPreferences.walletScopeLock) &&
                    changed.compareAndSet(0, 1)
                ) {
                    sp.p.walletGeneration = 1L
                }
            }

            answer(vm)

            assertEquals("fixture: the proof's wallet check was not reached", 1, changed.get())
            assertMarkStands(sp, "the wallet changed inside the proof")
        }
}
