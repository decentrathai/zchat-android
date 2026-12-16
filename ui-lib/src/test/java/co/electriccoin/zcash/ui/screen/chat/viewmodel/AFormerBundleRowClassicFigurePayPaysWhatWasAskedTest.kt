package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ZC-2411 (medium; Fable re-review #2 of 34e720d3f). ZC-2371 changed the money branch of a former bundle row's Retry (the
 * shape stays until the classic-figure question's Pay; `retryMessage` takes it off with the claim) without a test that
 * actually pays. On ZC-2371 case B's fixture (a Shielded chat, a FAILED bundle row with no set, no plan at the Retry since
 * our relay identity went out): Retry -> the classic-figure question -> Pay. What is paid equals the asked total, the memo
 * kinds are the ones quoted (the message, plus one KEX per setup leg, plus our ZBOOT when the question says so), and the
 * row ends sent (its transaction recorded, not FAILED) with no bundle shape. Pin (money-path rule 1). Over [BundleChat]. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AFormerBundleRowClassicFigurePayPaysWhatWasAskedTest {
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

    @Test(timeout = TEST_TIMEOUT_MS)
    fun `former bundle row, classic-figure question, Pay - paid equals asked, kinds as quoted, the row ends sent with no shape`() =
        runBlocking {
            val world = BundleChat(PEER)
            val vm = world.screen()
            world.funds.failBuildsWith = IllegalStateException("synthetic: the build failed")
            world.type(vm)
            assertEquals("fixture: the first message was not asked as one transaction", BundleSeams.PAID_ACTION, world.questionAction(vm))
            world.pay(vm)
            world.funds.failBuildsWith = null
            val failed = world.row() ?: throw AssertionError("fixture: the failed first contact left no row")
            assertEquals("fixture: the row is not FAILED", MessageStatus.FAILED.name, failed.status)
            assertTrue("fixture: the row is not a bundle row", BundleSeams.shapeOf(failed) != null)
            assertTrue("fixture: the row has a ledger set", world.bundleEntries().isEmpty())
            assertEquals("fixture: the failed build paid", 0, world.funds.submits.get())
            idle(vm)
            // Our relay identity went out meanwhile (another screen): no one-transaction plan any more.
            world.store.ownBootSent[PEER] = true

            PaymentHarness.loadPendingMessagesFromPrefs(vm)
            vm.retryMessage(PEER, failed.id)
            HandshakeHarness.awaitIdle(vm)
            world.settled()
            assertEquals("fixture: the Retry paid before its question", 0, world.funds.submits.get())
            val question = world.question(vm)?.confirmation
            assertEquals(
                "fixture: the Retry did not ask the classic figure: ${HandshakeHarness.sendMessageState(vm)}",
                CLASSIC_ACTION,
                question?.action?.name,
            )
            val asked = question!!.totalCost.value
            val zboots = if (question.includesRelayIdentity) 1 else 0
            val quotedKinds = (listOf(MESSAGE) + List(question.setupLegs - zboots) { "KEX" } + List(zboots) { "ZBOOT" }).sorted()

            world.pay(vm)

            // The message memo is INIT or REPLY as the chat's conversation store answers (this fixture's always answers
            // "not the first"); the quote counts it as one message either way.
            val paidKinds =
                world
                    .submittedUris()
                    .flatMap(Zip321Request::kinds)
                    .map { if (it == "INIT" || it == "REPLY") MESSAGE else it }
                    .sorted()
            assertEquals(
                "the Pay paid ${world.funds.paidFigures.sum()} zat in ${world.funds.submits.get()} transaction(s) ($paidKinds), " +
                    "not the $asked asked",
                asked,
                world.funds.paidFigures.sum(),
            )
            assertEquals("the memo kinds paid are not the ones quoted", quotedKinds, paidKinds)
            // A submitted row stays stored until it is mined (its status not FAILED, its transaction recorded), or has left.
            val row = world.row()
            assertTrue(
                "the paid row did not end sent: status ${row?.status}, ${row?.submittedTxIds?.size} recorded transaction(s)",
                row == null || (row.status != MessageStatus.FAILED.name && row.submittedTxIds.isNotEmpty()),
            )
            assertNull("the paid row still carries its bundle shape", row?.let(BundleSeams::shapeOf))
        }

    private fun idle(vm: ChatViewModel) {
        @Suppress("UNCHECKED_CAST")
        (
            ChatViewModel::class.java
                .getDeclaredField("_sendMessageState")
                .apply { isAccessible = true }
                .get(vm) as MutableStateFlow<SendMessageState>
        ).value = SendMessageState.Idle
    }

    private companion object {
        const val TEST_TIMEOUT_MS = 120_000L
        const val CLASSIC_ACTION = "FIRST_MESSAGE"
        const val MESSAGE = "MESSAGE"
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 241101)
    }
}
