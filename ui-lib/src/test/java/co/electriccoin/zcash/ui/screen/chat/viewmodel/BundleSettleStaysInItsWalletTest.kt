package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptState
import co.electriccoin.zcash.ui.screen.chat.model.AutomaticSetupKind
import co.electriccoin.zcash.ui.screen.chat.model.HandshakePaidRecord
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ZC-1274 (ZC-2302 item 11, high; SPEC draft 3.2 section 2.6 "Where and under which claims": the settle runs after the
 * ledger pass, outside its fence; F8's rule that a wallet change ends the pass): the settle after a complete history pass
 * writes nothing for a wallet other than the pass's. When the wallet's stores change while the pass runs (another account
 * or another seed: `walletScopeGeneration` moves), the pass stops writing at once, and the settle after it must not lower
 * a marker, remove a paid record or write `settled` either: those stores now belong to the next wallet.
 *
 * Seeded on [LedgerWorld] by [BundleScene]: a KZ set proven not sent, its markers and paid records stamped. The wallet
 * changes right after the pass read its generation and the ledger (the store's generation moves there). The control shows
 * that the same seed is settled by the same pass when nothing changes. RED at cb0aef535: settleBundleSets runs after the
 * pass with no check of the pass's generation, so it settles the set into the next wallet's stores. Synthetic only.
 */
class BundleSettleStaysInItsWalletTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() = LedgerTests.setUp(sendScopes)

    @After
    fun tearDown() = LedgerTests.tearDown(sendScopes)

    private fun paidRecordsOfTheStamp(
        world: LedgerWorld,
        scene: BundleScene,
    ): Map<String, String> =
        listOf(AutomaticSetupKind.KEX, AutomaticSetupKind.ZBOOT)
            .map { HandshakePaidRecord.slot(it, PEER) }
            .mapNotNull { slot ->
                world.base.paidRecords[slot]
                    ?.takeIf { it.endsWith("|${scene.stamp}") }
                    ?.let { slot to it }
            }.toMap()

    @Test
    fun `control - with no wallet change the same pass settles the set`() =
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
            world.pass(vm, BundleScene.N + 500)
            assertTrue(
                "fixture: the seed is not settled by a complete pass",
                scene.entries().let { it.size == 2 && it.all(BundleEntries::settled) },
            )
        }

    @Test
    fun `a wallet change during the pass - the settle after it writes nothing into the next wallet's stores`() =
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
            val records = paidRecordsOfTheStamp(world, scene)
            assertEquals("fixture: the set's two paid records", 2, records.size)
            var moved = false
            world.ledger.afterMethod("all") {
                val inThePass =
                    Thread.currentThread().stackTrace.any {
                        it.methodName == "reconcileSendAttemptLedger" || it.className.contains("reconcileSendAttemptLedger")
                    }
                val justReadGeneration =
                    world.prefs.log
                        .lastOrNull()
                        ?.name == "walletScopeGeneration"
                if (!moved && inThePass && justReadGeneration) {
                    moved = true
                    world.prefs.generation++
                }
            }
            val callsBefore = world.ledger.calls.size

            world.pass(vm, BundleScene.N + 500)

            assertTrue("fixture: the wallet did not change inside the pass, right after it read its generation", moved)
            val calls = world.ledger.calls.drop(callsBefore)
            assertTrue("the settle wrote `settled` after the wallet changed: $calls", "markSettledPair" !in calls && "deletePair" !in calls)
            assertTrue("the settle wrote `settled` after the wallet changed", scene.entries().none(BundleEntries::settled))
            assertEquals("the settle lowered isOwnBootSent in the next wallet's store", true, world.base.ownBootSent[PEER])
            assertEquals("the settle cleared the identity marker in the next wallet's store", scene.relay, world.base.sentNostrBoot[PEER])
            assertEquals("the settle removed paid records in the next wallet's store", records, paidRecordsOfTheStamp(world, scene))
        }

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 127438)
    }
}
