package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.viewmodel.AdminCheck.CONFIRMED
import co.electriccoin.zcash.ui.screen.chat.viewmodel.AdminCheck.Y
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
import org.junit.Before
import org.junit.Test
import java.time.Instant

/**
 * ZC-691 (spec draft 4 section 6, row "Group confirmed on 2.13.0 through an invitation chat not at the admin address";
 * section 7 pair 2 test 15) — a group whose admin the user confirmed on 2.13.0 through the invitation's chat, which is
 * not at the admin's address, asks once more: 2.13.0 wrote no source, and neither `p` nor `j` can be written for a
 * chat that is not at the creator address. The chat is already verified, so it takes one Confirm tap, and after it
 * the group does not ask again, also in a new process.
 *
 * The phone is [AdminCheck.pinnedPhone] (creator address `X_OLD`, the admin's chat at [Y], the admin's key stored as
 * 2.13.0's Confirm left it, with no source); the creating invitation from Y is in the history and Y is verified.
 *
 * At `1bde12231` the case fails at the first state (OK: the stored key is trusted by itself) and the tap is refused
 * as not needed. Nothing is paid. All addresses, keys, ids and times are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GroupConfirmedOn2130ThroughAnInvitationChatAsksOnceTest {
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

    @Test
    fun `a group confirmed on 2_13_0 through the invitation's chat asks once, and one tap settles it`() =
        runBlocking {
            val sp = SourcePhone(AdminCheck.pinnedPhone())
            // 2.13.0's Confirm wrote no source: the record as 2.13.0 left it.
            sp.infos[GID] = TrustedAdminSource.withoutSource(sp.infos.getValue(GID))
            sp.p.creatingInvite(sp.base.sessionWith(Y), Instant.ofEpochMilli(AdminCheck.T))
            sp.p.verified += Y
            val seam = HandshakeSeam(Y)
            val vm = Src.chatVm(sp, seam)

            assertEquals("a group confirmed on 2.13.0 through the invitation's chat does not ask once more", UNPROVEN, Src.state(vm))
            assertEquals("the one Confirm tap was refused", CONFIRMED, AdminCheck.confirm(vm, Y, sp.p.admin.publicKey))
            assertEquals("c", Src.letter(sp))
            assertEquals(Src.OK, Src.state(vm))

            // A new process: it does not ask again.
            AdminCheck.forgetConfirmedPasses()
            val again = Src.chatVm(sp, seam)
            assertEquals("the group asks again after its Confirm tap", Src.OK, Src.state(again))
            assertEquals("c", Src.letter(sp, GID))
            assertEquals(0, seam.proposalRequests.get())
        }
}
