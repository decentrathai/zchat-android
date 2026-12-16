package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptState
import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ZC-1274 test 28 (SPEC draft 3.2 section 2.6 "The settle" and "Where deliveredByRelay is written"): the settle runs on
 * every complete pass under a `tryLock` of the shape's claims; busy, it is repeated by the next pass. Steps 1-3 are skipped
 * for good once `settled` is written, so a marker a later free relay delivery wrote is never cleared (GUARD: green at
 * 33e8269a7, where nothing clears it). With the relay-copy
 * marks store not ready the identity marker is kept. A relay delivery of our identity while a BUNDLE ZBOOT entry stands
 * writes `deliveredByRelay` on it and deletes nothing. At Retry and at Delete the settle runs inside the caller's claims
 * (it does not skip itself), and the Retry goes on only once `settled` is written.
 *
 * Seeded on [LedgerWorld] by [BundleScene]. RED at 33e8269a7: there is no settle and no `deliveredByRelay`, and a relay
 * delivery deletes the NOT_SENT ZBOOT entry (`settleDelivered`). Not covered here: the announceRotationOverNostr and
 * repair-callback sites of `deliveredByRelay` and their refused-flag-write case (reported to the orchestrator).
 * Synthetic only.
 */
class BundleSettleRunsOnceTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() = LedgerTests.setUp(sendScopes)

    @After
    fun tearDown() {
        NostrChatBridge.unregisterPublisher()
        LedgerTests.tearDown(sendScopes)
    }

    @Test
    fun `claim busy - the settle waits for a later pass, then completes`() =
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
            val claim = BundleScene.claim(PEER)
            assertTrue("fixture: the claim could not be held", claim.tryLock())
            try {
                world.pass(vm, BundleScene.N + 500)
                assertTrue("the settle ran although its claim was busy", scene.entries().none(BundleEntries::settled))
                assertEquals("a marker was cleared under a busy claim", true, world.base.ownBootSent[PEER])
            } finally {
                claim.unlock()
            }
            world.pass(vm, BundleScene.N + 501)
            assertTrue("the next pass did not complete the settle", scene.entries().let { it.size == 2 && it.all(BundleEntries::settled) })
        }

    @Test
    fun `after settled, a marker a later free relay delivery wrote is never cleared`() =
        runBlocking {
            val world = bundleLedgerWorld(PEER)
            val vm = world.openVm()
            val scene =
                BundleScene(world)
                    .bind(vm)
                    .set(SendAttemptState.NOT_SENT, settled = true)
                    .mark()
                    .row(notSent = true)
            world.base.sentNostrBoot[PEER] = scene.relay
            world.base.ownBootSent[PEER] = true
            repeat(3) { world.pass(vm, BundleScene.N + 500 + it) }
            assertEquals("a settled set cleared a marker written after it", scene.relay, world.base.sentNostrBoot[PEER])
            assertEquals("a settled set lowered isOwnBootSent again", true, world.base.ownBootSent[PEER])
            assertTrue("fixture: the settled set must stay NOT_SENT for its row's Retry", scene.entries().size == 2)
        }

    @Test
    fun `marks store not ready - the identity marker is kept, the rest settles`() =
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
            world.prefs.unreadable = setOf("getRelayCopyMark", "getRelayCopyMarkSlots")
            world.pass(vm, BundleScene.N + 500)
            world.prefs.unreadable = emptySet()
            assertEquals("the identity marker was cleared while the marks store was not ready", scene.relay, world.base.sentNostrBoot[PEER])
            assertTrue("the rest of the settle did not run", scene.entries().all(BundleEntries::settled))
        }

    @Test
    fun `a relay delivery of our identity writes deliveredByRelay on the standing ZBOOT entry and deletes nothing`() =
        runBlocking {
            val world = bundleLedgerWorld(PEER, exchangeComplete = true)
            world.prefs.peerNostr[PEER] = "ef".repeat(32)
            NostrChatBridge.registerPublisher { _, _ -> NostrChatBridge.PublishResult(1, "synthetic-zc1274-relay") }
            val vm = world.openVm()
            val scene =
                BundleScene(world)
                    .bind(vm)
                    .set(SendAttemptState.NOT_SENT)
                    .markers()
                    .mark()
                    .row(notSent = true)
            world.base.sentNostrBoot.remove(PEER)
            world.sendZboot(vm)
            val zboot = scene.zbootEntry()
            assertNotNull("a relay delivery deleted the BUNDLE ZBOOT entry", zboot)
            assertTrue("the relay delivery did not write deliveredByRelay", BundleEntries.deliveredByRelay(zboot!!))
            assertNotNull("the KEX partner was deleted", scene.kexEntry())
        }

    @Test
    fun `at Delete the settle runs inside the caller's claims, settles first and then deletes the set`() =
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
            canHideMessages(vm)
            PaymentHarness.loadPendingMessagesFromPrefs(vm)
            vm.hideMessage(scene.rowId)
            HandshakeHarness.awaitIdle(vm)
            val calls = world.ledger.calls.toList()
            assertTrue("Delete did not settle the set first: $calls", "markSettledPair" in calls)
            assertTrue("Delete did not delete the settled set: ${scene.entries()}", scene.entries().isEmpty())
            assertTrue(
                "the set was deleted before it was settled: $calls",
                calls.indexOf("markSettledPair") < calls.lastIndexOf("deletePair"),
            )
        }

    @Test
    fun `at Retry the settle runs inside the caller's claims and the Retry waits for settled`() =
        runBlocking {
            val world = bundleLedgerWorld(PEER)
            // ZC-2288: the Retry is priced and built as one Ironwood transaction, so its new attempt can reach beginPair.
            world.seam.ironwoodProposals = true
            val vm = world.openVm()
            val scene =
                BundleScene(world)
                    .bind(vm)
                    .set(SendAttemptState.NOT_SENT)
                    .markers()
                    .mark()
                    .row(notSent = true)
            // ZC-2288: the row is a plain typed first message, as a bundle row is: the default amount, and its INIT not sent.
            // The store keeps the cost notice read (a Pay marks it; this store does not keep that flag).
            world.prefs.rows[scene.rowId] = scene.storedRow()!!.copy(sendAmountZatoshi = 1_000L)
            PaymentHarness.setField(
                vm,
                "zchatPreferences",
                interceptRelayIdentityStore(
                    world.prefs.proxy,
                    mapOf(
                        "needsConversationInit" to { _ -> true },
                        "hasAcknowledgedMessageCost" to { _ -> true },
                        // The bundle's owed reason (this store answers its read, not its write).
                        "setKexOwedReason" to { a ->
                            val (peer, reason) = a!![0] as String to a[1] as String?
                            if (reason == null) world.prefs.kexOwedReason.remove(peer) else world.prefs.kexOwedReason[peer] = reason
                            true
                        },
                    ),
                ),
            )
            // ZC-2288: the wallet can pay the one transaction (a view model built here has no plan check: it fails closed).
            PaymentHarness.setField(
                vm,
                "firstMessagePlanCheck",
                co.electriccoin.zcash.ui.screen.chat.model.FirstMessagePlanCheck { _, _, _ ->
                    co.electriccoin.zcash.ui.screen.chat.model.FirstMessagePlan.Fundable
                },
            )
            PaymentHarness.loadPendingMessagesFromPrefs(vm)
            world.ledger.beforeMethod("markSettledPair") {
                throw co.electriccoin.zcash.ui.common.sendattempt
                    .LedgerWriteFailedException("test")
            }
            vm.retryMessage(PEER, scene.rowId)
            HandshakeHarness.awaitIdle(vm)
            if (world.question(vm) != null) vm.confirmPaidAction()
            HandshakeHarness.awaitIdle(vm)
            assertTrue("the Retry did not try to settle first", "markSettledPair" in world.ledger.calls)
            assertEquals("the Retry went on although `settled` could not be written", 0, world.seam.proposals.get())

            world.ledger.clearHooks()
            vm.retryMessage(PEER, scene.rowId)
            HandshakeHarness.awaitIdle(vm)
            // ZC-2288: the settled Retry is asked its one-transaction price; Pay sends it.
            assertEquals(
                "fixture: the Retry was not asked as one transaction: ${HandshakeHarness.sendMessageState(vm)}",
                BundleSeams.PAID_ACTION,
                world.question(vm),
            )
            vm.confirmPaidAction()
            HandshakeHarness.awaitIdle(vm)
            val calls = world.ledger.calls.toList()
            assertTrue(
                "the settle skipped itself inside the Retry's claims: $calls (${HandshakeHarness.sendMessageState(vm)})",
                calls.lastIndexOf("markSettledPair") in 0 until calls.lastIndexOf("beginPair"),
            )
        }

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 127428)
    }
}
