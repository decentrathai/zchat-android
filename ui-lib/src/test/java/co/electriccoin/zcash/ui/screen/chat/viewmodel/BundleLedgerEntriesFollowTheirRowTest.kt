package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptState
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ZC-1274 test 32 (SPEC draft 3.2 section 2.6 "Entries", "The set ends only as a set", the "States" table), for KZ and K:
 * - a relay-key rotation while the set stands: the ZBOOT entry is not deleted alone by the "identity moved on" rule
 *   (ZC-2279; the control beside it shows the same pass deletes a classic ZBOOT entry of the same moved identity, so the
 *   rule is reached on this seed);
 * - Reset encryption deletes the set as a pair (`deletePair`);
 * - a set proven not sent shows no "Key exchange not sent" notice (the row's Retry is the only offer);
 * - a mined set is kept MINED (deleted when deep, today's rule) and its markers stay (GUARD: green at 33e8269a7 once seeded).
 *
 * Seeded on [LedgerWorld] by [BundleScene]. RED at 33e8269a7: the rotation deletes the ZBOOT entry alone, Reset has no
 * pair delete, and a NOT_SENT KEX entry draws the notice. The remaining rows of the table are pinned by tests 25-31 and 33
 * (named there). Synthetic only.
 */
class BundleLedgerEntriesFollowTheirRowTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() = LedgerTests.setUp(sendScopes)

    @After
    fun tearDown() = LedgerTests.tearDown(sendScopes)

    @Test
    fun `a relay-key rotation while the set stands does not delete the ZBOOT entry alone`() =
        runBlocking {
            val world = bundleLedgerWorld(PEER)
            val vm = world.openVm()
            val scene =
                BundleScene(world)
                    .bind(vm)
                    .set(SendAttemptState.LIVE, zbootIdentity = MOVED_IDENTITY, accountHash = world.accountHash())
                    .markers()
                    .mark()
                    .row(notSent = false)
            world.wallet.txs = listOf(listedUnmined())
            world.pass(vm, BundleScene.N + 3)
            world.pass(vm, BundleScene.N + 4)
            assertNotNull("the KEX partner is gone", scene.kexEntry())
            assertNotNull("the rotation deleted the ZBOOT entry alone while its KEX partner stands", scene.zbootEntry())
        }

    /** Control, green before and after: the same pass on the same seed drops a classic ZBOOT entry of the moved identity. */
    @Test
    fun `control - a classic ZBOOT entry of the moved identity is deleted by the same pass`() =
        runBlocking {
            val world = bundleLedgerWorld(PEER)
            val vm = world.openVm()
            val txid = SendAttemptHarness.txId(BundleScene.TXID_NUMBER)
            world.ledger.put(
                BundleEntries
                    .entry(
                        co.electriccoin.zcash.ui.common.sendattempt.SendAttemptKind.ZBOOT,
                        PEER,
                        MOVED_IDENTITY,
                        "pending_classic_zboot",
                        System.currentTimeMillis() - 7_200_000L,
                        "KZ",
                        txIds = listOf(txid),
                        expiry = BundleScene.N + 120,
                        attemptHeight = BundleScene.N,
                        accountHash = world.accountHash(),
                    ).copy(reason = null, payload = null),
            )
            world.wallet.txs = listOf(listedUnmined())
            world.pass(vm, BundleScene.N + 3)
            world.pass(vm, BundleScene.N + 4)
            assertTrue("fixture: the pass does not reach the identity rule on this seed", world.ledger.of("ZBOOT").isEmpty())
        }

    private fun listedUnmined() =
        SendAttemptHarness.ChainTx(BundleScene.TXID_NUMBER, PEER, null, null, BundleScene.N + 120, amount = 1_000L)

    @Test
    fun `Reset encryption deletes the set as a pair, for KZ and K`() =
        runBlocking {
            for (shape in listOf("KZ", "K")) {
                LedgerProcess.reset()
                val world = bundleLedgerWorld(PEER)
                // ZC-2318: a store that keeps the Reset's own records (the owed KEX's account and reason, the ZBOOT
                // allowance's account), so the Reset is a confirmed one (a refused write keeps the set, ZC-2302 item 10).
                world.prefs.keepsResetRecords = true
                val vm = world.openVm()
                val scene =
                    BundleScene(world, shape)
                        .bind(vm)
                        .set(SendAttemptState.NOT_SENT)
                        .markers()
                        .mark()
                        .row(notSent = true)
                vm.resetSecureSession(PEER)
                HandshakeHarness.awaitIdle(vm)
                if (world.question(vm) != null) vm.confirmPaidAction()
                HandshakeHarness.awaitIdle(vm)
                assertTrue("$shape: Reset left an entry of the set: ${scene.entries()}", scene.entries().isEmpty())
                val deletes = world.ledger.calls.count { it == "deletePair" || it == "delete" }
                if (shape == "KZ") {
                    assertTrue(
                        "$shape: Reset did not delete the set as a pair: ${world.ledger.calls}",
                        "deletePair" in world.ledger.calls,
                    )
                }
                assertTrue("$shape: Reset deleted the set in $deletes writes", deletes >= 1)
            }
        }

    @Test
    fun `a set proven not sent shows no notice, for KZ and K`() =
        runBlocking {
            for (shape in listOf("KZ", "K")) {
                LedgerProcess.reset()
                val world = bundleLedgerWorld(PEER)
                val vm = world.openVm()
                BundleScene(world, shape)
                    .bind(vm)
                    .set(SendAttemptState.NOT_SENT)
                    .markers()
                    .mark()
                    .row(notSent = true)
                world.pass(vm, BundleScene.N + 500)
                world.pass(vm, BundleScene.N + 501)
                assertTrue("$shape: a bundle proven not sent drew the \"Key exchange not sent\" notice", world.notice(vm).isEmpty())
            }
        }

    @Test
    fun `a mined set stays MINED with its markers, for KZ and K`() =
        runBlocking {
            for (shape in listOf("KZ", "K")) {
                LedgerProcess.reset()
                val world = bundleLedgerWorld(PEER)
                val vm = world.openVm()
                val scene =
                    BundleScene(world, shape)
                        .bind(vm)
                        .set(SendAttemptState.MINED, minedHeight = BundleScene.N + 2)
                        .markers()
                        .mark()
                        .row(notSent = false)
                world.wallet.txs =
                    listOf(SendAttemptHarness.ChainTx(BundleScene.TXID_NUMBER, PEER, null, BundleScene.N + 2, null, amount = 1_000L))
                world.pass(vm, BundleScene.N + 5)
                assertTrue(
                    "$shape: a mined set did not stay MINED: ${scene.entries()}",
                    scene.entries().isNotEmpty() && scene.entries().all { it.state == "MINED" },
                )
                assertEquals("$shape: a mined set lost isOwnBootSent", true, world.base.ownBootSent[PEER])
                assertTrue("$shape: the mined set is not BUNDLE entries any more", scene.entries().all(BundleEntries::isBundle))
            }
        }

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 127432)

        /** A relay identity that is not ours any more (the key rotated after the set was begun). */
        val MOVED_IDENTITY = "ab".repeat(32)
    }
}
