package co.electriccoin.zcash.ui.screen.chat.viewmodel

import cash.z.ecc.android.sdk.model.WalletBalance
import cash.z.ecc.android.sdk.model.Zatoshi
import co.electriccoin.zcash.ui.common.usecase.Zc101FakeAccountDataSource
import co.electriccoin.zcash.ui.common.usecase.syntheticZashiAccount
import co.electriccoin.zcash.ui.screen.chat.model.FirstMessagePlan
import co.electriccoin.zcash.ui.screen.chat.model.FirstMessagePlanCheck
import co.electriccoin.zcash.ui.screen.chat.model.PaidAction
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import kotlinx.coroutines.CompletableDeferred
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
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier

/**
 * ZC-2579 (high, money; money-path rule 1 "never pay before the question"). `askBeforePaying` overwrites the one waiting
 * paid tap (`pendingPaidAction`/`Decline`/`Peer`), and `confirmPaidAction()` takes no argument: it runs whatever is waiting
 * now, not what the dialog the user tapped showed. A first message whose plan check answers late replaces an open question
 * A (here a disappearing timer, 1 transaction) with its own price question B (the first contact in one transaction); a Pay
 * tap that was meant for A's dialog then pays B, a question the user never read.
 *
 * The contract this pins (the fix provides it): every price question on screen carries an id (a `questionId` on
 * [SendMessageState.NeedsPaidActionConfirmation] or on its confirmation), and the Pay tap names it
 * (`confirmPaidAction(questionId)`). A Pay for a question that is no longer on screen pays nothing and leaves the current
 * question open; a Pay with the current question's id pays it once. The API is read by reflection so this file compiles
 * before the contract exists; at HEAD (no id) the dialog's tap is the no-argument call the screen makes today
 * (AndroidChat.kt), and it pays B (RED at 7870c3cd7: one bundle INIT+KEX+ZBOOT, 19,000 zat, under no Pay of B's).
 *
 * Over [BundleChat] (a Shielded chat with a new contact, the standing consent granted). Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class APayTapPaysOnlyTheQuestionItWasShownTest {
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
    fun `a Pay tap on a question that another question replaced pays nothing, and the open question pays once on its own Pay`() =
        runBlocking {
            val world = BundleChat(PEER)
            val vm = world.screen()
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

            // Question A opens on screen: the disappearing timer (one paid transaction). Its spendable-margin rule reads the
            // selected account, so a funded account is selected for this tap only (the world's own source is put back).
            val accounts = ChatViewModel::class.java.getDeclaredField("accountDataSource").apply { isAccessible = true }
            val worldAccounts = accounts.get(vm)
            val base = syntheticZashiAccount()
            val funded = base.copy(unified = base.unified.copy(ironwood = WalletBalance(Zatoshi(FUNDED), Zatoshi(0), Zatoshi(0))))
            AutoSpendVm.setField(vm, "accountDataSource", Zc101FakeAccountDataSource(funded))
            vm.setDisappearingTtl(PEER, TTL_SECONDS)
            accounts.set(vm, worldAccounts)
            val a = world.question(vm) ?: throw AssertionError("fixture: no timer question: ${HandshakeHarness.sendMessageState(vm)}")
            assertEquals("fixture: question A is not the timer", PaidAction.DISAPPEARING_TIMER, a.confirmation.action)
            val idA = questionIdOf(a)

            // The plan check answers: question B (the first contact in one transaction) replaces A.
            gate.complete(Unit)
            assertTrue(
                "fixture: the first message's question B did not replace A: ${HandshakeHarness.sendMessageState(vm)}",
                PaymentHarness.eventually(QUESTION_MS) { world.questionAction(vm) == BundleSeams.PAID_ACTION },
            )
            HandshakeHarness.awaitIdle(vm)
            val b = world.question(vm) ?: throw AssertionError("fixture: B is not open")
            world.settled()
            assertEquals("fixture: something was built before any Pay", 0 to 0, world.funds.proposed.size to world.funds.submits.get())

            // The user's Pay on A's dialog, which was on screen when the finger came down.
            val tapA = if (idA == null) "confirmPaidAction() (no question id on A)" else "confirmPaidAction($idA)"
            if (idA == null) vm.confirmPaidAction() else confirmById(vm, idA)
            HandshakeHarness.awaitIdle(vm)
            world.settled()

            assertEquals(
                "a Pay tap on A's dialog ($tapA) built ${world.funds.proposed.size} payment(s) " +
                    "${world.funds.proposed.map(Zip321Request::kinds)} and paid ${world.funds.paidFigures.sum()} zat in " +
                    "${world.funds.submits.get()} transaction(s) for question B (${b.confirmation.action}, " +
                    "${b.confirmation.totalCost.value} zat), which the user never confirmed",
                0 to 0,
                world.funds.proposed.size to world.funds.submits.get(),
            )
            assertEquals(
                "a Pay tap on A's dialog closed question B: ${HandshakeHarness.sendMessageState(vm)}",
                BundleSeams.PAID_ACTION,
                world.questionAction(vm),
            )

            // B's own Pay, with B's id, pays B once — after the ZC-2579 round-2 guard window (1,000 ms after B replaced A),
            // so the user has had time to see B.
            Thread.sleep(1_100L)
            val idB = questionIdOf(world.question(vm) ?: b)
            assertNotNull(
                "the open price question carries no question id (SendMessageState.NeedsPaidActionConfirmation.questionId): " +
                    "a Pay tap cannot name the question it was shown",
                idB,
            )
            assertTrue("there is no confirmPaidAction(questionId)", confirmById(vm, idB!!))
            HandshakeHarness.awaitIdle(vm)
            world.settled()
            assertEquals("B's own Pay did not pay B once", 1, world.funds.submits.get())
            assertTrue(
                "B's own Pay did not pay the one transaction",
                Zip321Request.isBundle(world.submittedUris().single(), withZboot = true),
            )
        }

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 257901)
        const val TTL_SECONDS = 3_600L
        const val FUNDED = 5_000_000L
        const val QUESTION_MS = 10_000L

        /** The id a question on screen carries (on the state or on its confirmation); null when the contract is absent. */
        fun questionIdOf(question: SendMessageState.NeedsPaidActionConfirmation): Any? =
            listOf<Any>(question, question.confirmation).firstNotNullOfOrNull { holder ->
                holder.javaClass.methods
                    .firstOrNull { it.name == "getQuestionId" && it.parameterCount == 0 }
                    ?.invoke(holder)
            }

        /** The Pay tap of the dialog that showed question [id]; false when no `confirmPaidAction(questionId)` exists. */
        fun confirmById(
            vm: ChatViewModel,
            id: Any,
        ): Boolean {
            val method =
                ChatViewModel::class.java.methods.firstOrNull { it.name == "confirmPaidAction" && it.parameterCount == 1 }
                    ?: return false
            try {
                method.invoke(vm, id)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
            return true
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
