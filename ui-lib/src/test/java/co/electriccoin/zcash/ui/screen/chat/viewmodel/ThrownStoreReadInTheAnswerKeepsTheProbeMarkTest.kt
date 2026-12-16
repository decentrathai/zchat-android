package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.A
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.GID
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * ZC-2327 (Fable delta review of 96e32b483, finding 1; ZC-2322 by the exception door; spec draft 4 sections 2.2
 * writer 4 and 6 row "A write refused ... nothing changes; the next sweep tries again") — when the admin's chat
 * answers this phone's Shielded probe and a store read THROWS on the way to the group's `p`, the pre-update mark and
 * its probe record must stay, as they do for a refused write (ZC-2322): once the mark is gone the answer is never
 * read again, so the group would be settled only by the verified tap.
 *
 * The phone is [Src.adminAtAddress] with a pre-update mark and a probe record on the chat at [A] (it holds the stored
 * key, not verified). The answer is handed to `ChatViewModel.clearLegacyMarkByAnswer(peerAddress)` (private, reached
 * by reflection), as in [RefusedProofWriteKeepsTheProbeMarkTest].
 *
 * - the group record's read inside `proveCreatorKey` (under the wallet-scope lock, so after the pre-read matched [A])
 *   throws once: no source, the mark and the probe record stand; the answer read again proves the group and releases;
 * - `getAllGroupIds()` throws: no group was looked at, so the mark and the probe record stand; read again, released;
 * - guard: a group of another creator ([Z]) whose record cannot be read at all does not pin the mark: [A]'s group is
 *   proven and the mark is released on the first answer.
 *
 * At 96e32b483 the first two cases fail at "the mark stands": `proveGroupsByAnswer` (CVM:27247-27253) catches the
 * exception without clearing `allWritten`, so `clearLegacyMarkByAnswer` (CVM:15165) releases the mark and the probe
 * record. Nothing is paid. All addresses, keys, ids and times are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ThrownStoreReadInTheAnswerKeepsTheProbeMarkTest {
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

    private fun markedPhone(): SourcePhone =
        Src.adminAtAddress().also {
            it.legacyMarks[A] = "synthetic-legacy-mark"
            it.probes[A] = "synthetic-legacy-probe"
        }

    private fun lastArg(sp: SourcePhone): Any? =
        sp.p.callLog
            .lastOrNull()
            ?.second
            ?.firstOrNull()

    private fun assertMarkStands(
        sp: SourcePhone,
        why: String,
    ) {
        assertNull("a thrown read left a source", Src.rawSource(sp))
        assertEquals("the pre-update mark was released although $why", "synthetic-legacy-mark", sp.legacyMarks[A])
        assertEquals("the probe record was released although $why", "synthetic-legacy-probe", sp.probes[A])
    }

    private fun assertProvenAndReleased(sp: SourcePhone) {
        assertEquals("the answer read again did not prove the group", "p", Src.letter(sp))
        assertNull("the answer read again did not release the mark", sp.legacyMarks[A])
        assertNull("the answer read again did not release the probe record", sp.probes[A])
    }

    @Test
    fun `a group read that throws inside the proof keeps the mark and the probe, and the answer read again proves it`() =
        runBlocking {
            val sp = markedPhone()
            val vm = Src.chatVm(sp)
            val thrown = AtomicInteger()
            sp.p.onCall = { name ->
                if (name == "getGroupInfo" &&
                    lastArg(sp) == GID &&
                    Thread.holdsLock(ZchatPreferences.walletScopeLock) &&
                    thrown.compareAndSet(0, 1)
                ) {
                    throw IllegalStateException("fixture: the group record cannot be read")
                }
            }

            answer(vm)

            assertEquals("fixture: the proof's own read of the group record was not reached", 1, thrown.get())
            assertMarkStands(sp, "the group's proof read threw")

            answer(vm)

            assertProvenAndReleased(sp)
        }

    @Test
    fun `getAllGroupIds that throws keeps the mark and the probe, and the answer read again proves the group`() =
        runBlocking {
            val sp = markedPhone()
            val vm = Src.chatVm(sp)
            val thrown = AtomicInteger()
            val unreadable = AtomicBoolean(true)
            sp.p.onCall = { name ->
                if (name == "getAllGroupIds" && unreadable.get()) {
                    thrown.incrementAndGet()
                    throw IllegalStateException("fixture: the group list cannot be read")
                }
            }

            answer(vm)

            assertTrue("fixture: the group list was not read", thrown.get() > 0)
            assertMarkStands(sp, "the group list could not be read")

            unreadable.set(false)
            answer(vm)

            assertProvenAndReleased(sp)
        }

    @Test
    fun `guard - an unreadable group of another creator does not pin the mark`() =
        runBlocking {
            val sp = markedPhone()
            val other = "zc2327-synthetic-other-group"
            Src.putGroup(sp, Z, "b7".repeat(32), groupId = other)
            val vm = Src.chatVm(sp)
            val thrown = AtomicInteger()
            sp.p.onCall = { name ->
                if (name == "getGroupInfo" && lastArg(sp) == other) {
                    thrown.incrementAndGet()
                    throw IllegalStateException("fixture: the other group's record cannot be read")
                }
            }

            answer(vm)

            assertTrue("fixture: the other group's record was not read", thrown.get() > 0)
            assertEquals("the answer did not prove the admin's group", "p", Src.letter(sp))
            assertNull("an unreadable group of another creator kept the pre-update mark", sp.legacyMarks[A])
            assertNull("an unreadable group of another creator kept the probe record", sp.probes[A])
        }
}
