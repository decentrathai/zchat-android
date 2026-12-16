package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptEntry
import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptKind
import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptState
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ZC-1274 test 33 (SPEC draft 3.2 section 2.5 "One predicate for a second typed message", 2.6 "States" last column): one
 * predicate, `FirstContactBundle.holdFor(rows, entries, mode, exchangeComplete)` (seam 1), answers every state; it is null
 * when the row is mined, when there is none, in Open, and whenever the exchange is complete. At its call sites: a second
 * Shielded message typed after the hand-off is refused before any question and nothing is built; a queued Tunnel text is
 * not refused (GUARD: green at 33e8269a7). While the set stands, no chat open, block or forced bootstrap builds a separate KEX or ZBOOT (GUARD part:
 * the ledger gate already answers Pending for the same key at 33e8269a7).
 *
 * RED at 33e8269a7: `FirstContactBundle` does not exist, and a second message after the first contact is paid as usual.
 * Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SecondMessageMeetsOnePredicateTest {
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

    private val rowId = "pending_zc1274_hold"
    private val stamp = 1_000_000L

    private fun row(
        status: MessageStatus,
        pending: Boolean,
        submitted: Boolean,
        accepted: Boolean = false,
        txIds: List<String> = emptyList(),
    ): ZchatPreferences.PendingMessageData =
        BundleSeams.asBundleRow(
            ZchatPreferences.PendingMessageData(
                id = rowId,
                text = "synthetic hold row",
                timestampMillis = stamp,
                peerAddress = PEER,
                isPending = pending,
                status = status.name,
                sendAmountZatoshi = 1_000L,
                submitTracked = true,
                submitStartedAtMillis = if (submitted) stamp else null,
                submittedTxIds = txIds,
                acceptedPriceZatoshi = if (accepted) 29_000L else null,
            ),
            "KZ",
        )

    private fun set(
        state: SendAttemptState,
        txIds: List<String>,
        settled: Boolean = false,
    ): List<SendAttemptEntry> =
        listOf(SendAttemptKind.KEX to "synthetic-e2e", SendAttemptKind.ZBOOT to "synthetic-relay").map { (kind, identity) ->
            BundleEntries.entry(
                kind,
                PEER,
                identity,
                rowId,
                stamp,
                "KZ",
                state = state,
                txIds = txIds,
                expiry = 3_000_120L,
                settled = settled,
            )
        }

    @Test
    fun `holdFor answers every state of the table, and null when the exchange is complete`() {
        val tx = listOf(SendAttemptHarness.txId(9_950))
        val cases =
            listOf(
                Triple(
                    "waiting for funds",
                    listOf(row(MessageStatus.SENDING, pending = true, submitted = false, accepted = true)),
                    emptyList<SendAttemptEntry>(),
                ) to "NOT_GONE_YET",
                Triple(
                    "build running",
                    listOf(row(MessageStatus.SENDING, pending = true, submitted = false)),
                    emptyList<SendAttemptEntry>(),
                ) to "NOT_GONE_YET",
                Triple(
                    "stopped before submit",
                    listOf(row(MessageStatus.FAILED, pending = false, submitted = false)),
                    emptyList<SendAttemptEntry>(),
                ) to "RETRY_OR_DELETE",
                Triple(
                    "killed inside step 4",
                    listOf(row(MessageStatus.FAILED, pending = false, submitted = false)),
                    set(SendAttemptState.LIVE, emptyList()),
                ) to "STILL_BEING_CHECKED",
                Triple(
                    "killed before the txids",
                    listOf(row(MessageStatus.SENDING, pending = true, submitted = true)),
                    set(SendAttemptState.LIVE, emptyList()),
                ) to "STILL_BEING_CHECKED",
                Triple(
                    "handed off",
                    listOf(row(MessageStatus.SENDING, pending = true, submitted = true, txIds = tx)),
                    set(SendAttemptState.LIVE, tx),
                ) to "STILL_GOING_OUT",
                Triple(
                    "proven not sent",
                    listOf(row(MessageStatus.FAILED, pending = false, submitted = true, txIds = tx)),
                    set(SendAttemptState.NOT_SENT, tx, settled = true),
                ) to "RETRY_OR_DELETE",
                Triple(
                    "deleted, outcome unknown",
                    emptyList<ZchatPreferences.PendingMessageData>(),
                    set(SendAttemptState.LIVE, tx),
                ) to "DELETED_STILL_CHECKED",
                Triple(
                    "mined",
                    listOf(row(MessageStatus.SENT, pending = false, submitted = true, txIds = tx)),
                    set(SendAttemptState.MINED, tx),
                ) to null,
                Triple("none", emptyList<ZchatPreferences.PendingMessageData>(), emptyList<SendAttemptEntry>()) to null,
            )
        for ((case, wanted) in cases) {
            val (label, rows, entries) = case
            assertEquals("$label (Shielded)", wanted, BundleSeams.holdFor(rows, entries, ConversationMode.VAULT, exchangeComplete = false))
            assertNull("$label: held in Open", BundleSeams.holdFor(rows, entries, ConversationMode.OPEN, exchangeComplete = false))
            assertNull(
                "$label: held although the exchange is complete",
                BundleSeams.holdFor(rows, entries, ConversationMode.VAULT, exchangeComplete = true),
            )
        }
        assertEquals("every answer of the enum is reached", BundleSeams.HOLDS.toSet(), cases.mapNotNull { it.second }.toSet())
    }

    @Test
    fun `a second Shielded message typed after the hand-off is refused before any question, and nothing is built`() =
        runBlocking {
            val world = BundleChat(PEER)
            val vm = world.screen()
            val gate = CompletableDeferred<Unit>()
            world.funds.holdSubmits = gate
            world.type(vm)
            assertEquals(BundleSeams.PAID_ACTION, world.questionAction(vm))
            vm.confirmPaidAction()
            withTimeout(HandshakeHarness.TIMEOUT_MS) { world.funds.submitEntered.await() }
            assertTrue("the handed-off request is not the bundle", Zip321Request.isBundle(world.funds.proposed.single(), withZboot = true))

            val proposed = world.funds.proposed.size
            val probes = world.funds.probed.size
            // ZC-2286: typed straight to the screen. The first send is held at its submit on purpose, so waiting for every
            // job of the screen (typeAndSend) would wait for it. Instead: a quiet period in which a question, a probe or a
            // build of the second message would show.
            val second = "synthetic second words"
            vm.saveDraft(PEER, second)
            val accepted = vm.sendMessage(PEER, second)
            PaymentHarness.eventually(FundsConfirmingChat.QUIET_MS) {
                world.question(vm) != null || world.funds.probed.size != probes || world.funds.proposed.size != proposed
            }
            assertFalse("the second message was accepted while the first contact is still going out", accepted)
            assertNull("the second message was asked a price", world.question(vm))
            assertEquals("the second message was priced", probes, world.funds.probed.size)
            assertEquals("the second message was built", proposed, world.funds.proposed.size)
            world.funds.holdSubmits = null
            gate.complete(Unit)
            Unit
        }

    @Test
    fun `a queued Tunnel text is not refused while the set stands`() =
        runBlocking {
            val world = BundleChat(PEER, mode = ConversationMode.TUNNEL)
            val vm = world.screen()
            world.ledger.put(set(SendAttemptState.LIVE, listOf(SendAttemptHarness.txId(9_951)))[0])
            val accepted = world.type(vm, "synthetic queued tunnel words")
            assertTrue("a queued Tunnel text was refused", accepted)
            world.settled()
            assertEquals("a queued Tunnel text was paid on-chain", 0, world.funds.submits.get())
        }

    @Test
    fun `while the set stands no chat open, block or forced bootstrap builds a separate KEX or ZBOOT`() =
        runBlocking {
            val world = bundleLedgerWorld(PEER, mode = ConversationMode.TUNNEL)
            val vm = world.openVm()
            BundleScene(world)
                .bind(vm)
                .set(SendAttemptState.LIVE)
                .markers()
                .mark()
                .row(notSent = false)
            world.everyAutomaticKexTrigger(vm, BundleScene.N + 10)
            world.sendZboot(vm)
            assertEquals("a separate KEX or ZBOOT was built while the set stands", 0, world.seam.proposals.get())
        }

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 127433)
    }
}
