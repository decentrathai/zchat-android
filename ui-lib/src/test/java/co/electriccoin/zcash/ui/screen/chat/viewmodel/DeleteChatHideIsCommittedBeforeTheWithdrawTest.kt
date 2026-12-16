package co.electriccoin.zcash.ui.screen.chat.viewmodel

import android.content.SharedPreferences
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferencesImpl
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap

/**
 * ZC-2151 (register, high, money; Fable review of 49c07eaec) — ZC-2150 made a single Delete's hide durable
 * ([ZchatPreferencesImpl.hideMessage] with `commit()`, reporting whether it was saved). Delete chat (ChatViewModel.hideChat)
 * hides through [ZchatPreferencesImpl.hideMessages], which still writes with `apply()` (asynchronous) and returns nothing,
 * and then runs the owed-KEX withdraw as if the hide were saved (cancelKexOwedOnlyFor passes hideSaved = true). A kill
 * moments after Delete chat can lose the hide while the withdraw's commits stand: the waiting first message is on disk, not
 * hidden, and a block's resume (resumeFundsWaitRows) pays the message the user deleted.
 *
 * Wanted:
 * - hideMessages writes with the checked `commit()`: the ids are on disk when it returns, and it reports whether they were
 *   saved (false when the commit returned false);
 * - Delete chat whose hide was not saved takes the same unsaved-hide path as a single Delete (ZC-2150): no owed-KEX
 *   withdraw, the row stays on disk as a stopped FAILED row without its accepted price, the setup-withdrawn mark is set;
 * - money: a Delete chat whose hide is lost and whose process dies right after its first owed-KEX withdraw write pays
 *   nothing after the restart and two blocks.
 *
 * The store half is a real [ZchatPreferencesImpl] over a preferences file whose memory and disk are kept apart (as in
 * DeleteHideIsCommittedBeforeTheWithdrawTest): `apply()` changes memory only, `commit()` writes the disk; a "kill" is a fresh
 * store built from the disk alone. The delete half is the real ChatViewModel send, Delete chat and block tick over
 * [FundsConfirmingChat]; [StoreFaults] stands for the disk's hidden list, and a hide that did not reach the disk is a
 * dropped `hideMessages` (it answers false once the method reports a Boolean). Every address, key and txid is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DeleteChatHideIsCommittedBeforeTheWithdrawTest {
    private val sendScopes = SendHarnessScopes()

    private companion object {
        const val PEER = "usyntheticzc2151chathidenotsaved1"
        const val TYPED = "synthetic waiting first words, the chat deleted while its hide is not saved"
        const val ROW_ID = "pending_synthetic_zc2151_row"
        const val OTHER_ID = "pending_synthetic_zc2151_other"
        const val KEY_HIDDEN = "hidden_message_ids"
        const val STORE_HIDE_MESSAGES = "hideMessages"
    }

    @Before
    fun setUp() {
        LiveSenders.resetForTest()
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        FirstMessagePlanChat.resetOwedKexState()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
        FirstMessagePlanChat.resetOwedKexState()
        LiveSenders.resetForTest()
    }

    // ── the store: Delete chat's hide reaches the disk before hideMessages returns ─────────────────────────────────

    @Test
    fun `a chat's hide is on disk when hideMessages returns, so a kill right after Delete chat keeps it`() {
        val disk = ConcurrentHashMap<String, Set<String>>()
        val saved: Any = storeOver(SplitPrefs(disk)).hideMessages(setOf(ROW_ID, OTHER_ID))
        // The kill: a fresh process reads the disk alone.
        val afterKill = storeOver(SplitPrefs(disk)).getHiddenMessageIds()
        assertTrue(
            "a deleted chat's hide was not on disk when hideMessages returned (written with apply(), not commit()): a " +
                "kill right after Delete chat loses it and a resumed send can pay the deleted message (hidden after the " +
                "kill: ${afterKill.size} ids)",
            ROW_ID in afterKill && OTHER_ID in afterKill,
        )
        assertEquals("a saved chat hide is not reported as saved (hideMessages returned $saved)", true, saved)
    }

    @Test
    fun `hideMessages reports a chat hide whose commit was not saved`() {
        val disk = ConcurrentHashMap<String, Set<String>>()
        val saved: Any = storeOver(SplitPrefs(disk, commitSaves = false)).hideMessages(setOf(ROW_ID))
        assertEquals(
            "a chat hide whose commit() returned false is not reported as unsaved (hideMessages returned $saved): Delete " +
                "chat cannot know to keep its rows stopped instead of going on to the owed-KEX withdraw",
            false,
            saved,
        )
    }

    // ── Delete chat: an unsaved hide takes the unsaved-hide path ──────────────────────────────────────────────────

    @Test
    fun `Delete chat whose hide is not saved withdraws no owed KEX, keeps the row stopped and withdraws the setup`() =
        runBlocking {
            val faults = StoreFaults()
            val (world, vm, rowId) = waitingFirstMessageOwingKex(PEER, TYPED, faults)
            val writesBefore = world.chat.kexOwedWrites.size
            // That one write does not reach the disk: the store's hideMessages writes nothing (and reports false).
            faults.dropped += STORE_HIDE_MESSAGES
            vm.hideChat(PEER)
            faults.dropped.clear()
            assertFalse("fixture: the unsaved chat hide reached the disk's hidden list", rowId in faults.hidden)
            val clears =
                world.chat.kexOwedWrites
                    .drop(writesBefore)
                    .filter { it.first == PEER && !it.second }
            assertTrue(
                "Delete chat whose hide was not saved went on to the owed-KEX withdraw (clears written: ${clears.size}; " +
                    "row on disk: ${world.row() != null}): a death inside it leaves a waiting row nothing hid",
                clears.isEmpty(),
            )
            val row = world.row()
            assertNotNull("Delete chat whose hide was not saved removed the row instead of keeping it stopped on disk", row)
            assertEquals(
                "Delete chat whose hide was not saved left the row on disk as ${row!!.status}, not the stopped FAILED fallback",
                MessageStatus.FAILED.name,
                row.status,
            )
            assertNull(
                "Delete chat whose hide was not saved kept the row's accepted price, so a Retry or a resume can pay it",
                row.acceptedPriceZatoshi,
            )
            assertTrue(
                "Delete chat whose hide was not saved left the automatic setup standing (no setup-withdrawn mark): a block " +
                    "can pay the owed KEX the mark still holds",
                world.chat.prefs.isAutomaticSetupWithdrawn(PEER),
            )
        }

    @Test
    fun `a Delete chat whose hide is lost and that dies right after its owed-KEX withdraw write pays nothing`() =
        runBlocking {
            val faults = StoreFaults()
            val (world, vm, rowId) = waitingFirstMessageOwingKex(PEER, TYPED, faults)
            // The hide is lost with the kill (an apply() not yet on disk, or a commit that reports false) ...
            faults.dropped += STORE_HIDE_MESSAGES
            // ... and the process dies right after the withdraw's first write, before the row's removal commits.
            val death = ProcessDeath().apply { dieAfter += STORE_SET_KEX_OWED }
            vm.overProcessDeath(death)
            // The kill: the call never returns in the dying process, so what it throws there goes nowhere.
            runCatching { vm.hideChat(PEER) }
            faults.dropped.clear()
            assertFalse("fixture: the lost chat hide reached the disk's hidden list", rowId in faults.hidden)
            val fresh = world.restart(vm).also(::canHideMessages).overStore(faults)
            world.plan = "Fundable"
            repeat(BLOCKS_AFTER_DELETE) {
                world.block(fresh)
                world.paymentsSettled()
            }
            assertEquals(
                "a block paid for a first message the user deleted with Delete chat: its hide was lost and the process died " +
                    "after the owed-KEX withdraw (died in the withdraw: ${death.died}; row on disk: ${world.row()?.status}; " +
                    "mark on disk: ${PEER in world.chat.kexOwed}; paid: ${world.funds.paid.map { it.second }})",
                0,
                world.seam.submits.get(),
            )
        }

    /**
     * A preferences file with a separate memory and disk for string sets: `apply()` changes memory only, `commit()` writes
     * the disk (or, with [commitSaves] false, returns false and writes nothing, keeping the value in memory as Android's
     * SharedPreferencesImpl does).
     */
    private class SplitPrefs(
        private val disk: MutableMap<String, Set<String>>,
        private val commitSaves: Boolean = true,
    ) {
        private val memory = ConcurrentHashMap<String, Set<String>>(disk)

        val prefs: SharedPreferences by lazy {
            val staged = mutableMapOf<String, Set<String>?>()

            fun toMemory() {
                staged.forEach { (k, v) -> if (v == null) memory.remove(k) else memory[k] = HashSet(v) }
            }
            lateinit var editor: SharedPreferences.Editor
            @Suppress("UNCHECKED_CAST")
            editor =
                Proxy.newProxyInstance(
                    SharedPreferences.Editor::class.java.classLoader,
                    arrayOf(SharedPreferences.Editor::class.java),
                ) { _, method, args ->
                    when (method.name) {
                        "putStringSet" -> {
                            staged[args!![0] as String] = args[1] as Set<String>?
                            editor
                        }
                        "remove" -> {
                            staged[args!![0] as String] = null
                            editor
                        }
                        "apply" -> {
                            toMemory()
                            staged.clear()
                            null
                        }
                        "commit" -> {
                            toMemory()
                            if (commitSaves) {
                                staged.forEach { (k, v) -> if (v == null) disk.remove(k) else disk[k] = HashSet(v) }
                            }
                            staged.clear()
                            commitSaves
                        }
                        else -> editor
                    }
                } as SharedPreferences.Editor
            Proxy.newProxyInstance(
                SharedPreferences::class.java.classLoader,
                arrayOf(SharedPreferences::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "edit" -> editor
                    "getStringSet" -> memory[args!![0] as String] ?: args[1]
                    "contains" -> memory.containsKey(args!![0] as String)
                    else -> null
                }
            } as SharedPreferences
        }

        init {
            require(disk.keys.all { it == KEY_HIDDEN }) { "fixture: only the hidden list is modelled" }
        }
    }

    private fun storeOver(store: SplitPrefs): ZchatPreferencesImpl {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val impl =
            unsafeClass
                .getMethod("allocateInstance", Class::class.java)
                .invoke(unsafe, ZchatPreferencesImpl::class.java) as ZchatPreferencesImpl
        ZchatPreferencesImpl::class.java
            .getDeclaredField("prefs")
            .apply { isAccessible = true }
            .set(impl, store.prefs)
        return impl
    }
}
