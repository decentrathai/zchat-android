package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException

/**
 * ZC-2322 (ZC-691 review, GPT cross-family finding 1, confirmed by Fable; spec draft 4 sections 2.2 writer 4 and 6 row
 * "A write refused, or the wallet changed: nothing changes; the next sweep tries again") — when the admin's chat
 * answers this phone's Shielded probe for a group the answer can prove, but the store refuses the group record's
 * durable write, the pre-update mark and its probe record must stay: the answer is the only route that settles the
 * group without the verified tap, and once the mark is gone the probe's answer is never read again.
 *
 * The phone is [Src.adminAtAddress] with a pre-update mark and a probe record on the chat at [A] (it holds the stored
 * key, not verified). The answer is handed to `ChatViewModel.clearLegacyMarkByAnswer(peerAddress)` (private, reached
 * by reflection), as in [ProbeAnswerWritesProofBeforeTheMarkGoesTest].
 *
 * - the store refuses (`saveGroupInfosDurably` answers false): no source, and the mark and the probe record stand;
 * - the store takes writes again and the answer is read again: the source is `p` and the mark is released.
 *
 * At 970f52d41 the case fails at "the mark stands": `proveCreatorKey` reports false for the refused write
 * (CVM:27105-27108), `proveGroupsByAnswer` (CVM:27216) drops that result, and `clearLegacyMarkByAnswer`
 * (CVM:15165-15167) releases the mark and the probe record anyway. Nothing is paid. All addresses, keys, ids and times
 * are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RefusedProofWriteKeepsTheProbeMarkTest {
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

    @Test
    fun `a refused proof write keeps the mark and the probe, and the answer read again proves the group`() =
        runBlocking {
            val sp =
                Src.adminAtAddress().also {
                    it.legacyMarks[A] = "synthetic-legacy-mark"
                    it.probes[A] = "synthetic-legacy-probe"
                }
            val vm = Src.chatVm(sp)
            sp.p.storeRefuses = true

            answer(vm)

            assertTrue("fixture: the answer did not try to write the proof", sp.p.durableWrites.isNotEmpty())
            assertNull("a refused write left a source", Src.rawSource(sp))
            assertEquals(
                "the pre-update mark was released although the group's proof was refused by the store",
                "synthetic-legacy-mark",
                sp.legacyMarks[A],
            )
            assertEquals("the probe record was released with the refused proof", "synthetic-legacy-probe", sp.probes[A])

            sp.p.storeRefuses = false
            answer(vm)

            assertEquals("the answer read again did not prove the group", "p", Src.letter(sp))
            assertNull("the answer read again did not release the mark", sp.legacyMarks[A])
        }
}
