package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.model.KeptAdminChange
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.A
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.GID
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
import java.lang.reflect.InvocationTargetException
import java.time.Instant

/**
 * ZC-691 review follow-up (Fable review of ae96055a6, finding 1; spec draft 4 sections 2.3 tail step 4 and 2.4) — a
 * relay re-invite that an inactive group keeps while its admin key waits for the proof is not lost when the proof is
 * written in the middle of a history pass.
 *
 * At ae96055a6 `runKeptAdminChanges` (the end of a pass) keeps the INVITE entries of an inactive group only while
 * `creatorKeyUnproven(info)`; the hand-over that offers them runs only before a pass loop
 * (`handOverKeptReinvitesBeforeLoop`). A `p` written between the two (the probe's answer, read in the pass loop, or the
 * sweep of another view model's pass) makes the end of the pass drop the kept invite before any hand-over saw it.
 *
 * - (a) probe path: the phone is removed from the group, the chat at [A] holds the stored key with a pre-update mark,
 *   a relay re-invite from [A] is kept; a pass begins; the admin's probe answer is read (`clearLegacyMarkByAnswer`, which
 *   writes `p`); the pass ends; the next pass begins: a Join offer exists (or, at least, the invite is still kept).
 * - (b) sweep path: two view models over one store; the chat at [A] is marked verified on disk. View model 1 begins a
 *   pass and its sweep (`proveCreatorKeysBeforeLoop`) writes `p`; before its hand-over, view model 2's pass ends; then
 *   view model 1 hands over; the next pass begins: a Join offer exists.
 *
 * Nothing is paid. All addresses, keys, ids and times are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class KeptReinviteSurvivesAProofMidPassTest {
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

    private fun call(
        vm: ChatViewModel,
        name: String,
        vararg args: Any?,
    ): Any? {
        val method =
            ChatViewModel::class.java.declaredMethods.first { it.name == name && it.parameterCount == args.size }.apply {
                isAccessible = true
            }
        return try {
            method.invoke(vm, *args)
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    private fun keptInvites(sp: SourcePhone): Int = Src.announce(sp).keptAdminChanges.count { it.kind == KeptAdminChange.INVITE }

    private fun offeredOrKept(sp: SourcePhone): Boolean =
        sp.base.needsJoin[GID] != null || Src.announce(sp).pendingReinvite != null || keptInvites(sp) > 0

    @Test
    fun `a - the probe answer read mid-pass does not lose the kept relay re-invite`() =
        runBlocking {
            val sp = removedPhone()
            sp.legacyMarks[A] = "synthetic-legacy-mark"
            val seam = HandshakeSeam(A)
            val vm = Src.chatVm(sp, seam)

            AdminCheck.relayDeliver(vm, reinvite(sp), A, "synthetic-zc691-kept-midpass-a", inviteTime)
            assertEquals("fixture: the relay re-invite was not kept while the admin waits for the proof", 1, keptInvites(sp))
            assertNull("fixture: the re-invite was offered before the proof", sp.base.needsJoin[GID])

            val pass = AdminCheck.beginPass(vm)
            call(vm, "clearLegacyMarkByAnswer", A)
            assertEquals("fixture: the probe's answer did not prove the admin", "p", Src.letter(sp))

            AdminCheck.endPass(vm, pass, true)
            assertTrue(
                "the end of the pass dropped the kept relay re-invite after the probe's answer proved the admin mid-pass",
                offeredOrKept(sp),
            )

            AdminCheck.beginPass(vm)
            assertTrue("the kept relay re-invite was not offered at the next pass after the proof", sp.base.needsJoin[GID] != null)
            assertEquals(0, seam.proposalRequests.get())
        }

    @Test
    fun `b - another view model's pass ending between the sweep's write and the hand-over does not lose the kept re-invite`() =
        runBlocking {
            val sp = removedPhone()
            val seam = HandshakeSeam(A)
            val vm1 = Src.chatVm(sp, seam)
            val vm2 = Src.chatVm(sp, HandshakeSeam(A))

            AdminCheck.relayDeliver(vm1, reinvite(sp), A, "synthetic-zc691-kept-midpass-b", inviteTime)
            assertEquals("fixture: the relay re-invite was not kept while the admin waits for the proof", 1, keptInvites(sp))

            // The user's "Mark as verified" is on disk; the sweep of view model 1's pass writes p.
            sp.p.verified += A
            val pass1 = call(vm1, "beginHistoryPass")
            call(vm1, "proveCreatorKeysBeforeLoop", pass1)
            assertEquals("fixture: the sweep did not prove the verified admin chat", "p", Src.letter(sp))

            // View model 2's pass ends before view model 1 hands over.
            val pass2 = call(vm2, "beginHistoryPass")
            AdminCheck.endPass(vm2, pass2!!, true)
            assertTrue(
                "another view model's pass end dropped the kept relay re-invite between the sweep's write and the hand-over",
                offeredOrKept(sp),
            )

            call(vm1, "handOverKeptReinvitesBeforeLoop", pass1)
            AdminCheck.beginPass(vm1)
            assertTrue("the kept relay re-invite was not offered after the proof", sp.base.needsJoin[GID] != null)
            assertEquals(0, seam.proposalRequests.get())
        }
}
