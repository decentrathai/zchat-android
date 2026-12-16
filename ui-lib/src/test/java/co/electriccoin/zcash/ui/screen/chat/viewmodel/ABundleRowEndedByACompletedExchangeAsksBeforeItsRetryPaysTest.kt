package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptState
import co.electriccoin.zcash.ui.screen.chat.model.FirstMessagePlan
import co.electriccoin.zcash.ui.screen.chat.model.FirstMessagePlanCheck
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ZC-2412 (low; Fable re-review #2 of 34e720d3f). `settleBundleSets` ends the set of a still-FAILED bundle row whose key
 * exchange completed another way (a crossed start, then Accept) and takes the row's bundle shape off (`endBundleRow` without
 * `keepRowShape`). The row's next Retry is then the classic one. Money-path rule 1: that Retry must not build or pay anything
 * before a price question is on screen.
 *
 * Here: the fixture of ARowThatStopsBeingABundleRowEndsItsSetTest's crossed-start case (exchange complete, a set proven not
 * sent, its markers and mark, the row FAILED), two history passes end the set and the shape; then a plain typed first message
 * at the default amount, its cost notice read, a fundable plan: its Retry is asked a price before anything is built.
 * Over [BundleScene] on [LedgerWorld]. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ABundleRowEndedByACompletedExchangeAsksBeforeItsRetryPaysTest {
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

    @Test
    fun `exchange completed elsewhere, the set ended by the history pass - the classic Retry asks before it builds`() =
        runBlocking {
            LedgerProcess.reset()
            val world = bundleLedgerWorld(PEER, exchangeComplete = true)
            val vm = world.openVm()
            val scene =
                BundleScene(world)
                    .bind(vm)
                    .set(SendAttemptState.NOT_SENT)
                    .markers()
                    .mark()
                    .row(notSent = true)
            world.prefs.rows[scene.rowId] = scene.storedRow()!!.copy(sendAmountZatoshi = 1_000L)

            world.pass(vm, BundleScene.N + 500)
            world.pass(vm, BundleScene.N + 501)
            assertTrue("fixture: the set was not ended: ${scene.entries()}", scene.entries().isEmpty())
            val ended = scene.storedRow() ?: throw AssertionError("fixture: the row is gone")
            assertNull("fixture: the row is still a bundle row", BundleSeams.shapeOf(ended))
            assertEquals("fixture: the row is not FAILED", MessageStatus.FAILED.name, ended.status)

            // Every status the Retry writes on the row (a SENDING write is the claim that hands it to the send).
            val written = java.util.concurrent.CopyOnWriteArrayList<String>()
            PaymentHarness.setField(
                vm,
                "zchatPreferences",
                interceptRelayIdentityStore(
                    world.prefs.proxy,
                    mapOf(
                        "hasAcknowledgedMessageCost" to { _ -> true },
                        "commitPendingMessage" to { a ->
                            val row = a!![0] as co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences.PendingMessageData
                            if (row.id == scene.rowId) written += row.status
                            world.prefs.proxy.commitPendingMessage(row)
                        },
                    ),
                ),
            )
            PaymentHarness.setField(vm, "firstMessagePlanCheck", FirstMessagePlanCheck { _, _, _ -> FirstMessagePlan.Fundable })
            PaymentHarness.loadPendingMessagesFromPrefs(vm)

            vm.retryMessage(PEER, scene.rowId)
            HandshakeHarness.awaitIdle(vm)
            PaymentHarness.eventually(FundsConfirmingChat.QUIET_MS) { world.seam.proposals.get() > 0 }

            val state = HandshakeHarness.sendMessageState(vm)
            assertEquals(
                "the classic Retry of a row whose set a completed exchange ended built ${world.seam.proposals.get()} payment(s) " +
                    "and paid ${world.seam.paidFigures.sum()} zat in ${world.seam.submits.get()} transaction(s) before any " +
                    "price question (state $state, row ${scene.storedRow()?.status})",
                0 to 0,
                world.seam.proposals.get() to world.seam.submits.get(),
            )
            // This world's classic send stops before its build ("Failed to send message"); what it would pay is not seen
            // here, so the Retry is judged by its claim: the row handed to the send with no question on screen.
            assertTrue(
                "the classic Retry claimed the row for its send ($written) with no price question on screen ($state): " +
                    "a send that builds would pay the message with no question",
                MessageStatus.SENDING.name !in written,
            )
            assertNotNull(
                "the classic Retry asked no price: $state (row ${scene.storedRow()?.status})",
                (state as? SendMessageState.NeedsPaidActionConfirmation)?.confirmation?.totalCost,
            )
        }

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 241201)
    }
}
