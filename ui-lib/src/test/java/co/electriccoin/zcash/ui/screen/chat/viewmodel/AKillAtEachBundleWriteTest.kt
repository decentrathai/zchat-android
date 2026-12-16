package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ZC-1274 test 25 (SPEC draft 3.2 sections 2.5 "Order of writes", 2.6 "States"; money-path rules 2 and 3): the process is
 * killed at each write of a one-transaction first contact, then starts again and lives through blocks, a chat open and
 * history passes. In every case no lone key exchange is ever paid, and the `bundle` mark is not cleared as delivered by
 * anything but a mined own KEX of its key or a complete exchange. Kills at: after the mark; inside step 4 after the set
 * and before the row's record; inside step 4 after the KEX paid record; between step 4 and the txids; between the set's
 * txid and the row's; and in the settle, before `settled` (then a later pass completes it).
 *
 * RED at 33e8269a7: no bundle exists, so the first write the classic path pays is a lone KEX. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AKillAtEachBundleWriteTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        BundleChat.resetProcess()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
        BundleChat.resetProcess()
    }

    /** Kills the send where [arm] says, restarts, lives through blocks and chat opens, and checks the money rules. */
    private suspend fun killedAt(
        label: String,
        arm: (BundleChat) -> Unit,
    ) {
        val world = BundleChat(PEER)
        val vm = world.screen()
        world.type(vm)
        assertEquals("$label: not the one-transaction question", BundleSeams.PAID_ACTION, world.questionAction(vm))
        arm(world)
        runCatching { world.pay(vm) }
        world.funds.beforeStored = null
        world.ledger.clearHooks()
        world.store.afterWrite.clear()

        val again = world.restart(vm)
        repeat(4) { world.block(again) }
        world.chatOpen(again)
        world.settled()

        assertTrue(
            "$label: a lone key exchange was paid: ${world.submittedUris().map(Zip321Request::kinds)}",
            world.submittedUris().none(Zip321Request::isLoneKex),
        )
        assertTrue(
            "$label: more than the one bundle was handed off: ${world.funds.stored.size}",
            world.funds.stored.size <= 1,
        )
        assertTrue("$label: the bundle mark was cleared as delivered", PEER in world.chat.kexOwed)
    }

    @Test
    fun `killed after the mark`() =
        runBlocking { killedAt("after the mark") { w -> w.store.afterWrite["setKexOwed"] = { killHere() } } }

    @Test
    fun `killed inside step 4 after the set and before the row's record`() =
        runBlocking { killedAt("after the set") { w -> w.ledger.afterMethod("beginPair") { killHere() } } }

    @Test
    fun `killed inside step 4 after the KEX paid record`() =
        runBlocking {
            killedAt("after the KEX paid record") { w ->
                w.store.afterWrite["setHandshakePaidRecord"] = { args -> if (args.getOrNull(0) == w.kexSlot()) killHere() }
            }
        }

    @Test
    fun `killed between step 4 and the txids`() =
        runBlocking { killedAt("before the txids") { w -> w.funds.beforeStored = { killHere() } } }

    @Test
    fun `killed between the set's txid and the row's`() =
        runBlocking { killedAt("between the txids") { w -> w.ledger.afterMethod("recordStoredPair") { killHere() } } }

    @Test
    fun `killed in the settle before settled, a later pass completes it`() =
        runBlocking {
            val world = bundleLedgerWorld(PEER)
            val vm = world.openVm()
            val scene =
                BundleScene(world)
                    .bind(vm)
                    .set(SendAttemptState.NOT_SENT)
                    .markers()
                    .mark()
                    .row(notSent = true)
            world.ledger.beforeMethod("markSettledPair") { killHere() }
            runCatching { world.pass(vm, BundleScene.N + 500) }
            world.ledger.clearHooks()
            world.restart()
            AutoSpendVm.setHistoryRead(true)
            val again = world.openVm()
            world.pass(again, BundleScene.N + 501)
            world.pass(again, BundleScene.N + 502)
            assertTrue(
                "the settle cut off before `settled` was not completed by a later pass: ${scene.entries().map(BundleEntries::settled)}",
                scene.entries().let { it.size == 2 && it.all(BundleEntries::settled) },
            )
            assertEquals("isOwnBootSent stayed up after the settle", false, world.base.ownBootSent[PEER] ?: false)
            assertTrue(
                "a paid record of this stamp stayed",
                world.base.paidRecords.values
                    .none { it.endsWith("|${scene.stamp}") },
            )
            world.everyAutomaticKexTrigger(again, BundleScene.N + 503)
            assertEquals("a trigger after the settle paid something by itself", 0, world.seam.stored.size)
        }

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 127425)
    }
}
