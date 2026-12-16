package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.awaitIdle
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.installClocks
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.priceQuestion
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.state
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicLong

/**
 * ZC-2642, ZC-2650 round 3 (money; money-path rule 2; GPT review of 560e1d17d, finding 1). A fresh first message to a new
 * contact (its question quotes our ZBOOT) is paid; its take writes the quoted-ZBOOT allowance owned by `unstored:<id>`
 * (ZC-2639). Its row commit (`commitPendingMessage`, ChatViewModel.commitFreshRow) fails. At 560e1d17d the failure branch
 * (~:22822) first writes the FAILED row of that same id best effort (keepUnstoredRowFailed, `addPendingMessage`) and only
 * then withdraws the allowance (withdrawRowsZbootQuote). When the FAILED row reaches the disk and the process dies before
 * the withdrawal is durable, the restart finds `unstored:<id>` with a row on disk: zbootAllowanceOwnerRefuses (~:2551)
 * keeps the allowance standing, the Accept of the contact's chat request counts our ZBOOT on-chain, and the contact's
 * KEXACK pays about 17,000 zat on an allowance a failed send should have revoked.
 *
 * Wanted: the allowance of a failed send is withdrawn durably before its FAILED row can land (or recovery refuses an
 * allowance whose only owner is a FAILED row that never reached submission). After the restart: the allowance does not
 * stand, the Accept counts our KEXACK only, and a chat open and two blocks ask the SDK for nothing.
 *
 * The store: every `commitPendingMessage` of the contact's rows throws (the store cannot save); the FAILED row's
 * `addPendingMessage` reaches the disk (flushed), and every store call after it throws, as a killed process writes nothing
 * more. The restart is a new ChatViewModel over the same disk with ChatViewModel's process-wide state cleared. World:
 * [ReRoutedFirstMessageChat] (standing consent, relays up, the contact's relay key unknown) with [ZbootOwnerRowStore].
 * Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AFailedSendsAllowanceIsWithdrawnBeforeItsFailedRowLandsTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() {
        LiveSenders.resetForTest()
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        ReRoutedFirstMessageChat.resetProcessState()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
        ReRoutedFirstMessageChat.resetProcessState()
        LiveSenders.resetForTest()
    }

    @Test
    fun `a failed first send's FAILED row on disk with the death before the withdrawal pays no ZBOOT or KEX after a restart`() =
        runBlocking<Unit> {
            val peer = "usynthetic2642failedrowbeforewithdraw"
            val world = ReRoutedFirstMessageChat(peer, consent = true)
            val store = ZbootOwnerRowStore(world)
            world.relaysUp()
            val vm = store.on(world.viewModel())
            val now = AtomicLong(CLOCK_START_MS)
            assertTrue("fixture: ChatViewModel has no paidQuestionClock", installClocks(vm) { now.get() })
            val disk = FailedRowLandsThenDeath(store.prefs, peer)
            PaymentHarness.setField(vm, "zchatPreferences", disk.prefs)

            assertTrue("fixture: the first message was not accepted", world.chat.typeAndSend(vm, TEXT))
            val asked = priceQuestion(vm) ?: throw AssertionError("fixture: no first-message question: ${state(vm)}")
            assertTrue("fixture: the question does not quote our ZBOOT", asked.confirmation.includesRelayIdentity)
            now.addAndGet(ChatViewModel.PAID_QUESTION_REPLACE_GUARD_MS + 1)
            vm.confirmPaidAction(asked.questionId)
            val sendEnded =
                PaymentHarness.eventually(WAIT_MS) {
                    disk.died || (disk.commitFailed && state(vm) !is SendMessageState.Sending)
                }
            assertTrue("fixture: the send never reached its row commit (state ${state(vm)})", sendEnded && disk.commitFailed)

            // Read at the death, before any trigger of the restart.
            val rowsAtDeath =
                world.chat.prefs
                    .getPendingMessages()
                    .filter { it.peerAddress == peer }
            val owner = store.ownerRow()
            val allowanceAtDeath = peer in world.quoted
            assertEquals("fixture: something was paid before the death", 0, world.proposals())
            assertFalse("fixture: the owed-KEX mark was written for a row whose commit failed", world.chat.owedMarkWritten())
            val failedOnDisk = rowsAtDeath.singleOrNull { it.status == MessageStatus.FAILED.name }
            assertTrue(
                "fixture: the FAILED row did not reach the disk before the death (rows ${rowsAtDeath.map { it.id to it.status }})",
                disk.died && failedOnDisk != null,
            )

            val fresh = restart(world, store)
            val accept = ZbootOwnerRowStore.acceptTransactions(fresh, peer)
            assertEquals(
                "after a restart, the quoted-ZBOOT allowance of a first send whose row commit failed still stands: its " +
                    "FAILED row reached the disk before the allowance was withdrawn and the process died between the two; " +
                    "the Accept of the contact's request counts $accept transactions (our ZBOOT on-chain included), so the " +
                    "contact's KEXACK pays about 17,000 zat on an allowance the failed send should have revoked (owner " +
                    "$owner at the death, ${store.ownerRow()} now; allowance on disk at the death $allowanceAtDeath, now " +
                    "${peer in world.quoted})",
                1,
                accept,
            )

            val proposalsBefore = world.proposals()
            val submitsBefore = submits(world)
            fresh.retryOwedKeyExchange(peer)
            awaitIdle(fresh)
            world.chat.tick(fresh, FIRST_BLOCK)
            awaitIdle(fresh)
            world.chat.tick(fresh, FIRST_BLOCK + 1)
            awaitIdle(fresh)
            assertEquals(
                "after a restart a chat open and two blocks asked the SDK for a payment on the failed send's allowance",
                0,
                world.proposals() - proposalsBefore,
            )
            assertEquals("after a restart a submit ran for a send whose row commit failed", 0, submits(world) - submitsBefore)
            assertFalse("after a restart a KEX is owed for a send whose row commit failed", world.prefs.isKexOwed(peer))
            assertFalse("after a restart our key was created for a send whose row commit failed", world.chat.keyCreated())
        }

    private suspend fun restart(
        world: ReRoutedFirstMessageChat,
        store: ZbootOwnerRowStore,
    ): ChatViewModel {
        ReRoutedFirstMessageChat.resetProcessState()
        LiveSenders.resetForTest()
        world.relaysUp()
        return store.on(world.viewModel())
    }

    private fun submits(world: ReRoutedFirstMessageChat): Int =
        world.chat.fixture.seam.submits
            .get()

    /**
     * [inner] as the disk sees it: `commitPendingMessage` of [peer]'s fresh (not FAILED) rows throws ([commitFailed]);
     * after that failure the FAILED row's write (`addPendingMessage` or `commitPendingMessage`) is flushed to [inner], and
     * the process dies right after it ([died]): every later store call throws.
     */
    private class FailedRowLandsThenDeath(
        private val inner: ZchatPreferences,
        private val peer: String,
    ) {
        @Volatile var commitFailed = false

        @Volatile var died = false

        val prefs: ZchatPreferences =
            Proxy.newProxyInstance(
                ZchatPreferences::class.java.classLoader,
                arrayOf(ZchatPreferences::class.java),
            ) { p, method, args ->
                when (method.name) {
                    "toString" -> "FailedRowLandsThenDeath"
                    "hashCode" -> System.identityHashCode(p)
                    "equals" -> p === args?.get(0)
                    else -> {
                        if (died) throw CancellationException("synthetic process death: ${method.name} never ran")
                        val row = args?.firstOrNull() as? ZchatPreferences.PendingMessageData
                        val peersRow = row != null && row.peerAddress == peer
                        val writesRow = method.name == "commitPendingMessage" || method.name == "addPendingMessage"
                        val failedRow = peersRow && writesRow && row.status == MessageStatus.FAILED.name
                        if (peersRow && method.name == "commitPendingMessage" && !failedRow) {
                            commitFailed = true
                            throw IllegalStateException("synthetic durable write failure")
                        }
                        val result =
                            try {
                                method.invoke(inner, *(args ?: emptyArray()))
                            } catch (e: InvocationTargetException) {
                                throw e.targetException
                            }
                        if (commitFailed && failedRow) died = true
                        result
                    }
                }
            } as ZchatPreferences
    }

    private companion object {
        const val CLOCK_START_MS = 1_000_000L
        const val WAIT_MS = 5_000L
        const val FIRST_BLOCK = 3_000_000L
        const val TEXT = "synthetic first words whose row commit failed before the withdrawal"
    }
}
