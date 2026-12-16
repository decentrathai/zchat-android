package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.model.MemberStatus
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

/**
 * ZC-691 (spec draft 4 section 2.2 writer 2, "Cases the `j` rule must not catch"; Fable audit 3 better version item 3;
 * section 7 pair 2 test 11) — used invite ids that are not a first join on 2.13 never give `j`:
 *
 * - (a) a group reopened by a re-invite (`self_join_n` > 0): no source, the group asks, the admin's removal changes
 *   nothing;
 * - (b, guard) a refused re-invite's ids on a group that is not active (CVM:27737 adds ids only there): no source;
 * - (c, guard) an own sent invite's id on this phone's own group: no source, and nothing to confirm.
 *
 * In every case the chat at the creator address [A] is a completed key exchange, unmarked, holds the stored key and is
 * not verified, so only the `j` rule could write a source.
 *
 * At `1bde12231` (a) fails: the stored key is trusted by itself and the removal is applied. (b) and (c) hold there too.
 * Nothing is paid. All addresses, keys, ids and times are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OwnInviteAndRefusedReinviteIdsAreNotAJoinTest {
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
    fun `a - a group reopened by a re-invite is not a first join`() =
        runTest {
            val sp = Src.adminAtAddress()
            sp.base.states[GID] = Src.announce(sp).copy(usedInviteIds = setOf(INVITE_ID, "zinv_zc691synthetic0002"), selfJoinN = 2)
            afterAPass(sp) { vm ->
                assertNull("a reopened group got j", Src.rawSource(sp))
                assertEquals("a reopened group does not ask", UNPROVEN, Src.state(vm))
                Src.onChain(vm, Src.kick(sp, sp.p.admin, naming = A))
                assertEquals("a removal was applied before the admin was proven", MemberStatus.ACTIVE, sp.base.status(GID, M))
            }
        }

    @Test
    fun `b - guard - a refused re-invite's ids on an inactive group are not a join`() =
        runTest {
            val sp = Src.adminAtAddress(active = false)
            sp.base.states[GID] = Src.announce(sp).copy(usedInviteIds = setOf(INVITE_ID), selfJoinN = 0, inactiveSince = AdminCheck.T)
            afterAPass(sp) { assertNull("a refused re-invite's id gave j", Src.rawSource(sp)) }
        }

    @Test
    fun `c - guard - an own sent invite's id is not a join`() =
        runTest {
            val sp = Src.adminAtAddress()
            sp.base.selfCreated += GID
            sp.base.states[GID] = Src.announce(sp).copy(usedInviteIds = setOf(INVITE_ID), selfJoinN = 0)
            afterAPass(sp) { vm ->
                assertNull("an own invite's id gave j", Src.rawSource(sp))
                assertEquals("NOT_APPLICABLE", Src.state(vm))
            }
        }
}
