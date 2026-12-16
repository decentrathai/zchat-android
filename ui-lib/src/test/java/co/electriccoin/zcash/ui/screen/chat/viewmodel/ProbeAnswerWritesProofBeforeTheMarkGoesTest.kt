package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.A
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException

/**
 * ZC-691 (spec draft 4 sections 2.2 writer 4 and 6; Fable audit 3 finding 6; section 7 pair 2 test 7) — when the
 * admin's chat answers this phone's Shielded probe, the phone writes `p` for the group BEFORE it releases the
 * pre-update mark, under the sweep's key and chat conditions but without the verified flag. A kill in between leaves
 * `p` written and the mark standing; the next pass reads the answer again.
 *
 * The answer is handed to `ChatViewModel.clearLegacyMarkByAnswer(peerAddress)` (private, reached by reflection), the
 * one place the probe's answer releases the mark (CVM:15151; it is called from `noteLegacyKeyEvidence` once the ratchet
 * opened the mined answer under the probe id).
 *
 * - (a) a pre-update mark on the chat at [A], which holds the stored key and is not verified: after the answer the
 *   source is `p`, and the store's record write comes before the mark's release in the call order;
 * - (b) the release does not take (a kill between the two): `p` stays written and the mark stands; the answer read
 *   again releases it, and `p` is still the source;
 * - (c, guard) the chat at [A] holds another key than the stored one: no source; the mark is released as today.
 *
 * At `1bde12231` (a) and (b) fail: the answer releases the mark and writes no source. Nothing is paid by any case.
 * All addresses, keys, ids and times are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ProbeAnswerWritesProofBeforeTheMarkGoesTest {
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

    private fun answer(
        vm: ChatViewModel,
        peer: String = A,
    ) {
        val method =
            ChatViewModel::class.java
                .getDeclaredMethod("clearLegacyMarkByAnswer", String::class.java)
                .apply { isAccessible = true }
        try {
            method.invoke(vm, peer)
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    private fun markedPhone(): SourcePhone = Src.adminAtAddress().also { it.legacyMarks[A] = "synthetic-legacy-mark" }

    @Test
    fun `a - the answer writes p before the mark goes`() =
        runBlocking {
            val sp = markedPhone()
            val vm = Src.chatVm(sp)

            answer(vm)

            assertEquals("the probe's answer did not prove the admin's chat", "p", Src.letter(sp))
            assertNull("fixture: the mark was not released", sp.legacyMarks[A])
            val write = sp.firstCall("saveGroupInfosDurably", "saveGroupInfo")
            val release = sp.firstCall("releaseLegacyKeyWithBoot")
            assertTrue("fixture: the mark was released through releaseLegacyKeyWithBoot", release >= 0)
            assertTrue("the source was not written before the mark was released (write=$write, release=$release)", write in 0 until release)
            assertFalse("the answer set the verified flag", A in sp.p.verified)
        }

    @Test
    fun `b - a kill between the write and the release leaves p and the mark, and the answer read again releases it`() =
        runBlocking {
            val sp = markedPhone()
            val vm = Src.chatVm(sp)
            sp.releaseRefused = true

            answer(vm)

            assertEquals("the proof was lost with the mark's release", "p", Src.letter(sp))
            assertTrue("fixture: the mark was released although its commit did not take", sp.legacyMarks[A] != null)

            sp.releaseRefused = false
            answer(vm)
            assertNull("the answer read again did not release the mark", sp.legacyMarks[A])
            assertEquals("p", Src.letter(sp))
        }

    @Test
    fun `c - guard - another key at the admin's address is not proven by the answer`() =
        runBlocking {
            val sp = markedPhone()
            sp.base.peerKeys[A] = E2EEncryption.generateKeyPair().publicKey
            val vm = Src.chatVm(sp)

            answer(vm)

            assertNull("the answer proved a key the group does not store", Src.rawSource(sp))
            assertNull("the mark was not released as before", sp.legacyMarks[A])
        }
}
