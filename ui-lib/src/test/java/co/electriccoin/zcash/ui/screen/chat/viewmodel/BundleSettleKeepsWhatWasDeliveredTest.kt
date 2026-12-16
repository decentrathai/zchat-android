package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptRules
import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptState
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ZC-1274 test 27 (SPEC draft 3.2 section 2.6 "Entries" 3 and 4, "The settle"; money-path rule 3): the settle of a set proven
 * not sent clears only what it can show is this attempt's and was delivered by nothing else.
 * - Path A: our identity was re-delivered over the relays (`deliveredByRelay`), then the set is proven not sent: the
 *   identity marker is kept and no second ZBOOT is paid; isOwnBootSent goes down, the paid records of the stamp go, and
 *   `settled` is written.
 * - Path B (ZC-2279, written with the implementer's internals): a set with no txid becomes MINED when a mined own KEX of
 *   its key is read (no marker cleared, no second KEX at chat open); a mined transaction that does not carry that KEX is
 *   no candidate and does not delay "not sent" past the anchor rule; and a no-txid set is not sent only by the anchor rule
 *   (156 blocks from NU7), not at 130 and not by the no-id fast path. The wallet lists a transaction in both, so the pass
 *   judges the no-txid entry, and the entries carry the account the pass reads (the last assertion of the anchor case shows
 *   it was judged).
 * - A K set settles with its one entry. The ZBOOT partner is not deleted alone when the exchange completes another way
 *   (GUARD: green at 33e8269a7, where nothing deletes the pair; must stay green once the settle deletes it).
 * - After a settle in a Shielded chat a chat open pays no key exchange.
 *
 * Seeded on [LedgerWorld] by [BundleScene] (seams 4-7). RED at 33e8269a7: nothing settles a BUNDLE set, the no-id rule proves
 * a no-txid entry not sent within two passes, and a mined own KEX does not settle a no-txid entry. Synthetic only.
 */
class BundleSettleKeepsWhatWasDeliveredTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() = LedgerTests.setUp(sendScopes)

    @After
    fun tearDown() = LedgerTests.tearDown(sendScopes)

    @Test
    fun `path A - an identity re-delivered over the relays keeps its marker when the set is proven not sent`() =
        runBlocking {
            val world = bundleLedgerWorld(PEER)
            val vm = world.openVm()
            val scene =
                BundleScene(world)
                    .bind(vm)
                    .set(SendAttemptState.NOT_SENT, deliveredByRelay = true)
                    .markers()
                    .mark()
                    .row(notSent = true)

            world.pass(vm, BundleScene.N + 500)

            assertTrue(
                "the set was not settled: ${scene.entries().map(BundleEntries::settled)}",
                scene.entries().all(BundleEntries::settled),
            )
            assertEquals("the identity delivered over the relays lost its marker", scene.relay, world.base.sentNostrBoot[PEER])
            assertEquals("isOwnBootSent stayed up", false, world.base.ownBootSent[PEER] ?: false)
            assertTrue(
                "a paid record of the stamp stayed",
                world.base.paidRecords.values
                    .none { it.endsWith("|${scene.stamp}") },
            )
            world.sendZboot(vm)
            world.chatOpen(vm)
            assertEquals("a second ZBOOT or a KEX was paid after the settle", 0, world.seam.stored.size)
        }

    @Test
    fun `path B - a no-txid set becomes MINED on a mined own KEX of its key, and nothing is cleared or paid again`() =
        runBlocking {
            val world = bundleLedgerWorld(PEER)
            val vm = world.openVm()
            val scene =
                BundleScene(world, shape = "K")
                    .bind(vm)
                    .set(SendAttemptState.LIVE, txIds = emptyList(), accountHash = world.accountHash())
                    .markers()
                    .mark()
                    .row(notSent = false, txIds = emptyList())
            world.wallet.txs = listOf(scene.minedOwnKex(BundleScene.N + 5))

            world.pass(vm, BundleScene.N + 6)
            world.pass(vm, BundleScene.N + 7)

            assertEquals("a mined own KEX of the set's key did not make it MINED", "MINED", scene.kexEntry()?.state)
            assertEquals("isOwnBootSent was cleared", true, world.base.ownBootSent[PEER])
            world.chatOpen(vm)
            world.blockTick(vm, BundleScene.N + 8)
            assertEquals("a second KEX was paid", 0, world.seam.stored.size)
        }

    @Test
    fun `path B - a mined unrelated payment is no candidate, and a no-txid set is not sent only by the 156-block anchor rule`() =
        runBlocking {
            val world = bundleLedgerWorld(PEER)
            val vm = world.openVm()
            val scene =
                BundleScene(world, shape = "K")
                    .bind(vm)
                    .set(SendAttemptState.LIVE, txIds = emptyList(), accountHash = world.accountHash())
                    .markers()
                    .mark()
                    .row(notSent = false, txIds = emptyList())
            val window = SendAttemptRules.window(BundleScene.N, legacy = false)
            assertEquals("fixture: the window from NU7 on", 156L, window)
            world.wallet.txs = listOf(scene.minedUnrelated(BundleScene.N + 2))

            world.pass(vm, BundleScene.N + 3)
            world.pass(vm, BundleScene.N + 4)
            assertEquals("the no-id fast path proved a no-txid bundle entry not sent", "LIVE", scene.kexEntry()?.state)
            world.pass(vm, BundleScene.N + 130)
            world.pass(vm, BundleScene.N + 131)
            assertEquals("a no-txid bundle entry was proven not sent before the anchor window", "LIVE", scene.kexEntry()?.state)
            world.pass(vm, BundleScene.N + window + 20)
            world.pass(vm, BundleScene.N + window + 21)
            assertEquals("past the anchor window the no-txid entry is not proven not sent", "NOT_SENT", scene.kexEntry()?.state)
            assertTrue("a K set did not settle with its one entry", scene.kexEntry()?.let(BundleEntries::settled) == true)
        }

    @Test
    fun `a K set proven not sent settles with its one entry`() =
        runBlocking {
            val world = bundleLedgerWorld(PEER)
            val vm = world.openVm()
            val scene =
                BundleScene(world, shape = "K")
                    .bind(vm)
                    .set(SendAttemptState.NOT_SENT)
                    .markers()
                    .mark()
                    .row(notSent = true)
            world.pass(vm, BundleScene.N + 500)
            assertTrue("the K set was not settled", scene.kexEntry()?.let(BundleEntries::settled) == true)
            assertEquals(false, world.base.ownBootSent[PEER] ?: false)
            world.chatOpen(vm)
            assertEquals("a chat open in a Shielded chat paid a key exchange after the settle", 0, world.seam.stored.size)
        }

    @Test
    fun `the ZBOOT partner is never deleted alone when the exchange completes another way`() =
        runBlocking {
            val world = bundleLedgerWorld(PEER, exchangeComplete = true)
            val vm = world.openVm()
            val scene =
                BundleScene(world)
                    .bind(vm)
                    .set(SendAttemptState.NOT_SENT)
                    .markers()
                    .mark()
                    .row(notSent = true)
            world.pass(vm, BundleScene.N + 500)
            world.pass(vm, BundleScene.N + 501)
            val left = scene.entries().map { it.kind }.sorted()
            assertTrue("one entry of the set was deleted without its partner: $left", left.isEmpty() || left == listOf("KEX", "ZBOOT"))
            if (left.isEmpty()) {
                val calls = world.ledger.calls.toList()
                assertTrue(
                    "the set was deleted without being settled first: $calls",
                    calls.indexOf("markSettledPair") in 0 until calls.indexOf("deletePair"),
                )
            }
        }

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 127427)
    }
}
