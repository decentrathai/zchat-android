package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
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
 * ZC-2160 (register, medium, money; Fable residuals after ZC-2150..ZC-2157; owner rule W-101) — a first message to a new
 * contact waits for its funds with the KEX owed for it on disk (ZC-2001's state, nothing paid), and the user deletes it.
 * When the Delete's hide is not saved, the row's only stop is the stopped-row rewrite (commitPendingMessage) and, behind
 * it, the contact-level setup-withdrawn mark (ZC-2150, ZC-2157). That mark is no per-row stop:
 * - (a) it is not written for a contact whose owed KEX stands alone (a Reset's; owedKexIsLone);
 * - (b) it lifts on the user's next send or on the contact's next inbound message (userStartsSetupAgain, ZC-1366), and
 *   the next block's resume (resumeFundsWaitRows) pays the deleted row within its one-hour window;
 * - (d) it is not written when the delete cannot read the stored rows (the catch at the end of the delete).
 *
 * Wanted: a per-row stop that needs no contact mark: the Delete writes a durable tombstone for the row id first, and every
 * resume and block guard reads it. Each case ends in a restart, blocks and a new send or inbound message: nothing is paid
 * for the deleted row (not its message, not the KEX owed only for it), and a NEW message the user then sends to that
 * contact is paid exactly once. Message memos are encrypted, so a submit is told by its kind: over the whole test exactly
 * one submit carries a message (the new one) and at most one a KEX. Control: a saved delete meets the same oracle.
 *
 * The tombstone seam this test keeps on its disk ([Tombstones], by name so it compiles before it exists):
 * `ZchatPreferences.markPendingRowDeleted(rowId: String): Boolean` (a commit()ed write, true when saved) and
 * `ZchatPreferences.getDeletedPendingRowIds(): Set<String>`. Every other store call goes to [StoreFaults] over
 * [FundsConfirmingChat]. (c), every write failing on a full disk, has no deterministic per-row answer (the tombstone's
 * write fails too) and is not pinned here. Real ChatViewModel send, delete and block tick; every address, key and txid is
 * synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DeletedRowTombstoneStopsEveryPaymentTest {
    private val sendScopes = SendHarnessScopes()

    private companion object {
        const val PEER = "usyntheticzc2160rowtombstone0001"
        const val DELETED = "synthetic zc2160 deleted waiting words"
        const val NEW = "synthetic zc2160 new words after the delete"
        const val STORE_COMMIT_PENDING = "commitPendingMessage"
        const val STORE_GET_PENDING = "getPendingMessages"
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

    @Test
    fun `control - a saved delete pays nothing for the row, and a new message after the restart pays once`() =
        runBlocking {
            val faults = StoreFaults()
            val tombs = Tombstones()
            val (world, vm, rowId) = waitingFirstMessageOwingKex(PEER, DELETED, faults)
            vm.overTombstones(tombs)
            vm.hideMessage(rowId)
            val fresh = restartAndBlocks(world, vm, faults, tombs)
            assertEquals("fixture: a saved delete paid something: ${kinds(world)}", 0, world.seam.submits.get())
            newMessageAndBlocks(world, fresh)
            assertDeletedUnpaidAndNewPaidOnce(world, "fixture: a saved delete")
        }

    @Test
    fun `a - a lone-KEX contact's deleted row whose hide and stop fail is never paid, and a new message pays once`() =
        runBlocking {
            val faults = StoreFaults()
            val tombs = Tombstones()
            val (world, vm, rowId) = waitingFirstMessageOwingKex(PEER, DELETED, faults)
            // The owed KEX stands alone (a Reset's): a block may pay it, but never the deleted message.
            faults.reasons[PEER] = ZchatPreferences.KEX_OWED_REASON_RESET
            deleteWithHideAndStopFailing(faults, tombs, vm, rowId)
            val fresh = restartAndBlocks(world, vm, faults, tombs)
            assertDeletedRowUnpaid(world, "a lone-KEX contact, after the restart and blocks")
            newMessageAndBlocks(world, fresh)
            assertDeletedUnpaidAndNewPaidOnce(world, "a lone-KEX contact, after a new message")
        }

    @Test
    fun `b - the user's next send does not lift the stop of a deleted row whose hide and stop failed`() =
        runBlocking {
            val faults = StoreFaults()
            val tombs = Tombstones()
            val (world, vm, rowId) = waitingFirstMessageOwingKex(PEER, DELETED, faults)
            deleteWithHideAndStopFailing(faults, tombs, vm, rowId)
            val fresh = restartAndBlocks(world, vm, faults, tombs)
            assertEquals("after the restart and blocks something was paid: ${kinds(world)}", 0, world.seam.submits.get())
            newMessageAndBlocks(world, fresh)
            assertDeletedUnpaidAndNewPaidOnce(world, "the user's next send lifted the contact's setup-withdrawn mark")
        }

    @Test
    fun `b - the contact's inbound message does not lift the stop of a deleted row whose hide and stop failed`() =
        runBlocking {
            val faults = StoreFaults()
            val tombs = Tombstones()
            val (world, vm, rowId) = waitingFirstMessageOwingKex(PEER, DELETED, faults)
            deleteWithHideAndStopFailing(faults, tombs, vm, rowId)
            val fresh =
                world
                    .restart(vm)
                    .also(::canHideMessages)
                    .overStore(faults)
                    .overTombstones(tombs)
            world.plan = "Fundable"
            // What an inbound message from the contact writes (userStartsSetupAgain; ZC-1366, pinned by
            // WithdrawnSetupMarkLiftsOnAnyInboundMessageTest): the setup-withdrawn mark lifts.
            world.chat.prefs.setAutomaticSetupWithdrawn(PEER, false)
            blocks(world, fresh)
            assertEquals(
                "after the contact's inbound message lifted the setup-withdrawn mark, a block paid for the deleted row " +
                    "(${kinds(world)}; row on disk: ${world.row()?.status}; tombstoned: ${rowId in tombs.ids})",
                0,
                world.seam.submits.get(),
            )
            newMessageAndBlocks(world, fresh)
            assertDeletedUnpaidAndNewPaidOnce(world, "after the contact's inbound message and a new message")
        }

    @Test
    fun `d - a delete whose hide is not saved and whose row read throws pays nothing after the restart`() =
        runBlocking {
            val faults = StoreFaults()
            val tombs = Tombstones()
            val (world, vm, rowId) = waitingFirstMessageOwingKex(PEER, DELETED, faults)
            vm.overTombstones(tombs)
            faults.dropped += STORE_HIDE_MESSAGE
            faults.failing += STORE_GET_PENDING
            vm.hideMessage(rowId)
            faults.dropped.clear()
            faults.failing.clear()
            assertFalse("fixture: the unsaved hide reached the disk's hidden list", rowId in faults.hidden)
            val fresh = restartAndBlocks(world, vm, faults, tombs)
            assertEquals(
                "a block paid for a first message the user deleted while its hide was not saved and the delete's row read " +
                    "threw (${kinds(world)}; row on disk: ${world.row()?.status}; setup withdrawn: " +
                    "${world.chat.prefs.isAutomaticSetupWithdrawn(PEER)}; tombstoned: ${rowId in tombs.ids})",
                0,
                world.seam.submits.get(),
            )
            newMessageAndBlocks(world, fresh)
            assertDeletedUnpaidAndNewPaidOnce(world, "a delete whose row read threw, after a new message")
        }

    private fun deleteWithHideAndStopFailing(
        faults: StoreFaults,
        tombs: Tombstones,
        vm: ChatViewModel,
        rowId: String,
    ) {
        vm.overTombstones(tombs)
        // The hide does not reach the disk (hideMessage reports false), and the fallback's FAILED rewrite throws.
        faults.dropped += STORE_HIDE_MESSAGE
        faults.failing += STORE_COMMIT_PENDING
        vm.hideMessage(rowId)
        faults.dropped.clear()
        faults.failing.clear()
        assertFalse("fixture: the unsaved hide reached the disk's hidden list", rowId in faults.hidden)
    }

    private suspend fun restartAndBlocks(
        world: FundsConfirmingChat,
        vm: ChatViewModel,
        faults: StoreFaults,
        tombs: Tombstones,
    ): ChatViewModel {
        val fresh =
            world
                .restart(vm)
                .also(::canHideMessages)
                .overStore(faults)
                .overTombstones(tombs)
        world.plan = "Fundable"
        blocks(world, fresh)
        return fresh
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

    /** The user types and sends [NEW] to the contact (answering Pay when asked), then blocks come. */
    private suspend fun newMessageAndBlocks(
        world: FundsConfirmingChat,
        vm: ChatViewModel,
    ) {
        world.chat.typeAndSend(vm, NEW)
        if (world.chat.asked(vm)) vm.confirmPaidAction()
        world.paymentsSettled()
        blocks(world, vm)
    }

    /** Before the new message: no submit carried a message (the deleted row's); a lone KEX alone may be paid. */
    private fun assertDeletedRowUnpaid(
        world: FundsConfirmingChat,
        why: String,
    ) {
        assertEquals(
            "a payment carried the message the user deleted ($why; paid: ${kinds(world)}; row on disk: ${world.row()?.status})",
            0,
            kinds(world).count { it == MESSAGE_KIND },
        )
    }

    /**
     * After the new message: exactly one submit carried a message over the whole test (the new one; a second is the
     * deleted row's or a double payment) and at most one carried a KEX. Message memos are encrypted, so a submit is told
     * by its kind, not its text.
     */
    private fun assertDeletedUnpaidAndNewPaidOnce(
        world: FundsConfirmingChat,
        why: String,
    ) {
        val paid = kinds(world)
        assertEquals(
            "the deleted row was paid or the new message was not paid exactly once ($why; paid: $paid)",
            1,
            paid.count { it == MESSAGE_KIND },
        )
        assertTrue("a key exchange was paid more than once ($why; paid: $paid)", paid.count { it == KEX_KIND } <= 1)
    }

    /** What each submit paid for, in order: a KEX, or a message (any submit whose memos carry no KEX). */
    private fun kinds(world: FundsConfirmingChat): List<String> =
        world.funds.paid.toList().map { (uri, _) ->
            if (memosOf(uri).any { ZMSGProtocol.isKEXMessage(it) }) KEX_KIND else MESSAGE_KIND
        }

    private fun memosOf(uri: String): List<String> =
        Regex("""[?&]memo(?:\.\d+)?=([A-Za-z0-9_%=-]+)""")
            .findAll(uri)
            .mapNotNull { m ->
                runCatching {
                    val raw = URLDecoder.decode(m.groupValues[1], "UTF-8").trimEnd('=')
                    String(Base64.getUrlDecoder().decode(raw), Charsets.UTF_8)
                }.getOrNull()
            }.toList()
}

private const val KEX_KIND = "kex"
private const val MESSAGE_KIND = "message"

/**
 * ZC-2160: the per-row stop's durable store, kept across restarts like [StoreFaults.hidden]: the ids written by
 * `markPendingRowDeleted(rowId)` and answered by `getDeletedPendingRowIds()`.
 */
internal class Tombstones {
    val ids: MutableSet<String> = ConcurrentHashMap.newKeySet()
}

/** [this] screen's store with the ZC-2160 tombstone calls kept in [tombs] (call after every [overStore]). */
internal fun ChatViewModel.overTombstones(tombs: Tombstones): ChatViewModel {
    val inner = storeOf(this)
    val wrapped =
        Proxy.newProxyInstance(
            ZchatPreferences::class.java.classLoader,
            arrayOf(ZchatPreferences::class.java),
        ) { _, method, args ->
            when (method.name) {
                "markPendingRowDeleted" -> {
                    tombs.ids += args!![0] as String
                    if (method.returnType == java.lang.Boolean.TYPE) true else null
                }
                "getDeletedPendingRowIds" -> HashSet(tombs.ids)
                else ->
                    try {
                        method.invoke(inner, *(args ?: emptyArray()))
                    } catch (e: InvocationTargetException) {
                        throw e.targetException
                    }
            }
        } as ZchatPreferences
    PaymentHarness.setField(this, "zchatPreferences", wrapped)
    return this
}
