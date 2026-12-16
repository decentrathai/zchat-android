package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.URLDecoder
import java.util.Base64

/**
 * ZC-2170 (register, medium, money; Fable's review of 2014ea9ec, ZC-2160) — the tombstone stops every payment of a deleted
 * row, but nothing ends the row:
 * - a tombstoned row still on disk as waiting (its hide was not saved and its stopped-row rewrite failed) is skipped by
 *   every resume, forever: it stays "waiting" with its accepted price, and while it does, firstMessageOwnsKex counts it as
 *   the contact's first message that owns the KEX, so no bootstrap pays the contact's key exchange again;
 * - Fable also asked whether a row whose hide was not saved but whose stop was (a stopped FAILED row, "Not sent" after a
 *   restart) keeps its tombstone through the user's Retry, so that no resume pays the retried message. At 2014ea9ec it
 *   does not: Retry, a restart and funds pay it exactly once (laptop run 18 Nov, both cases green). Those two cases stay
 *   here as guards, so that the fix for the first point (ending tombstoned rows) does not end or block a row the user
 *   retried and paid for.
 *
 * Wanted:
 * - after the restart and blocks the tombstoned row has ended: removed, or stopped (not pending, no accepted price), and
 *   ChatViewModel.firstMessageOwnsKex(peer) no longer answers true for it (RED at 2014ea9ec);
 * - guard: Retry of the "Not sent" row, with funds or with the funds still confirming, then a restart and funds: the
 *   message is paid exactly once.
 *
 * Real ChatViewModel send, delete, Retry and block tick over [FundsConfirmingChat] with [StoreFaults]; the tombstones are kept
 * on a disk of their own ([Tombstones]). Every address, key and txid is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TombstonedRowEndsAndItsRetryPaysOnceTest {
    private val sendScopes = SendHarnessScopes()

    private companion object {
        const val PEER = "usyntheticzc2170tombstonedrow001"
        const val TYPED = "synthetic zc2170 words deleted then retried"
        const val STORE_COMMIT_PENDING = "commitPendingMessage"
        const val OWNS_KEX = "firstMessageOwnsKex"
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

    @Test
    fun `a tombstoned row left waiting on disk ends after the restart and no longer holds its contact's key exchange`() =
        runBlocking {
            val faults = StoreFaults()
            val tombs = Tombstones()
            val (world, vm, rowId) = waitingFirstMessageOwingKex(PEER, TYPED, faults)
            vm.overTombstones(tombs)
            // The hide is not saved and the stopped-row rewrite throws: the row stays on disk as waiting, tombstoned.
            faults.dropped += STORE_HIDE_MESSAGE
            faults.failing += STORE_COMMIT_PENDING
            vm.hideMessage(rowId)
            faults.dropped.clear()
            faults.failing.clear()
            assertTrue("fixture: the delete wrote no tombstone", rowId in tombs.ids)
            val fresh = restart(world, vm, faults, tombs)
            world.plan = "Fundable"
            blocks(world, fresh)
            assertEquals("fixture: something was paid for the deleted row (${kinds(world)})", 0, kinds(world).count { it == MESSAGE })
            val row = world.row()?.takeIf { it.id == rowId }
            assertTrue(
                "a tombstoned row is still on disk waiting after the restart and ${BLOCKS_AFTER_DELETE} blocks (status " +
                    "${row?.status}, pending ${row?.isPending}, accepted price kept ${row?.acceptedPriceZatoshi != null}): " +
                    "every resume skips it and nothing ever ends it",
                row == null || (!row.isPending && row.acceptedPriceZatoshi == null),
            )
            assertFalse(
                "the contact's bootstrap key exchange is held forever: firstMessageOwnsKex still counts the deleted, " +
                    "tombstoned row as the first message that pays it",
                ownsKex(fresh, PEER),
            )
        }

    @Test
    fun `a Retry of a not-sent row whose id is tombstoned, while its funds confirm, pays exactly once after a restart`() =
        runBlocking { retryOfTombstonedRow(fundsAtRetry = false) }

    @Test
    fun `a Retry of a not-sent row whose id is tombstoned, with funds, pays exactly once over a restart`() =
        runBlocking { retryOfTombstonedRow(fundsAtRetry = true) }

    /**
     * A first message whose KEX build failed stands FAILED with nothing paid (firstMessageFailedInItsKex); the user deletes
     * it and the hide is not saved, so the row stays on disk stopped (FAILED, no price) and tombstoned. After a restart it is
     * "Not sent"; the user taps Retry and accepts, with the funds [fundsAtRetry] or still confirming; the process ends; then
     * blocks come with funds. The retried message is paid exactly once.
     */
    private suspend fun retryOfTombstonedRow(fundsAtRetry: Boolean) {
        val faults = StoreFaults()
        val tombs = Tombstones()
        val world = FundsConfirmingChat(PEER).apply { plan = "Fundable" }
        val (vm, rowId) = firstMessageFailedInItsKex(world, TYPED)
        vm.overStore(faults).overTombstones(tombs)
        faults.dropped += STORE_HIDE_MESSAGE
        vm.hideMessage(rowId)
        faults.dropped.clear()
        assertTrue("fixture: the delete wrote no tombstone", rowId in tombs.ids)
        assertEquals("fixture: the stopped row is not FAILED on disk", MessageStatus.FAILED.name, world.row()?.status)
        assertEquals("fixture: the delete paid something", 0, world.seam.submits.get())
        world.plan = if (fundsAtRetry) "Fundable" else "WaitForFunds"
        val screen = restart(world, vm, faults, tombs)
        assertNotNull(
            "fixture: after the restart the not-sent row is not on screen for its Retry (on disk ${world.row()?.status})",
            world.shown(screen, rowId),
        )
        val accepted = screen.retryMessage(PEER, rowId)
        if (world.chat.asked(screen)) screen.confirmPaidAction()
        world.paymentsSettled()
        assertTrue("fixture: Retry was refused (${HandshakeHarness.sendMessageState(screen)})", accepted)
        val fresh = restart(world, screen, faults, tombs)
        world.plan = "Fundable"
        blocks(world, fresh)
        blocks(world, fresh)
        val paid = kinds(world)
        assertEquals(
            "the message the user retried and paid for was not paid exactly once after the restart and funds " +
                "(funds at the Retry: $fundsAtRetry; paid: $paid; row on disk: " +
                "${world.row()?.let { "same id ${it.id == rowId}, ${it.status}, pending ${it.isPending}" }}; " +
                "retried id tombstoned: ${rowId in tombs.ids})",
            1,
            paid.count { it == MESSAGE },
        )
        assertTrue("a key exchange was paid more than once (paid: $paid)", paid.count { it == KEX } <= 1)
    }

    private suspend fun restart(
        world: FundsConfirmingChat,
        vm: ChatViewModel,
        faults: StoreFaults,
        tombs: Tombstones,
    ): ChatViewModel =
        world
            .restart(vm)
            .also(::canHideMessages)
            .overStore(faults)
            .overTombstones(tombs)

    private suspend fun blocks(
        world: FundsConfirmingChat,
        vm: ChatViewModel,
    ) {
        repeat(BLOCKS_AFTER_DELETE) {
            world.block(vm)
            world.paymentsSettled()
        }
    }

    private fun ownsKex(
        vm: ChatViewModel,
        peer: String,
    ): Boolean =
        ChatViewModel::class.java
            .getDeclaredMethod(OWNS_KEX, String::class.java)
            .apply { isAccessible = true }
            .invoke(vm, peer) as Boolean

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
