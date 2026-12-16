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
 * ZC-2150 (register, medium, money; follow-up of ZC-2112) — the ZC-2112 fix stores a Delete's hide before the owed-KEX
 * withdraw, so a process death inside the withdraw leaves a hidden row that no block resumes. But the store's
 * [ZchatPreferencesImpl.hideMessage] writes with `SharedPreferences.apply()` (asynchronous): on a real phone a kill within
 * moments of the delete can lose the hide, the withdraw's later commits are on disk, and a resumed send can still pay the
 * deleted message (ZC-2112's hole, reopened by the write's timing).
 *
 * Wanted:
 * - the hide is written synchronously with the checked `commit()`: it is on disk when hideMessage returns, and hideMessage
 *   reports whether it was saved (false when the commit returned false);
 * - on the delete path (ChatViewModel.hideMessage of a waiting first message owing its KEX) a hide that was not saved does
 *   not go on to the owed-KEX withdraw; the row stays on disk as the ZC-2113 fallback: a stopped FAILED row without its
 *   accepted price, so nothing resumes or sends it;
 * - control (money): that delete pays nothing after a restart and two blocks.
 *
 * The store half is a real [ZchatPreferencesImpl] over a preferences file whose memory and disk are kept apart (the
 * OwedKeyStampSurvivesKillTest idiom): `apply()` changes memory only, `commit()` writes the disk; a "kill" is a fresh store
 * built from the disk alone. The delete half is the real ChatViewModel send, delete and block tick over
 * [FundsConfirmingChat], with [StoreFaults] standing for the disk's hidden list. Every address, key and txid is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DeleteHideIsCommittedBeforeTheWithdrawTest {
    private val sendScopes = SendHarnessScopes()

    private companion object {
        const val PEER = "usyntheticzc2150hidenotsaved01"
        const val TYPED = "synthetic waiting first words, deleted while the hide is not saved"
        const val ROW_ID = "pending_synthetic_zc2150_row"
        const val KEY_HIDDEN = "hidden_message_ids"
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

    // ── the store: the hide reaches the disk before hideMessage returns ──────────────────────────────────────────

    @Test
    fun `a hide is on disk when hideMessage returns, so a kill right after the delete keeps it`() {
        val disk = ConcurrentHashMap<String, Set<String>>()
        val saved: Any = storeOver(SplitPrefs(disk)).hideMessage(ROW_ID)
        // The kill: a fresh process reads the disk alone.
        val afterKill = storeOver(SplitPrefs(disk)).getHiddenMessageIds()
        assertTrue(
            "a deleted row's hide was not on disk when hideMessage returned (written with apply(), not commit()): a kill " +
                "right after the delete loses it and a resumed send can pay the deleted message (hidden after the kill: " +
                "${afterKill.size} ids)",
            ROW_ID in afterKill,
        )
        assertEquals("a saved hide is not reported as saved (hideMessage returned $saved)", true, saved)
    }

    @Test
    fun `hideMessage reports a hide whose commit was not saved`() {
        val disk = ConcurrentHashMap<String, Set<String>>()
        val saved: Any = storeOver(SplitPrefs(disk, commitSaves = false)).hideMessage(ROW_ID)
        assertEquals(
            "a hide whose commit() returned false is not reported as unsaved (hideMessage returned $saved): the delete " +
                "cannot know to keep the row stopped instead of going on to the owed-KEX withdraw",
            false,
            saved,
        )
    }

    // ── the delete: an unsaved hide does not go on to the withdraw ────────────────────────────────────────────────

    @Test
    fun `a delete whose hide is not saved does not withdraw the owed KEX and keeps the row stopped on disk`() =
        runBlocking {
            val faults = StoreFaults()
            val (world, vm, rowId) = waitingFirstMessageOwingKex(PEER, TYPED, faults)
            val writesBefore = world.chat.kexOwedWrites.size
            // That one write fails: the store's hideMessage reports it was not saved and writes nothing.
            faults.dropped += STORE_HIDE_MESSAGE
            vm.hideMessage(rowId)
            faults.dropped.clear()
            assertFalse("fixture: the unsaved hide reached the disk's hidden list", rowId in faults.hidden)
            val clears =
                world.chat.kexOwedWrites
                    .drop(writesBefore)
                    .filter { it.first == PEER && !it.second }
            assertTrue(
                "a delete whose hide was not saved went on to the owed-KEX withdraw (clears written: ${clears.size}; " +
                    "row on disk: ${world.row() != null}): a death inside it leaves a waiting row nothing hid",
                clears.isEmpty(),
            )
            val row = world.row()
            assertNotNull("a delete whose hide was not saved removed the row instead of keeping it stopped on disk", row)
            assertEquals(
                "a delete whose hide was not saved left the row on disk as ${row!!.status}, not the stopped FAILED fallback",
                MessageStatus.FAILED.name,
                row.status,
            )
            assertNull(
                "a delete whose hide was not saved kept the row's accepted price, so a Retry or a resume can pay it",
                row.acceptedPriceZatoshi,
            )
        }

    @Test
    fun `control - a delete whose hide is not saved pays nothing after the restart`() =
        runBlocking {
            val faults = StoreFaults()
            val (world, vm, rowId) = waitingFirstMessageOwingKex(PEER, TYPED, faults)
            faults.dropped += STORE_HIDE_MESSAGE
            vm.hideMessage(rowId)
            faults.dropped.clear()
            val fresh = world.restart(vm).also(::canHideMessages).overStore(faults)
            world.plan = "Fundable"
            repeat(BLOCKS_AFTER_DELETE) {
                world.block(fresh)
                world.paymentsSettled()
            }
            assertEquals(
                "a block paid for a first message the user deleted while its hide was not saved (row on disk: " +
                    "${world.row()?.status}; mark on disk: ${PEER in world.chat.kexOwed}; " +
                    "paid: ${world.funds.paid.map { it.second }})",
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

internal const val STORE_HIDE_MESSAGE = "hideMessage"
