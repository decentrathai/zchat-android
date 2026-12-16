package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.model.AnnounceState
import co.electriccoin.zcash.ui.screen.chat.model.GroupInfo
import co.electriccoin.zcash.ui.screen.chat.model.MemberStatus
import co.electriccoin.zcash.ui.screen.chat.model.announceStateFromJson
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.A
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.GID
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.INVITE_ID
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.M
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.UNPROVEN
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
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
import org.junit.Before
import org.junit.Test
import java.time.Instant

/**
 * ZC-691 (spec draft 4 section 2.2 writer 2, the `j` rule under the owner's "stay silent", W-197; skill compat-2124
 * rules 1 and 3; section 7 pair 2 test 9) — a group joined on 2.13.0 through a chat with no warning is treated like a
 * join on 2.13.1: the sweep writes `j` for it.
 *
 * The frozen 2.13.0 join ([Frozen2130Record]): the record 2.13.0's join wrote (`serializeGroupInfo@v2.13.0`, with the
 * creator key the `k2` session captured) and the announce state it left (`announceStateToJson@v2.13.0`: the invite's
 * id in `used_invite_ids`, `self_join_n` 0), read in place by this build. The chat at the creator address [A] is a
 * completed key exchange, unmarked, holds the stored key, and is not verified.
 *
 * - (a) after a pass the source is `j`, the group reads OK, and the admin's removal applies;
 * - (b) the chat at [A] carries a pre-update mark: no source, the group asks;
 * - (c) the stored key is held by another chat, not the one at [A]: no source, the group asks;
 * - (d, guard) the same group, not active: no source (`j` is for active groups only).
 *
 * At `1bde12231` (a), (b) and (c) fail: nothing writes a source and the stored key is trusted by itself.
 * Nothing is paid. All addresses, keys, ids and times are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GroupJoinedOn2130IsStillAJoinTest {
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

    /** [sp]'s group as 2.13.0 left it after a first join that stored [creatorKey] from the `k2` session. */
    private fun frozenJoin(
        sp: SourcePhone,
        creatorKey: String,
        active: Boolean = true,
    ) {
        val record =
            GroupInfo(
                groupId = GID,
                name = AdminCheck.GROUP_NAME,
                creatorAddress = A,
                createdAt = Instant.ofEpochMilli(AdminCheck.T),
                isActive = active,
                creatorPublicKey = creatorKey,
            )
        sp.infos[GID] = Frozen2130Record.serializeGroupInfo(record)
        sp.base.states[GID] =
            announceStateFromJson(Frozen2130Record.announceStateToJson(AnnounceState(usedInviteIds = setOf(INVITE_ID), selfJoinN = 0)))
    }

    private suspend fun TestScope.afterAPass(
        sp: SourcePhone,
        body: suspend (ChatViewModel) -> Unit,
    ) {
        val vm = Src.chatVm(sp)
        val passes = Src.startPasses(vm, backgroundScope)
        try {
            runCurrent()
            body(vm)
        } finally {
            passes.cancelAndJoin()
        }
    }

    @Test
    fun `a - a 2_13_0 join through an unmarked chat at the admin's address gets j`() =
        runTest {
            val sp = Src.adminAtAddress()
            frozenJoin(sp, sp.p.admin.publicKey)
            afterAPass(sp) { vm ->
                assertEquals("a group joined on 2.13.0 is not treated as a join", "j", Src.letter(sp))
                assertEquals(Src.OK, Src.state(vm))
                Src.onChain(vm, Src.kick(sp, sp.p.admin, naming = A))
                assertEquals("the joined admin's removal was not applied", MemberStatus.LEFT, sp.base.status(GID, M))
            }
        }

    @Test
    fun `b - a marked chat at the admin's address gets no j`() =
        runTest {
            val sp = Src.adminAtAddress()
            frozenJoin(sp, sp.p.admin.publicKey)
            sp.legacyMarks[A] = "synthetic-legacy-mark"
            afterAPass(sp) { vm ->
                assertNull("a 2.13.0 join through a marked chat got a source", Src.rawSource(sp))
                assertEquals("a 2.13.0 join through a marked chat does not ask", UNPROVEN, Src.state(vm))
            }
        }

    @Test
    fun `c - a key held by another chat gets no j`() =
        runTest {
            val sp = Src.adminAtAddress()
            val other = sp.base.link(AdminCheck.Y)
            frozenJoin(sp, other.publicKey)
            afterAPass(sp) { vm ->
                assertNull("a key the chat at the admin's address does not hold got a source", Src.rawSource(sp))
                assertEquals("a key held by another chat does not ask", UNPROVEN, Src.state(vm))
            }
        }

    @Test
    fun `d - guard - an inactive group gets no j`() =
        runTest {
            val sp = Src.adminAtAddress()
            frozenJoin(sp, sp.p.admin.publicKey, active = false)
            afterAPass(sp) { assertNull("an inactive group got j", Src.rawSource(sp)) }
        }
}
