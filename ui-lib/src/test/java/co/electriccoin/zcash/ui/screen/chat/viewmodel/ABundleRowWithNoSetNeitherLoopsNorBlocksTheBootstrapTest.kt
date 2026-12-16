package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.keystone.TwoAccountDataSource
import co.electriccoin.zcash.ui.screen.chat.crypto.SeedDerivedE2EKeyProvider
import co.electriccoin.zcash.ui.screen.chat.model.ChatMessage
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * ZC-2345 (high; Fable review of 95ccbd82d, finding F2). A bundle row stopped before its submit has no ledger set (the set
 * is begun only in onSubmitStarting; SPEC draft 3.2 2.6 "States": "Stopped before submit | Retry | none"). At 95ccbd82d
 * such a row keeps `firstContactBundle`:
 * - (A) its Retry with no plan any more (a Keystone account selected, the chat now Open, the restored history not read)
 *   goes `retryBundleRow` -> `endBundleRow(empty set)`, which answers true without clearing the flag ("key ?: return true")
 *   -> `retryMessage` -> the row is still a bundle row -> `retryBundleRow` ... for ever. The table wants "Keystone
 *   selected at Retry: refused with the Keystone text", "Switched to Open: keeps 'mode changed'", and a fact that cannot
 *   be read: "nothing is sent, try again".
 * - (B) once the user deletes it, `firstMessageOwnsKex` still counts the hidden row ("a bundle row owns its KEX while it is
 *   not yet sent"), so no bootstrap pays our KEX for that contact again: a confirmed switch to Tunnel, a Call tap and a
 *   Reconnect tap send nothing and Tunnel never connects ("Row deleted, unsubmitted: ... a fresh start").
 *
 * The loop is bounded here, not left to hang the run: the Retry's reads of the stored rows are counted, and past
 * [READ_LIMIT] the store answers no rows (and the screen shows none), which ends any loop; a Retry that needed that many
 * reads looped. Each test also has a JUnit timeout. Over [BundleChat]; the row is made by a Pay whose build throws.
 * GUARD (green at 95ccbd82d): with no first message at all the same Call tap pays our KEX. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ABundleRowWithNoSetNeitherLoopsNorBlocksTheBootstrapTest {
    private val sendScopes = SendHarnessScopes()
    private val ownHistoryReadBefore = SeedDerivedE2EKeyProvider.processOwnHistoryRead.get()

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        BundleChat.resetProcess()
    }

    @After
    fun tearDown() {
        SeedDerivedE2EKeyProvider.processOwnHistoryRead.set(ownHistoryReadBefore)
        sendScopes.close()
        Dispatchers.resetMain()
        BundleChat.resetProcess()
    }

    // (A) The Retry of a FAILED bundle row with no set and no plan any more.

    @Test(timeout = TEST_TIMEOUT_MS)
    fun `Keystone selected at Retry - the Retry ends with the Keystone text and pays nothing`() =
        runBlocking {
            val world = BundleChat(PEER_KEYSTONE)
            val vm = world.screen()
            val row = failedBundleRowWithNoSet(world, vm)
            PaymentHarness.setField(vm, "accountDataSource", TwoAccountDataSource.keystoneSelected())

            retryEndsRefused(world, vm, row, "Keystone selected") { it?.contains("Keystone") == true }
        }

    @Test(timeout = TEST_TIMEOUT_MS)
    fun `chat now Open at Retry - the Retry ends with the mode-changed text and pays nothing`() =
        runBlocking {
            val world = BundleChat(PEER_OPEN)
            val vm = world.screen()
            val row = failedBundleRowWithNoSet(world, vm)
            world.chat.fixture.mode = ConversationMode.OPEN

            retryEndsRefused(world, vm, row, "the chat now Open") { it == ChatSendCopy.RETRY_MODE_CHANGED }
        }

    @Test(timeout = TEST_TIMEOUT_MS)
    fun `restored history not read at Retry - the Retry ends with a try-again text and pays nothing`() =
        runBlocking {
            val world = BundleChat(PEER_HISTORY)
            val vm = world.screen()
            val row = failedBundleRowWithNoSet(world, vm)
            // A restored wallet whose own history this process has not read, and no key of ours for the contact yet.
            world.store.answers["getE2EOurPublicKey"] = { null }
            world.store.answers["getE2EPrivateKey"] = { null }
            SeedDerivedE2EKeyProvider.processOwnHistoryRead.set(false)
            AutoSpendVm.setHistoryRead(false)
            // The view model's key provider reads this process's own-history flag over the world's store.
            PaymentHarness.setField(
                vm,
                "seedKeyProvider",
                SeedDerivedE2EKeyProvider(
                    world.store.proxy,
                    { null },
                    { true },
                    co.electriccoin.zcash.ui.screen.chat.crypto.HistoricalOwnKeyLedger.PROCESS,
                    { SeedDerivedE2EKeyProvider.processOwnHistoryRead.get() },
                ),
            )

            retryEndsRefused(world, vm, row, "the restored history not read") { !it.isNullOrBlank() }
        }

    // (B) The same row, deleted: it blocks no bootstrap KEX for that contact.

    @Test(timeout = TEST_TIMEOUT_MS)
    fun `a deleted bundle row with no set - a Call tap still sends our KEX`() =
        runBlocking {
            val world = BundleChat(PEER_CALL)
            val vm = world.screen()
            deleted(world, vm, failedBundleRowWithNoSet(world, vm))

            vm.ensureNostrBootstrapSent(PEER_CALL, true)
            answerAndSettle(world, vm)

            assertKexSent(world, "a Call tap after the bundle row with no set was deleted")
        }

    @Test(timeout = TEST_TIMEOUT_MS)
    fun `a deleted bundle row with no set - a Reconnect tap still sends our KEX`() =
        runBlocking {
            val world = BundleChat(PEER_RECONNECT)
            val vm = world.screen()
            deleted(world, vm, failedBundleRowWithNoSet(world, vm))

            vm.reSendOurIdentity(PEER_RECONNECT)
            answerAndSettle(world, vm)

            assertKexSent(world, "a Reconnect tap after the bundle row with no set was deleted")
        }

    @Test(timeout = TEST_TIMEOUT_MS)
    fun `a deleted bundle row with no set - a confirmed switch to Tunnel still sends our KEX`() =
        runBlocking {
            val world = BundleChat(PEER_SWITCH)
            val vm = world.screen()
            deleted(world, vm, failedBundleRowWithNoSet(world, vm))

            vm.switchConversationMode(PEER_SWITCH, ConversationMode.TUNNEL)
            answerAndSettle(world, vm)

            assertKexSent(world, "a confirmed switch to Tunnel after the bundle row with no set was deleted")
        }

    @Test(timeout = TEST_TIMEOUT_MS)
    fun `GUARD - with no first message a Call tap sends our KEX`() =
        runBlocking {
            val world = BundleChat(PEER_GUARD)
            val vm = world.screen()

            vm.ensureNostrBootstrapSent(PEER_GUARD, true)
            answerAndSettle(world, vm)

            assertKexSent(world, "a Call tap with no first message (fixture)")
        }

    /**
     * Types the first message, Pays its one-transaction question, and the build throws: the row stays FAILED, still a
     * bundle row, with no set (nothing reached onSubmitStarting).
     */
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

    private suspend fun deleted(
        world: BundleChat,
        vm: ChatViewModel,
        rowId: String,
    ) {
        PaymentHarness.loadPendingMessagesFromPrefs(vm)
        vm.hideMessage(rowId)
        HandshakeHarness.awaitIdle(vm)
        world.settled()
        assertTrue("fixture: the row was not deleted", rowId in world.store.hidden)
        world.funds.proposed.clear()
    }

    /** Pays whatever question the tap asked (the user confirms it), then waits until the payments stop. */
    private suspend fun answerAndSettle(
        world: BundleChat,
        vm: ChatViewModel,
    ) {
        HandshakeHarness.awaitIdle(vm)
        repeat(2) {
            if (world.question(vm) != null) {
                vm.confirmPaidAction()
                HandshakeHarness.awaitIdle(vm)
            }
        }
        world.settled()
    }

    private fun assertKexSent(
        world: BundleChat,
        case: String,
    ) {
        assertTrue(
            "$case: no KEX was built for the contact (built: ${world.funds.proposed.map(Zip321Request::kinds)})",
            world.funds.proposed.any { "KEX" in Zip321Request.kinds(it) },
        )
    }

    /**
     * Taps Retry on [rowId] with the store's row reads counted. The Retry must end by itself, within [READ_LIMIT] reads,
     * with a refusal [expected] accepts, having built and paid nothing.
     */
    private suspend fun retryEndsRefused(
        world: BundleChat,
        vm: ChatViewModel,
        rowId: String,
        case: String,
        expected: (String?) -> Boolean,
    ) {
        PaymentHarness.loadPendingMessagesFromPrefs(vm)
        val reads = AtomicInteger(0)
        val tripped = AtomicBoolean(false)
        world.store.answers["getPendingMessages"] = {
            if (reads.incrementAndGet() > READ_LIMIT) {
                if (tripped.compareAndSet(false, true)) emptyScreen(vm)
                emptyList<Any>()
            } else {
                world.chat.prefs.getPendingMessages()
            }
        }
        val proposedBefore = world.funds.proposed.size
        try {
            vm.retryMessage(world.peer, rowId)
            HandshakeHarness.awaitIdle(vm)
            world.settled()
        } finally {
            world.store.answers.remove("getPendingMessages")
        }
        val state = HandshakeHarness.sendMessageState(vm)
        assertFalse(
            "$case: the Retry of a bundle row with no set did not end (retryBundleRow -> endBundleRow -> retryMessage looped; " +
                "more than $READ_LIMIT row reads)",
            tripped.get(),
        )
        assertEquals("$case: the Retry built a payment", proposedBefore, world.funds.proposed.size)
        assertEquals("$case: the Retry paid", 0, world.funds.submits.get())
        val shown = (state as? SendMessageState.Error)?.message
        assertTrue("$case: the Retry did not end with its own refusal text: $state", expected(shown))
    }

    /** The failed Pay's message is dismissed before the user goes on. */
    private fun idle(vm: ChatViewModel) {
        @Suppress("UNCHECKED_CAST")
        (
            ChatViewModel::class.java
                .getDeclaredField("_sendMessageState")
                .apply { isAccessible = true }
                .get(vm) as MutableStateFlow<SendMessageState>
        ).value = SendMessageState.Idle
    }

    private fun emptyScreen(vm: ChatViewModel) {
        val field =
            ChatViewModel::class.java.declaredFields
                .first { it.name == "pendingMessages" }
                .apply { isAccessible = true }

        @Suppress("UNCHECKED_CAST")
        (field.get(vm) as MutableStateFlow<List<ChatMessage>>).value = emptyList()
    }

    private companion object {
        const val READ_LIMIT = 400
        const val TEST_TIMEOUT_MS = 120_000L
        val PEER_KEYSTONE = SyntheticUnifiedAddress.mainnet(seed = 234501)
        val PEER_OPEN = SyntheticUnifiedAddress.mainnet(seed = 234502)
        val PEER_HISTORY = SyntheticUnifiedAddress.mainnet(seed = 234503)
        val PEER_CALL = SyntheticUnifiedAddress.mainnet(seed = 234504)
        val PEER_RECONNECT = SyntheticUnifiedAddress.mainnet(seed = 234505)
        val PEER_SWITCH = SyntheticUnifiedAddress.mainnet(seed = 234506)
        val PEER_GUARD = SyntheticUnifiedAddress.mainnet(seed = 234507)
    }
}
