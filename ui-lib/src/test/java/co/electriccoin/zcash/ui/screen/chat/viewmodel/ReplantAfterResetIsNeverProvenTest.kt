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
import kotlinx.coroutines.test.TestCoroutineScheduler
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
 * ZC-691 (spec draft 4 sections 2.2 "Why p is safe" and 6, row "Chat at the admin address reset and re-accepted";
 * section 7 pair 2 test 8) — a chat at the admin's address that was Reset and re-accepted has lost its verified flag,
 * so it proves nothing, whatever key it now holds.
 *
 * - (a) the chat at [A] was reset and re-accepted with the very key the group stores (planted there while the phone
 *   ran 2.12.4), unmarked and not verified: after a pass no source is written, the group reads `UNPROVEN`, and a removal
 *   signed with that key changes nothing;
 * - (b, guard) a group whose key carries `p`, then a Reset and a new key at [A] that the user marks as verified: the
 *   record keeps the proven key and no source for the new one, and a removal signed with the new key changes nothing.
 *
 * At `1bde12231` (a) fails: the stored key is trusted by itself and the removal is applied. (b) holds there too.
 * Nothing is paid. All addresses, keys, ids and times are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReplantAfterResetIsNeverProvenTest {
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
    fun `a - a replanted key after a Reset is not proven`() =
        runTest {
            val sp = Src.adminAtAddress()
            // Reset: the verified flag went with it; the contact re-sent the same key and it was accepted.
            sp.p.verified -= A
            val seam = HandshakeSeam(A)
            val vm = Src.chatVm(sp, seam)
            val passes = Src.startPasses(vm, backgroundScope)
            try {
                runCurrent()
                assertNull("a chat reset and re-accepted proved the admin", Src.rawSource(sp))
                assertEquals("a replanted key is trusted by itself", UNPROVEN, Src.state(vm))
                Src.onChain(vm, Src.kick(sp, sp.p.admin, naming = A))
                assertEquals("the replanted key removed a member", MemberStatus.ACTIVE, sp.base.status(GID, M))
                assertEquals(0, seam.proposalRequests.get())
            } finally {
                passes.cancelAndJoin()
            }
        }

    @Test
    fun `b - guard - a new key after a Reset of a proven chat gets no source and is not obeyed`() =
        runTest {
            val sp = Src.adminAtAddress()
            Src.putSource(sp, "p")
            val proven = sp.p.admin.publicKey
            // Reset and a new key at A, which the user marks as verified.
            val replanted = E2EEncryption.generateKeyPair()
            sp.base.ourKeys[A] = E2EEncryption.generateKeyPair()
            sp.base.peerKeys[A] = replanted.publicKey
            sp.p.verified += A
            val vm = Src.chatVm(sp)
            val passes = Src.startPasses(vm, backgroundScope)
            try {
                runCurrent()
                assertEquals("the record's key changed", proven, Src.info(sp).creatorPublicKey)
                assertEquals("p", Src.letter(sp))
                Src.onChain(vm, Src.kick(sp, replanted, naming = A))
                assertEquals("the new key at the admin's address removed a member", MemberStatus.ACTIVE, sp.base.status(GID, M))
            } finally {
                passes.cancelAndJoin()
            }
        }
}
