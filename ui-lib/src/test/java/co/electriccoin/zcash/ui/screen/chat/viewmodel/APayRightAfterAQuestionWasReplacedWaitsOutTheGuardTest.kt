package co.electriccoin.zcash.ui.screen.chat.viewmodel

import cash.z.ecc.android.sdk.model.WalletBalance
import cash.z.ecc.android.sdk.model.Zatoshi
import co.electriccoin.zcash.ui.common.usecase.Zc101FakeAccountDataSource
import co.electriccoin.zcash.ui.common.usecase.syntheticZashiAccount
import co.electriccoin.zcash.ui.screen.chat.model.FirstMessagePlan
import co.electriccoin.zcash.ui.screen.chat.model.FirstMessagePlanCheck
import co.electriccoin.zcash.ui.screen.chat.model.PaidAction
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicLong

/**
 * ZC-2579 round 2 (high, money; money-path rule 1 "never pay before the question"; Fable review of 25c052d6d). The fix
 * binds a Pay to the question id its dialog showed, but a question B that replaces an open question A takes the dialog's
 * place in the same frame: a finger that came down aiming at A's Pay button lands on B's, and that tap carries B's id
 * (the dialog now shows B). B is then paid under a question the user never read.
 *
 * The contract this pins (the fix provides it): a Pay with B's id that arrives within [GUARD_NAME] (suggested
 * [GUARD_FALLBACK_MS] ms) after B replaced an open question pays nothing and leaves B open; after the window, B's Pay pays
 * B once. The window is read on an injectable clock, `ChatViewModel.paidQuestionClock: (() -> Long)?` (null = the
 * elapsed-time clock, as `ttlClock` is for disappearing messages); this test drives it so no real time passes. At HEAD
 * (25c052d6d) there is no window: B's Pay right after the replacement pays the one-transaction bundle.
 *
 * Source pin (same issue): AndroidChat.kt's two ChatViewModel price dialogs name the question they show
 * (`confirmPaidAction(ask.questionId)`, never the no-argument form) and wrap the dialog in `key(ask.questionId)`, so a
 * replaced question's dialog is a new composition (its button state and any pressed state are not carried over to B).
 *
 * Over [BundleChat] (a Shielded chat with a new contact, the standing consent granted), as
 * [APayTapPaysOnlyTheQuestionItWasShownTest]. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class APayRightAfterAQuestionWasReplacedWaitsOutTheGuardTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        BundleChat.resetProcess()
        forgetProcessHolds()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
        BundleChat.resetProcess()
        forgetProcessHolds()
    }

    @Test
    fun `a Pay with B's id inside the guard window after B replaced A pays nothing, and after the window B pays once`() =
        runBlocking {
            val world = BundleChat(PEER)
            val vm = world.screen()
            // The guard's clock, frozen: the whole first part happens at one instant.
            val now = AtomicLong(CLOCK_START_MS)
            val clockInstalled = installClock(vm) { now.get() }
            val window = guardWindowMs()

            val gate = CompletableDeferred<Unit>()
            val planEntered = CompletableDeferred<Unit>()
            PaymentHarness.setField(
                vm,
                "firstMessagePlanCheck",
                FirstMessagePlanCheck { _, _, _ ->
                    planEntered.complete(Unit)
                    gate.await()
                    FirstMessagePlan.Fundable
                },
            )

            // The user sends a first message; its plan check (before its price question) is still running.
            vm.saveDraft(PEER, BundleChat.TEXT)
            val accepted = vm.sendMessage(PEER, BundleChat.TEXT)
            if (accepted) vm.clearDraft(PEER)
            assertTrue("fixture: the first message was not accepted behind its plan check", accepted)
            assertTrue("fixture: the plan check did not start", PaymentHarness.eventually { planEntered.isCompleted })

            // Question A opens: the disappearing timer (one paid transaction), read under a funded account for this tap only.
            val accounts = ChatViewModel::class.java.getDeclaredField("accountDataSource").apply { isAccessible = true }
            val worldAccounts = accounts.get(vm)
            val base = syntheticZashiAccount()
            val funded = base.copy(unified = base.unified.copy(ironwood = WalletBalance(Zatoshi(FUNDED), Zatoshi(0), Zatoshi(0))))
            AutoSpendVm.setField(vm, "accountDataSource", Zc101FakeAccountDataSource(funded))
            vm.setDisappearingTtl(PEER, TTL_SECONDS)
            accounts.set(vm, worldAccounts)
            val a = world.question(vm) ?: throw AssertionError("fixture: no timer question: ${HandshakeHarness.sendMessageState(vm)}")
            assertEquals("fixture: question A is not the timer", PaidAction.DISAPPEARING_TIMER, a.confirmation.action)

            // The plan check answers: question B (the first contact in one transaction) replaces A on screen.
            gate.complete(Unit)
            assertTrue(
                "fixture: the first message's question B did not replace A: ${HandshakeHarness.sendMessageState(vm)}",
                PaymentHarness.eventually(QUESTION_MS) { world.questionAction(vm) == BundleSeams.PAID_ACTION },
            )
            HandshakeHarness.awaitIdle(vm)
            val b = world.question(vm) ?: throw AssertionError("fixture: B is not open")
            val idB = questionIdOf(b) ?: throw AssertionError("fixture: B carries no question id (ZC-2579 round 1 is absent)")
            assertEquals("fixture: something was built before any Pay", 0 to 0, world.funds.proposed.size to world.funds.submits.get())

            // The finger aimed at A's Pay lands on B's dialog in the same instant: the tap carries B's id.
            confirmById(vm, idB)
            HandshakeHarness.awaitIdle(vm)
            world.settled()

            assertEquals(
                "a Pay with B's id 0 ms after B replaced the open question A (inside the $GUARD_NAME window of $window ms; " +
                    "clock injected: $clockInstalled) built ${world.funds.proposed.size} payment(s) " +
                    "${world.funds.proposed.map(Zip321Request::kinds)} and paid ${world.funds.paidFigures.sum()} zat in " +
                    "${world.funds.submits.get()} transaction(s) for B (${b.confirmation.action}, " +
                    "${b.confirmation.totalCost.value} zat): the tap may have been aimed at A",
                0 to 0,
                world.funds.proposed.size to world.funds.submits.get(),
            )
            assertEquals(
                "a Pay inside the guard window closed question B instead of leaving it open: ${HandshakeHarness.sendMessageState(vm)}",
                BundleSeams.PAID_ACTION,
                world.questionAction(vm),
            )

            // After the window, B's own Pay pays B once.
            assertTrue(
                "ChatViewModel has no injectable clock for the guard window (paidQuestionClock: (() -> Long)?): " +
                    "the window cannot be tested without real time",
                clockInstalled,
            )
            now.addAndGet(window + 1)
            val openB = world.question(vm) ?: throw AssertionError("B is not open after the guarded tap")
            val idOpen = questionIdOf(openB) ?: throw AssertionError("the open question carries no id")
            confirmById(vm, idOpen)
            HandshakeHarness.awaitIdle(vm)
            world.settled()
            assertEquals("B's own Pay after the guard window did not pay B once", 1, world.funds.submits.get())
            assertTrue(
                "B's own Pay after the guard window did not pay the one transaction",
                Zip321Request.isBundle(world.submittedUris().single(), withZboot = true),
            )
        }

    @Test
    fun `AndroidChat's price dialogs name the question they show and are keyed by its id`() {
        val src = ChatResourceText.source("ui-lib/src/main/java/co/electriccoin/zcash/ui/screen/chat/AndroidChat.kt")
        val opens = Regex("""NeedsPaidActionConfirmation\)\?\.let\s*\{\s*(\w+)\s*->""").findAll(src).toList()
        assertEquals("fixture: AndroidChat.kt no longer has the two ChatViewModel price dialogs", 2, opens.size)
        for (open in opens) {
            val ask = open.groupValues[1]
            val line = src.substring(0, open.range.first).count { it == '\n' } + 1
            val dismiss = src.indexOf("onDismiss", open.range.last)
            assertTrue("fixture: no onDismiss after the price dialog at AndroidChat.kt:$line", dismiss > 0)
            val block = src.substring(open.range.first, src.indexOf('\n', dismiss))
            assertTrue(
                "the price dialog at AndroidChat.kt:$line calls the no-argument confirmPaidAction(): its Pay names no question",
                !Regex("""confirmPaidAction\(\s*\)""").containsMatchIn(block),
            )
            assertTrue(
                "the price dialog at AndroidChat.kt:$line does not pass $ask.questionId to confirmPaidAction",
                Regex("""confirmPaidAction\(\s*${Regex.escape(ask)}\.questionId\s*\)""").containsMatchIn(block),
            )
            val keyAt = Regex("""\bkey\(\s*${Regex.escape(ask)}\.questionId\s*\)""").find(block)?.range?.first
            val dialogAt = block.indexOf("PaidActionConfirmDialog(")
            assertTrue(
                "the price dialog at AndroidChat.kt:$line is not wrapped in key($ask.questionId): a question that replaced " +
                    "another keeps the old dialog's composition",
                keyAt != null && dialogAt > keyAt,
            )
        }
    }

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 257902)
        const val TTL_SECONDS = 3_600L
        const val FUNDED = 5_000_000L
        const val QUESTION_MS = 10_000L
        const val CLOCK_START_MS = 1_000_000L

        /** The name the fix gives the window (a ChatViewModel constant), and the value suggested for it. */
        const val GUARD_NAME = "PAID_QUESTION_REPLACE_GUARD_MS"
        const val GUARD_FALLBACK_MS = 1_000L

        /** The fix's window when it exists under [GUARD_NAME]; [GUARD_FALLBACK_MS] otherwise. */
        fun guardWindowMs(): Long =
            ChatViewModel::class.java.declaredFields
                .firstOrNull { it.name == GUARD_NAME && Modifier.isStatic(it.modifiers) }
                ?.apply { isAccessible = true }
                ?.get(null) as? Long ?: GUARD_FALLBACK_MS

        /** Sets `paidQuestionClock` when ChatViewModel has it; false when the seam is absent. */
        fun installClock(
            vm: ChatViewModel,
            clock: () -> Long,
        ): Boolean {
            val field = ChatViewModel::class.java.declaredFields.firstOrNull { it.name == "paidQuestionClock" } ?: return false
            field.isAccessible = true
            field.set(vm, clock)
            return true
        }

        /** The id a question on screen carries (on the state or on its confirmation); null when absent. */
        fun questionIdOf(question: SendMessageState.NeedsPaidActionConfirmation): Any? =
            listOf<Any>(question, question.confirmation).firstNotNullOfOrNull { holder ->
                holder.javaClass.methods
                    .firstOrNull { it.name == "getQuestionId" && it.parameterCount == 0 }
                    ?.invoke(holder)
            }

        /** The Pay tap of the dialog that showed question [id]. */
        fun confirmById(
            vm: ChatViewModel,
            id: Any,
        ) {
            val method =
                ChatViewModel::class.java.methods.firstOrNull { it.name == "confirmPaidAction" && it.parameterCount == 1 }
                    ?: throw AssertionError("there is no confirmPaidAction(questionId)")
            try {
                method.invoke(vm, id)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        }

        /** Empties every process-wide set of declined first contacts (as TheHoldAfterAFirstContactCancelOutlivesTheProcessTest). */
        fun forgetProcessHolds() {
            ChatViewModel::class.java.declaredFields
                .filter { Modifier.isStatic(it.modifiers) && it.name.contains("declin", ignoreCase = true) }
                .forEach { field ->
                    field.isAccessible = true
                    (field.get(null) as? MutableCollection<*>)?.clear()
                    (field.get(null) as? MutableMap<*, *>)?.clear()
                }
        }
    }
}
