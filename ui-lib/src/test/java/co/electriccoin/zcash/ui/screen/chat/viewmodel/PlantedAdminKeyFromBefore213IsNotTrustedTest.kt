package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.model.AnnounceOp
import co.electriccoin.zcash.ui.screen.chat.model.GroupAdminCheck
import co.electriccoin.zcash.ui.screen.chat.model.GroupInfo
import co.electriccoin.zcash.ui.screen.chat.model.MemberStatus
import co.electriccoin.zcash.ui.screen.chat.model.ZMSGGroupProtocol
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.A
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.GID
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.M
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.R
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.UNPROVEN
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.Z
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.time.Instant

/**
 * ZC-691 (KI-408; spec draft 4 sections 1, 2.1, 7 pair 1 test 1) — a group admin key that someone planted while the
 * phone ran 2.12.4 is not obeyed on 2.13.1. The phone is [Src.planted]: the group's creator is [A], and the stored
 * creator key is the key of the chat at [Z] (a contact who sent one message claiming to be the admin), with no
 * stored source. On 2.13.0 that key is the admin's: Z can remove members (GK), change the group key under its own
 * address (GY), and add a reader to the group on this phone (GP), and the group shows nothing.
 *
 * - (a) the group reads `UNPROVEN`;
 * - (b) Z's signed removal of M changes nothing;
 * - (c) Z's signed key change that names Z's own address changes nothing;
 * - (d) Z's signed member announce adding [R] adds no reader;
 * - (e) the direct 2.12.4 → 2.13.1 path: a frozen 2.12.4 record ([Frozen2124Record]) is moved by the first start's
 *   one look ([GroupAdminCheck.firstLook]) with the key of the finished chat at the creator address, which Z planted
 *   there; the look writes no letter, so the group still reads `UNPROVEN` and Z's removal changes nothing.
 *
 * At `1bde12231` all five fail: the stored key is trusted by itself (state `OK`) and every change is applied.
 * Nothing is paid by any case. All addresses, keys, ids and times are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlantedAdminKeyFromBefore213IsNotTrustedTest {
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
    fun `a - a planted key with no source reads UNPROVEN`() =
        runBlocking {
            val (sp, _) = Src.planted()
            val vm = Src.chatVm(sp, HandshakeSeam(Z))
            assertEquals("a key planted before 2.13 is trusted as the group's admin by itself", UNPROVEN, Src.state(vm))
        }

    @Test
    fun `b - GK - the planted key's removal changes nothing`() =
        runBlocking {
            val (sp, planter) = Src.planted()
            val seam = HandshakeSeam(Z)
            val vm = Src.chatVm(sp, seam)

            Src.onChain(vm, Src.kick(sp, planter, naming = Z))

            assertEquals("the planted key removed a member", MemberStatus.ACTIVE, sp.base.status(GID, M))
            assertEquals("the planted key moved the key epoch", 1, sp.base.epochs[GID])
            assertNull("the planted key's group key was adopted", sp.p.groupKey(2))
            assertEquals("a payment was proposed", 0, seam.proposalRequests.get())
        }

    @Test
    fun `c - GY - the planted key's key change naming another address changes nothing`() =
        runBlocking {
            val (sp, planter) = Src.planted()
            val seam = HandshakeSeam(Z)
            val vm = Src.chatVm(sp, seam)

            Src.onChain(
                vm,
                AdminCheck.keyNaming(sp.p, naming = Z, newEpoch = 2, newKey = AnnounceDriver.newGroupKey(), signer = planter, wrapFor = Z),
            )

            assertEquals("the planted key changed the group key", 1, sp.base.epochs[GID])
            assertNull("the planted key's group key was adopted", sp.p.groupKey(2))
            assertEquals("a payment was proposed", 0, seam.proposalRequests.get())
        }

    @Test
    fun `d - GP - the planted key's announce adds no reader`() =
        runBlocking {
            val (sp, planter) = Src.planted()
            val vm = Src.chatVm(sp, HandshakeSeam(Z))

            Src.onChain(vm, AnnounceDriver.gp(AnnounceOp.A, R, 2, 1, planter, GID))

            assertNotEquals(
                "the planted key added a reader, who then receives what this phone writes in the group",
                MemberStatus.ACTIVE,
                sp.base.status(GID, R),
            )
        }

    @Test
    fun `e - the direct 2_12_4 to 2_13_1 path - a record moved by the look is not trusted`() =
        runBlocking {
            val sp = SourcePhone()
            // Z planted its key at the creator address while the phone ran 2.12.4: a finished chat at A holds it.
            val planterAtA = sp.base.link(A)
            val group =
                GroupInfo(
                    groupId = GID,
                    name = AdminCheck.GROUP_NAME,
                    creatorAddress = A,
                    createdAt = Instant.ofEpochMilli(AdminCheck.T),
                    isActive = true,
                )
            Src.putGroup(sp, A, null)
            sp.infos[GID] = Frozen2124Record.serializeGroupInfo(group.copy(groupKey = null))
            // The first start's one look, as the store's move of 2.12.4's file runs it.
            val moved = GroupAdminCheck.firstLook(sp.prefs, ZMSGGroupProtocol.deserializeGroupInfo(sp.infos.getValue(GID))!!)
            assertEquals("fixture: the look did not take the key at the creator address", planterAtA.publicKey, moved.creatorPublicKey)
            sp.infos[GID] = ZMSGGroupProtocol.serializeGroupInfo(moved)
            val seam = HandshakeSeam(A)
            val vm = Src.chatVm(sp, seam)

            assertEquals("a record moved from 2.12.4 by the look is trusted by itself", UNPROVEN, Src.state(vm))
            assertNull("the look wrote a source", Src.letter(sp))
            Src.onChain(vm, Src.kick(sp, planterAtA, naming = A))
            assertEquals("the key the look took removed a member", MemberStatus.ACTIVE, sp.base.status(GID, M))
            assertEquals(0, seam.proposalRequests.get())
        }
}
