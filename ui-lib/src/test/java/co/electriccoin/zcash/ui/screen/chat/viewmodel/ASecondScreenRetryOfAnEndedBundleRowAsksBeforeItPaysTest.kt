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
 * ZC-2581 (medium, money; money-path rule 1). ZC-2412 made the classic Retry of a bundle row whose set a completed key
 * exchange ended ask its price first (ABundleRowEndedByACompletedExchangeAsksBeforeItsRetryPaysTest), but only on the
 * screen whose history pass ended the set. A second screen of the same chat (two ChatViewModels: the chat list's and the
 * chat's, or a screen rebuilt beside the old one) still shows the row as the FAILED bundle row it loaded; its Retry must
 * not build or pay anything before a price question is on screen either.
 *
 * Here: the crossed-start fixture of the ZC-2412 test (exchange complete another way, a set proven not sent, its markers
 * and mark, the row FAILED), loaded by two screens; the history pass runs on the first screen only and ends the set and the
 * row's shape on disk; the Retry is tapped on the second screen. RED at 7870c3cd7: the second screen judges its stale
 * in-memory copy of the row, pays nothing but asks no price either ("This message may already have been sent. Retry is
 * blocked", a false status for a row proven not sent); the same screen with its rows read again asks the price.
 * Over [BundleScene] on [LedgerWorld]. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ASecondScreenRetryOfAnEndedBundleRowAsksBeforeItPaysTest {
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
    fun `the set ended on one screen - a Retry of the row on a second screen asks before it builds or pays`() =
        runBlocking {
            LedgerProcess.reset()
            val world = bundleLedgerWorld(PEER, exchangeComplete = true)
            val first = world.openVm()
            val second = world.openVm()
            val scene =
                BundleScene(world)
                    .bind(first)
                    .set(SendAttemptState.NOT_SENT)
                    .markers()
                    .mark()
                    .row(notSent = true)
            world.prefs.rows[scene.rowId] = scene.storedRow()!!.copy(sendAmountZatoshi = 1_000L)

            // Both screens show the FAILED bundle row, with a read cost notice and a fundable plan.
            val written = java.util.concurrent.CopyOnWriteArrayList<String>()
            for (vm in listOf(first, second)) {
                PaymentHarness.setField(
                    vm,
                    "zchatPreferences",
                    interceptRelayIdentityStore(
                        world.prefs.proxy,
                        mapOf(
                            "hasAcknowledgedMessageCost" to { _ -> true },
                            "commitPendingMessage" to { a ->
                                val row = a!![0] as co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences.PendingMessageData
                                if (vm === second && row.id == scene.rowId) written += row.status
                                world.prefs.proxy.commitPendingMessage(row)
                            },
                        ),
                    ),
                )
                PaymentHarness.setField(vm, "firstMessagePlanCheck", FirstMessagePlanCheck { _, _, _ -> FirstMessagePlan.Fundable })
                PaymentHarness.loadPendingMessagesFromPrefs(vm)
            }

            // The history pass runs on the first screen only: it ends the set and the row's bundle shape on disk.
            world.pass(first, BundleScene.N + 500)
            world.pass(first, BundleScene.N + 501)
            assertTrue("fixture: the set was not ended: ${scene.entries()}", scene.entries().isEmpty())
            val ended = scene.storedRow() ?: throw AssertionError("fixture: the row is gone")
            assertNull("fixture: the row is still a bundle row on disk", BundleSeams.shapeOf(ended))
            assertEquals("fixture: the row is not FAILED", MessageStatus.FAILED.name, ended.status)

            // The user taps Retry on the second screen's row.
            second.retryMessage(PEER, scene.rowId)
            HandshakeHarness.awaitIdle(second)
            PaymentHarness.eventually(FundsConfirmingChat.QUIET_MS) { world.seam.proposals.get() > 0 }

            val state = HandshakeHarness.sendMessageState(second)
            assertEquals(
                "the second screen's Retry of a row whose set a completed exchange ended (on the first screen) built " +
                    "${world.seam.proposals.get()} payment(s) and paid ${world.seam.paidFigures.sum()} zat in " +
                    "${world.seam.submits.get()} transaction(s) before any price question (state $state, row " +
                    "${scene.storedRow()?.status})",
                0 to 0,
                world.seam.proposals.get() to world.seam.submits.get(),
            )
            assertTrue(
                "the second screen's Retry claimed the row for its send ($written) with no price question on screen ($state)",
                MessageStatus.SENDING.name !in written,
            )
            assertNotNull(
                "the second screen's Retry asked no price: $state (row ${scene.storedRow()?.status})",
                (state as? SendMessageState.NeedsPaidActionConfirmation)?.confirmation?.totalCost,
            )
        }

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 258101)
    }
}
