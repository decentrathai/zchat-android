package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.model.ChatSendCopy
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ZC-2376 (medium, reopened; Fable re-review #2 of 34e720d3f). New Chat writes its Tunnel first-contact bundle row with no
 * `acceptedMode`, price or account (ZchatComposeVM onSubmitStarting; ANewChatTunnelBundleRetryPaysAfterItsPayTest). When
 * that row's Retry finds no one-transaction plan any more (our relay identity went out meanwhile), `retryBundleRow` ends its
 * set, keeps its shape (ZC-2371) and asks `retryFormerBundleRow`; `refusedFormerBundleRetry` compares the null
 * `acceptedMode` with TUNNEL and answers RETRY_MODE_CHANGED every time: a mode change that never happened. The shape stays,
 * so `firstMessageOwnsKex` stays true and nothing pays our key exchange until the row is deleted.
 *
 * Here: the row as New Chat writes it (a FAILED bundle row with no set, no accepted mode, price or account), the chat in
 * Tunnel, no plan at the Retry. The Retry must ask a price (or take the row), never answer the mode-changed text, and pay
 * nothing before its question; its Pay sends within the asked total and the row no longer holds the key exchange.
 * Over [BundleChat]. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ANewChatTunnelRowWithNoPlanAtItsRetryIsAskedNotStuckTest {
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
    fun `the row as New Chat writes it, Tunnel, no plan at Retry - asked its price, Pay sends it and frees the key exchange`() =
        runBlocking {
            val world = BundleChat(PEER)
            val vm = world.screen()
            val rowId = failedBundleRowWithNoSet(world, vm)
            // As New Chat writes it (ZC-2284): no accepted mode, price or account; the chat is in Tunnel.
            val written = world.row()!!
            world.chat.prefs.commitPendingMessage(
                written.copy(acceptedMode = null, acceptedPriceZatoshi = null, acceptedAccountKey = null),
            )
            world.chat.fixture.mode = ConversationMode.TUNNEL
            // Our relay identity went out meanwhile (another screen): no one-transaction plan at the Retry.
            world.store.ownBootSent[PEER] = true

            PaymentHarness.loadPendingMessagesFromPrefs(vm)
            vm.retryMessage(PEER, rowId)
            HandshakeHarness.awaitIdle(vm)
            world.settled()

            val state = HandshakeHarness.sendMessageState(vm)
            assertNotEquals(
                "the Retry of a New Chat Tunnel row whose mode never changed was refused with the mode-changed text",
                ChatSendCopy.RETRY_MODE_CHANGED,
                (state as? SendMessageState.Error)?.message,
            )
            assertEquals("the Retry paid before any price question ($state)", 0, world.funds.submits.get())
            val asked = world.questionTotal(vm)
            assertNotNull("the Retry neither asked a price nor took the row: $state (row ${world.row()?.status})", asked)

            world.pay(vm)

            val after = HandshakeHarness.sendMessageState(vm)
            assertNotEquals(
                "the Pay on the New Chat Tunnel row's price question was refused as a mode change",
                ChatSendCopy.RETRY_MODE_CHANGED,
                (after as? SendMessageState.Error)?.message,
            )
            assertTrue("the Pay sent nothing ($after)", world.funds.submits.get() > 0)
            assertTrue(
                "the Pay paid ${world.funds.paidFigures.sum()} zat, more than the $asked asked " +
                    "(${world.submittedUris().map(Zip321Request::kinds)})",
                world.funds.paidFigures.sum() <= asked!!,
            )
            val row = world.row()
            assertNull("the paid row still carries its bundle shape", row?.let(BundleSeams::shapeOf))
            assertNotEquals("the paid row is still FAILED", MessageStatus.FAILED.name, row?.status)
            assertFalse("the paid row still holds our key exchange (firstMessageOwnsKex)", firstMessageOwnsKex(vm))
        }

    /** As ZC-2371's fixture: the first message typed, its one-transaction question Paid, the build throws: no set. */
    private suspend fun failedBundleRowWithNoSet(
        world: BundleChat,
        vm: ChatViewModel,
    ): String {
        world.funds.failBuildsWith = IllegalStateException("synthetic: the build failed")
        world.type(vm)
        assertEquals("fixture: the first message was not asked as one transaction", BundleSeams.PAID_ACTION, world.questionAction(vm))
        world.pay(vm)
        world.funds.failBuildsWith = null
        val row = world.row() ?: throw AssertionError("fixture: the failed first contact left no row")
        assertEquals("fixture: the row is not FAILED: ${row.status}", MessageStatus.FAILED.name, row.status)
        assertTrue("fixture: the row is not a bundle row", BundleSeams.shapeOf(row) != null)
        assertTrue("fixture: the row has a ledger set: ${world.bundleEntries()}", world.bundleEntries().isEmpty())
        assertEquals("fixture: the failed build paid", 0, world.funds.submits.get())
        idle(vm)
        return row.id
    }

    private fun firstMessageOwnsKex(vm: ChatViewModel): Boolean =
        ChatViewModel::class.java
            .getDeclaredMethod("firstMessageOwnsKex", String::class.java)
            .apply { isAccessible = true }
            .invoke(vm, PEER) as Boolean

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
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 237602)
    }
}
