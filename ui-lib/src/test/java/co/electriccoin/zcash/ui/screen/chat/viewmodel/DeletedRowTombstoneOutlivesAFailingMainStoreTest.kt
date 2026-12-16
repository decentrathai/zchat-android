package co.electriccoin.zcash.ui.screen.chat.viewmodel

import android.content.SharedPreferences
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferencesImpl
import co.electriccoin.zcash.ui.screen.chat.datasource.realPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ZMSGProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.net.URLDecoder
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * ZC-2160 reopened (register, medium, money; Fable's review of 2014ea9ec) — the per-row tombstone
 * (`deleted_pending_row_ids`) is written to the same plain `prefs` file as `hidden_message_ids`, a moment before the hide.
 * A storage fault that fails the hide (a full or read-only `zchat_prefs`, a commit that returns false) almost always fails
 * the tombstone too, so the tombstone adds no stop for exactly the case it exists for: an unsaved hide whose stopped-row
 * rewrite also failed (ZC-2160 b). After a restart the user's next send lifts the setup-withdrawn mark and a block pays the
 * deleted row.
 *
 * Wanted: the tombstone does not share the hide's fate. With the main `prefs` file failing every commit and every other store
 * file working (the pending-message store `pendingMsgPrefs` among them), [ZchatPreferencesImpl.markPendingRowDeleted]
 * reports the tombstone saved and a fresh store (a new process over the same files) reads it from
 * [ZchatPreferencesImpl.getDeletedPendingRowIds]. Expected fix: write it also (or only) in the pending-message store file and
 * read it from either; a tombstone the 2014ea9ec build left in `prefs` still counts (guard, green at HEAD).
 *
 * The store is a real [ZchatPreferencesImpl] whose files are in memory ([realPreferences]); the main file keeps memory and
 * disk apart ([FailingMainFile]: a failed commit changes memory only, as Android's SharedPreferencesImpl does), so a
 * "restart" is a fresh store over the disk alone. The delete half is the real ChatViewModel send, delete and block tick over
 * [FundsConfirmingChat], with the hide and tombstone calls routed to that real store ([overRealHideStore]). Every address,
 * key and txid is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DeletedRowTombstoneOutlivesAFailingMainStoreTest {
    private val sendScopes = SendHarnessScopes()

    private companion object {
        const val PEER = "usyntheticzc2160mainstorefail001"
        const val DELETED = "synthetic zc2160 words deleted while the main store fails"
        const val NEW = "synthetic zc2160 new words after the failing delete"
        const val ROW_ID = "pending_synthetic_zc2160_mainfail_row"
        const val STORE_COMMIT_PENDING = "commitPendingMessage"
        const val KEY_TOMBSTONES_IN_PREFS = "deleted_pending_row_ids"
        const val KEX = "kex"
        const val MESSAGE = "message"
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

    // ── the store ──────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun `a tombstone is saved and survives a restart while the main prefs file fails every commit`() {
        val files = RealStoreFiles(mainFileSaves = false)
        val first = files.open()
        assertFalse("fixture: the failing main file saved a hide", first.hideMessage(ROW_ID))
        val saved = first.markPendingRowDeleted(ROW_ID)
        val afterRestart = files.open().getDeletedPendingRowIds()
        assertTrue(
            "a deleted row's tombstone shares the hide's file (zchat_prefs): with that file failing, markPendingRowDeleted " +
                "returned $saved and after a restart the row has no tombstone (${afterRestart.size} tombstones read), so " +
                "the delete whose hide failed has no per-row stop left",
            saved && ROW_ID in afterRestart,
        )
    }

    @Test
    fun `guard - a tombstone left in the main prefs file is still read`() {
        val files = RealStoreFiles(mainFileSaves = true)
        files.mainDisk[KEY_TOMBSTONES_IN_PREFS] = setOf(ROW_ID)
        assertTrue(
            "a tombstone stored in zchat_prefs (as 2014ea9ec wrote it) is no longer read",
            ROW_ID in files.open().getDeletedPendingRowIds(),
        )
    }

    // ── the delete: nothing is paid for the deleted row ───────────────────────────────────────────────────────────

    @Test
    fun `a delete while the main prefs file fails pays nothing for the row after a restart and a new message`() =
        runBlocking {
            val faults = StoreFaults()
            val files = RealStoreFiles(mainFileSaves = false)
            val (world, vm, rowId) = waitingFirstMessageOwingKex(PEER, DELETED, faults)
            vm.overRealHideStore(files.open())
            // The main file fails every commit (the hide, the tombstone there); the fallback's FAILED rewrite throws.
            faults.failing += STORE_COMMIT_PENDING
            vm.hideMessage(rowId)
            faults.failing.clear()
            val fresh =
                world
                    .restart(vm)
                    .also(::canHideMessages)
                    .overStore(faults)
                    .overRealHideStore(files.open())
            assertFalse("fixture: the hide reached the disk of the failing main file", rowId in storeOf(fresh).getHiddenMessageIds())
            world.plan = "Fundable"
            blocks(world, fresh)
            assertEquals(
                "after the restart a block paid for the first message the user deleted while zchat_prefs failed " +
                    "(paid: ${kinds(world)}; row on disk: ${world.row()?.status})",
                0,
                kinds(world).count { it == MESSAGE },
            )
            // The user's next send lifts the setup-withdrawn mark (ZC-1366); only a per-row stop is left.
            world.chat.typeAndSend(fresh, NEW)
            if (world.chat.asked(fresh)) fresh.confirmPaidAction()
            world.paymentsSettled()
            blocks(world, fresh)
            val paid = kinds(world)
            assertEquals(
                "the deleted row was paid beside the new message: its tombstone was written to the failing zchat_prefs " +
                    "with the hide (paid: $paid; row on disk: ${world.row()?.status}; tombstones after the restart: " +
                    "${storeOf(fresh).getDeletedPendingRowIds().size})",
                1,
                paid.count { it == MESSAGE },
            )
            assertTrue("a key exchange was paid more than once (paid: $paid)", paid.count { it == KEX } <= 1)
        }

    private suspend fun blocks(
        world: FundsConfirmingChat,
        vm: ChatViewModel,
    ) {
        repeat(BLOCKS_AFTER_DELETE) {
            world.block(vm)
            world.paymentsSettled()
        }
    }

    private fun kinds(world: FundsConfirmingChat): List<String> =
        world.funds.paid.toList().map { (uri, _) ->
            val memos =
                Regex("""[?&]memo(?:\.\d+)?=([A-Za-z0-9_%=-]+)""")
                    .findAll(uri)
                    .mapNotNull { m ->
                        runCatching {
                            val raw = URLDecoder.decode(m.groupValues[1], "UTF-8").trimEnd('=')
                            String(Base64.getUrlDecoder().decode(raw), Charsets.UTF_8)
                        }.getOrNull()
                    }.toList()
            if (memos.any { ZMSGProtocol.isKEXMessage(it) }) KEX else MESSAGE
        }
}

/**
 * ZC-2160: the files of a real [ZchatPreferencesImpl] that outlive a process. [open] gives a fresh store (a new process)
 * over them: every store file is an in-memory [MemorySharedPreferences] kept across opens, except the main `prefs` file,
 * which is a [FailingMainFile] over [mainDisk] (with [mainFileSaves] false every commit there fails).
 */
internal class RealStoreFiles(
    private val mainFileSaves: Boolean,
) {
    val mainDisk: MutableMap<String, Any> = ConcurrentHashMap()
    private var kept: Map<String, MemorySharedPreferences>? = null

    fun open(): ZchatPreferencesImpl {
        val (impl, files) = realPreferences()
        val keptFiles = kept ?: files.also { kept = it }
        keptFiles.forEach { (field, file) -> setImplField(impl, field, file) }
        setImplField(impl, "prefs", FailingMainFile(mainDisk, mainFileSaves).prefs)
        return impl
    }

    private fun setImplField(
        impl: ZchatPreferencesImpl,
        name: String,
        value: Any,
    ) {
        ZchatPreferencesImpl::class.java
            .getDeclaredField(name)
            .apply { isAccessible = true }
            .set(impl, value)
    }
}

/**
 * A preferences file with memory and disk apart: `apply()` changes memory only; `commit()` changes memory and, when [saves],
 * the disk (else it returns false, as a full or read-only file does). A fresh instance reads the disk alone.
 */
internal class FailingMainFile(
    private val disk: MutableMap<String, Any>,
    private val saves: Boolean,
) {
    private val memory = ConcurrentHashMap<String, Any>(disk)

    private fun editor(): SharedPreferences.Editor {
        val staged = HashMap<String, Any?>()
        var clear = false

        fun land(target: MutableMap<String, Any>) {
            if (clear) target.clear()
            staged.forEach { (k, v) ->
                if (v == null) target.remove(k) else target[k] = if (v is Set<*>) HashSet(v) else v
            }
        }
        lateinit var self: SharedPreferences.Editor
        self =
            Proxy.newProxyInstance(
                SharedPreferences.Editor::class.java.classLoader,
                arrayOf(SharedPreferences.Editor::class.java),
            ) { _, method, args ->
                when {
                    method.name.startsWith("put") -> {
                        staged[args!![0] as String] = args[1]
                        self
                    }
                    method.name == "remove" -> {
                        staged[args!![0] as String] = null
                        self
                    }
                    method.name == "clear" -> {
                        clear = true
                        self
                    }
                    method.name == "apply" -> {
                        land(memory)
                        null
                    }
                    method.name == "commit" -> {
                        land(memory)
                        if (saves) land(disk)
                        saves
                    }
                    else -> self
                }
            } as SharedPreferences.Editor
        return self
    }

    val prefs: SharedPreferences =
        Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            when {
                method.name == "edit" -> editor()
                method.name == "getAll" -> HashMap(memory)
                method.name == "contains" -> memory.containsKey(args!![0] as String)
                method.name.startsWith("get") ->
                    when (val v = memory[args!![0] as String]) {
                        null -> args[1]
                        is Set<*> -> HashSet(v)
                        else -> v
                    }
                else -> null
            }
        } as SharedPreferences
}

/**
 * [this] screen's store with the hide and tombstone calls answered by [real] (a [RealStoreFiles] store); every other call
 * goes to the store below (call after every [overStore]).
 */
internal fun ChatViewModel.overRealHideStore(real: ZchatPreferences): ChatViewModel {
    val inner = storeOf(this)
    val routed =
        setOf(
            "hideMessage",
            "hideMessages",
            "unhideMessage",
            "getHiddenMessageIds",
            "markPendingRowDeleted",
            "getDeletedPendingRowIds",
        )
    val wrapped =
        Proxy.newProxyInstance(
            ZchatPreferences::class.java.classLoader,
            arrayOf(ZchatPreferences::class.java),
        ) { _, method, args ->
            try {
                method.invoke(if (method.name in routed) real else inner, *(args ?: emptyArray()))
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        } as ZchatPreferences
    PaymentHarness.setField(this, "zchatPreferences", wrapped)
    return this
}
