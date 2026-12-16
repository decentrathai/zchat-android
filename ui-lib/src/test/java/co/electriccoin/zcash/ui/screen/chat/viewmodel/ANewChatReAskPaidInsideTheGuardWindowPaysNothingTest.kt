package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.model.NetworkUpgradeTestApi
import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

/**
 * ZC-2621 (a) (coverage on a frozen clock; Fable and GPT reviews of 13d1afe94). New Chat's in-window refusal
 * (ZchatComposeVM.confirmPaidAction(questionId), :1068-1072) was pinned only on wall time (Thread.sleep). Here
 * `ZchatComposeVM.paidQuestionClock` is frozen: question A's Pay (after A's window) meets a dearer build and re-asks B; a
 * Pay naming B 0 ms after B opened pays nothing and leaves B open; window + 1 ms later the same Pay pays B once at B's figure.
 *
 * World: [NewChatBundleWorld], as [ANewChatPayForAQuestionNoLongerOnScreenPaysNothingTest]. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ANewChatReAskPaidInsideTheGuardWindowPaysNothingTest {
    private val sendScopes = SendHarnessScopes()
    private val newChat = NewChatBundleWorld()

    @Before
    fun setUp() {
        sendScopes.open()
        NetworkUpgradeTestApi.resetIfPresent()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        BundleChat.resetProcess()
    }

    @After
    fun tearDown() {
        newChat.close()
        sendScopes.close()
        Dispatchers.resetMain()
        BundleChat.resetProcess()
        NetworkUpgradeTestApi.resetIfPresent()
        NostrChatBridge.unregisterPublisher()
    }

    @Test
    fun `a Pay naming New Chat's re-ask 0 ms after it opens pays nothing and leaves it open, and after the window pays once`() =
        runBlocking {
            val vm = newChat.typed(ConversationMode.TUNNEL)
            val now = AtomicLong(CLOCK_START_MS)
            assertTrue("fixture: ZchatComposeVM has no paidQuestionClock", installClock(vm) { now.get() })
            val window = ChatViewModel.PAID_QUESTION_REPLACE_GUARD_MS
            newChat.tap(vm)
            val a = NewChatPriceQuestion.require(vm)
            val idA = vm.paidQuestionId
            assertTrue("fixture: question A carries no id", idA != 0L)

            // A's Pay after A's window: the build is dearer than A, so nothing is paid and New Chat re-asks (B).
            newChat.proposals.feeDelta = DEARER_BY
            now.addAndGet(window + 1)
            vm.confirmPaidAction(idA)
            newChat.settle(vm)
            assertEquals("fixture: A's Pay paid a build dearer than A", 0, newChat.proposals.submitted.size)
            val b = NewChatPriceQuestion.open(vm) ?: throw AssertionError("fixture: A's Pay did not ask again: ${vm.state.value}")
            val idB = vm.paidQuestionId
            assertTrue("fixture: the re-ask B kept A's id", idB != 0L && idB != idA)
            newChat.proposals.feeDelta = 0L

            // A Pay naming B in the instant B opened.
            vm.confirmPaidAction(idB)
            newChat.settle(vm)
            assertEquals(
                "a Pay naming New Chat's re-ask B ($idB) 0 ms after B opened paid ${newChat.proposals.submitted.size} " +
                    "transaction(s) for B (${b.onChainMessages} transaction(s), ${b.totalCost.value} zat), a price not yet read",
                0,
                newChat.proposals.submitted.size,
            )
            assertNotNull("a Pay inside B's guard window closed B: ${vm.state.value}", NewChatPriceQuestion.open(vm))
            assertEquals("a Pay inside B's guard window replaced B", idB, vm.paidQuestionId)

            // One ms short of the window is still inside it.
            now.addAndGet(window - 1)
            vm.confirmPaidAction(idB)
            newChat.settle(vm)
            assertEquals("a Pay 1 ms before B's window ended paid", 0, newChat.proposals.submitted.size)

            now.addAndGet(2)
            vm.confirmPaidAction(idB)
            newChat.settle(vm)
            assertEquals("B's own Pay after the window did not pay B once", 1, newChat.proposals.submitted.size)
            assertEquals("B's own Pay paid more than B quoted", b.totalCost.value, newChat.proposals.paid(0))
        }

    private companion object {
        const val DEARER_BY = 5_000L
        const val CLOCK_START_MS = 1_000_000L

        fun installClock(
            vm: ZchatComposeVM,
            clock: () -> Long,
        ): Boolean {
            val field = ZchatComposeVM::class.java.declaredFields.firstOrNull { it.name == "paidQuestionClock" } ?: return false
            field.isAccessible = true
            field.set(vm, clock)
            return true
        }
    }
}
