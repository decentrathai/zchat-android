package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.model.NetworkUpgradeTestApi
import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.PaidActionConfirmation
import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.StateFlow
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
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.atomic.AtomicLong

/**
 * ZC-2611 (high, money; money-path rule 1 "never pay before the question"). The ZC-2579, ZC-2600 and ZC-2608 contract (a
 * question id on every price question, `confirmPaidAction(questionId)`, a guard after a replace or a re-ask) covers
 * ChatViewModel and GroupViewModel, not New Chat: `ZchatComposeVM.confirmPaidAction()` takes no argument and pays whatever
 * question is open now, and AndroidZchatCompose (AndroidChat.kt) wires the dialog's Pay as
 * `onConfirm = { viewModel.confirmPaidAction() }`.
 *
 * New Chat does hold two questions in sequence: Pay on question A clears it and builds; a build that is not what A priced
 * throws `SendQuoteChangedException`, and the failure path (ZchatComposeVM `doSendMessage` catch block) re-prices and
 * opens question B with `askThePrice`. A Pay meant for A's dialog that lands after B opened (the second tap of a
 * double-tap, or a tap the dialog delivered for A's content) then pays B, a question the user never confirmed.
 *
 * The contract this pins (the fix provides it): the open New Chat question carries an id (a `questionId` on the
 * [PaidActionConfirmation] or a `…QuestionId` on the view model), Pay names it (`confirmPaidAction(questionId)`), a Pay
 * for a question no longer on screen pays nothing and leaves the open one open, and the open question's own Pay pays it
 * once. The API is read by reflection so this file compiles before the contract exists; at HEAD (no id) the stale tap is
 * the no-argument call the screen makes today. Source pin: AndroidZchatCompose's Pay names the question it showed.
 *
 * World: [NewChatBundleWorld], the "New Chat - a build dearer than the question pays nothing and asks again" case of
 * [OneTransactionQuoteChangedPaysNothingTest]. Synthetic only.
 *
 * ZC-2618 (round 5, declared tightening): `ZchatComposeVM.paidQuestionClock` is frozen here and advanced past the guard
 * window before every Pay that is meant to pay, instead of relying on wall time (A's Pay used to come 0 ms after A opened,
 * which only an unguarded first question lets through). The second case pins that the first question of a New Chat is
 * guarded from the moment it opens, as every ChatViewModel question is (ZC-2614): a Pay naming it at 0 ms pays nothing and
 * leaves it open; after the window the same Pay pays once.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ANewChatPayForAQuestionNoLongerOnScreenPaysNothingTest {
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
    fun `a Pay for New Chat's question A after its re-ask opened B pays nothing, and B's own Pay pays once`() =
        runBlocking {
            val vm = newChat.typed(ConversationMode.TUNNEL)
            val now = AtomicLong(CLOCK_START_MS)
            assertTrue("fixture: ZchatComposeVM has no paidQuestionClock", installClock(vm) { now.get() })
            val window = ChatViewModel.PAID_QUESTION_REPLACE_GUARD_MS
            newChat.tap(vm)
            val a = NewChatPriceQuestion.require(vm)
            assertEquals("fixture: question A is not the one-transaction first contact", BundleSeams.PAID_ACTION, a.action.name)
            val idA = questionIdOf(vm, a)

            // Pay on A, after A's guard window: the build costs more than A priced, so nothing is paid and New Chat asks
            // again (question B).
            newChat.proposals.feeDelta = DEARER_BY
            now.addAndGet(window + 1)
            payWith(vm, idA)
            newChat.settle(vm)
            assertEquals("fixture: A's Pay paid a build dearer than A", 0, newChat.proposals.submitted.size)
            val b = NewChatPriceQuestion.open(vm) ?: throw AssertionError("fixture: A's Pay did not ask again: ${vm.state.value}")
            val idB = questionIdOf(vm, b)
            if (idA != null) assertTrue("the re-ask B kept A's question id ($idA)", idB != idA)

            // From now on a build matches its price: any Pay that reaches the build pays.
            newChat.proposals.feeDelta = 0L

            // A Pay meant for A's dialog, which is no longer on screen.
            val tapA = if (idA == null) "confirmPaidAction() (New Chat's question A carries no id)" else "confirmPaidAction($idA)"
            payWith(vm, idA)
            newChat.settle(vm)

            assertEquals(
                "a Pay for New Chat's question A ($tapA), after A's Pay re-asked and opened question B, paid " +
                    "${newChat.proposals.submitted.size} transaction(s) " +
                    "(${(0 until newChat.proposals.submitted.size).sumOf(newChat.proposals::paid)} zat) for B " +
                    "(${b.action}, ${b.onChainMessages} transaction(s), ${b.totalCost.value} zat), which the user never confirmed",
                0,
                newChat.proposals.submitted.size,
            )
            val stillOpen = NewChatPriceQuestion.open(vm)
            assertNotNull("a Pay for question A closed question B: ${vm.state.value}", stillOpen)
            if (idB != null) assertEquals("a Pay for question A replaced question B", idB, questionIdOf(vm, stillOpen!!))

            // B's own Pay, naming B, after the guard window (1,000 ms after a re-ask), pays B once.
            now.addAndGet(window + 1)
            val openId = questionIdOf(vm, NewChatPriceQuestion.open(vm) ?: b)
            assertNotNull(
                "New Chat's open price question carries no question id (PaidActionConfirmation.questionId or " +
                    "ZchatComposeVM.…QuestionId): a Pay tap cannot name the question it was shown",
                openId,
            )
            assertTrue("ZchatComposeVM has no confirmPaidAction(questionId)", confirmById(vm, openId!!))
            newChat.settle(vm)
            assertEquals("B's own Pay did not pay B once", 1, newChat.proposals.submitted.size)
            assertEquals("B's own Pay paid more than B quoted", b.totalCost.value, newChat.proposals.paid(0))
        }

    /** ZC-2618: the first question of a New Chat (no Pay before it, nothing it replaced) is guarded from the moment it opens. */
    @Test
    fun `a Pay naming New Chat's first question A 0 ms after it opens pays nothing and leaves A open, and after the window pays once`() =
        runBlocking {
            val vm = newChat.typed(ConversationMode.TUNNEL)
            val now = AtomicLong(CLOCK_START_MS)
            assertTrue("fixture: ZchatComposeVM has no paidQuestionClock", installClock(vm) { now.get() })
            val window = ChatViewModel.PAID_QUESTION_REPLACE_GUARD_MS
            newChat.tap(vm)
            val a = NewChatPriceQuestion.require(vm)
            assertEquals("fixture: question A is not the one-transaction first contact", BundleSeams.PAID_ACTION, a.action.name)
            assertEquals("fixture: opening the question paid", 0, newChat.proposals.submitted.size)
            val idA = questionIdOf(vm, a) ?: throw AssertionError("fixture: New Chat's question carries no id")

            // Pay naming A in the instant A opened (the second tap of a double-tap on Send).
            assertTrue("ZchatComposeVM has no confirmPaidAction(questionId)", confirmById(vm, idA))
            newChat.settle(vm)

            assertEquals(
                "a Pay naming New Chat's first question A ($idA) 0 ms after A opened paid " +
                    "${newChat.proposals.submitted.size} transaction(s) " +
                    "(${(0 until newChat.proposals.submitted.size).sumOf(newChat.proposals::paid)} zat) for A " +
                    "(${a.action}, ${a.onChainMessages} transaction(s), ${a.totalCost.value} zat): the first question of a " +
                    "New Chat is not guarded at open (ZchatComposeVM.openPriceQuestion arms the guard only after a Pay or a " +
                    "replacement), so a price the user never read is paid",
                0,
                newChat.proposals.submitted.size,
            )
            val stillOpen = NewChatPriceQuestion.open(vm)
            assertNotNull("a Pay inside the guard window closed New Chat's question A: ${vm.state.value}", stillOpen)
            assertEquals("a Pay inside the guard window replaced question A", idA, questionIdOf(vm, stillOpen!!))

            // After the window, the same Pay pays A once, at A's figure.
            now.addAndGet(window + 1)
            assertTrue("ZchatComposeVM has no confirmPaidAction(questionId)", confirmById(vm, idA))
            newChat.settle(vm)
            assertEquals("A's own Pay after the window did not pay A once", 1, newChat.proposals.submitted.size)
            assertEquals("A's own Pay paid more than A quoted", a.totalCost.value, newChat.proposals.paid(0))
        }

    @Test
    fun `AndroidZchatCompose's Pay names the question its dialog showed`() {
        val path = "ui-lib/src/main/java/co/electriccoin/zcash/ui/screen/chat/AndroidChat.kt"
        val src = ChatResourceText.source(path)
        val start = src.indexOf("fun AndroidZchatCompose(")
        assertTrue("fixture: AndroidChat.kt has no AndroidZchatCompose", start >= 0)
        val end = src.indexOf("\nfun ", start + 1).let { if (it < 0) src.length else it }
        val body = src.substring(start, end)
        val call = Regex("""onConfirm\s*=\s*\{\s*viewModel\.confirmPaidAction\(([^)]*)\)""").find(body)
        assertNotNull("fixture: AndroidZchatCompose's dialog has no onConfirm calling viewModel.confirmPaidAction", call)
        val line = src.substring(0, start + call!!.range.first).count { it == '\n' } + 1
        assertTrue(
            "AndroidZchatCompose's Pay ($path:$line) is `viewModel.confirmPaidAction(${call.groupValues[1]})`: it names no " +
                "question id, so it pays whatever question is open when the tap runs",
            call.groupValues[1].contains("questionId", ignoreCase = true),
        )
    }

    private companion object {
        const val DEARER_BY = 5_000L
        const val CLOCK_START_MS = 1_000_000L

        /** ZC-2618: freezes ZchatComposeVM's guard clock to [clock]; false when the field does not exist. */
        fun installClock(
            vm: ZchatComposeVM,
            clock: () -> Long,
        ): Boolean {
            val field = ZchatComposeVM::class.java.declaredFields.firstOrNull { it.name == "paidQuestionClock" } ?: return false
            field.isAccessible = true
            field.set(vm, clock)
            return true
        }

        /** The id New Chat's open question carries (on the confirmation or on the view model); null without the contract. */
        fun questionIdOf(
            vm: ZchatComposeVM,
            question: PaidActionConfirmation,
        ): Any? {
            question.javaClass.methods
                .firstOrNull { it.name == "getQuestionId" && it.parameterCount == 0 }
                ?.invoke(question)
                ?.let { return it }
            val onVm =
                ZchatComposeVM::class.java.methods.firstOrNull {
                    it.parameterCount == 0 && it.name.startsWith("get") && it.name.endsWith("QuestionId")
                } ?: return null
            val value = onVm.invoke(vm)
            return if (value is StateFlow<*>) value.value else value
        }

        /** Pay naming [id] when the contract exists; else the no-argument Pay AndroidZchatCompose makes today. */
        fun payWith(
            vm: ZchatComposeVM,
            id: Any?,
        ) {
            if (id != null && confirmById(vm, id)) return
            NewChatPriceQuestion.pay(vm)
        }

        /** The Pay tap of the dialog that showed question [id]; false when no `confirmPaidAction(questionId)` exists. */
        fun confirmById(
            vm: ZchatComposeVM,
            id: Any,
        ): Boolean {
            val method =
                ZchatComposeVM::class.java.methods.firstOrNull { it.name == "confirmPaidAction" && it.parameterCount == 1 }
                    ?: return false
            try {
                method.invoke(vm, id)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
            return true
        }
    }
}
