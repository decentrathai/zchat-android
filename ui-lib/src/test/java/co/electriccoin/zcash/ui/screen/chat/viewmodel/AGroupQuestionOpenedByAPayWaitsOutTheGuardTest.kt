package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.model.MemberStatus
import co.electriccoin.zcash.ui.screen.chat.model.PaidAction
import co.electriccoin.zcash.ui.screen.chat.viewmodel.MA3.A
import co.electriccoin.zcash.ui.screen.chat.viewmodel.MA3.B
import co.electriccoin.zcash.ui.screen.chat.viewmodel.MA3.D
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * ZC-2608 (high, money; money-path rule 1 "never pay before the question"; Fable re-review of 86528c33b). The ZC-2600
 * guard (`GroupViewModel.PAID_QUESTION_REPLACE_GUARD_MS`) is armed only when a question replaces one that is still open
 * (GroupViewModel.kt:571, `pendingPaidAction != null`). A Pay clears the open question before its tap runs
 * (`clearPaidQuestion()` then `pay()`), and a tap that finds its plan grew asks again at once: `askForQuotedPlan`
 * (:697-701), `kickMemberQuoted` (:3515-3525) and `askToIntroduce` (:3756-3764). That new, larger question B opens with
 * nothing open, so it is unguarded: the second tap of a double-tap on Pay lands on B's dialog with B's id at 0 ms and
 * pays B, a question the admin never read.
 *
 * The contract this pins (the fix provides it): a question that opens within the guard window after a Pay (or that
 * replaces an open question) refuses a Pay naming it inside that window; nothing is paid and it stays open; after the
 * window its own Pay pays it once. The window is read on `paidQuestionClock`, frozen here so no real time passes.
 *
 * Over the MA3 announcer world (as [AGroupPayForAReplacedQuestionNeverPaysTheIntroduceTest]). Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AGroupQuestionOpenedByAPayWaitsOutTheGuardTest {
    private val sendScopes = SendHarnessScopes()
    private val scheduler = TestCoroutineScheduler()
    private val net = RelayNet()

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher(scheduler))
        AutoSpendVm.resetProcessState()
        NostrChatBridge.unregisterPublisher()
        MA3.resetRuntime()
    }

    @After
    fun tearDown() {
        NostrChatBridge.unregisterPublisher()
        MA3.resetRuntime()
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
    }

    /** Case 1: askForQuotedPlan's own re-ask (the shape of every quoted group control). */
    @Test
    fun `a Pay whose plan grew opens a larger question, and a Pay with its id at 0 ms pays nothing until the window passes`() =
        runBlocking {
            val (vm, f) = groupScreen()
            val now = AtomicLong(CLOCK_START_MS)
            assertTrue("fixture: GroupViewModel has no paidQuestionClock", installClock(vm) { now.get() })

            // A control quoted for member A only (A counted as one on-chain memo).
            val plan = CopyOnWriteArrayList(listOf(A))
            val paid = Collections.synchronizedList(mutableListOf<Set<String>>())
            askForQuotedPlan(vm, PaidAction.GROUP_KEY_SYNC, { plan.toList() }, relaysMissed = setOf(A, B)) { quoted ->
                paid += paidRecipientsOf(quoted)
            }
            val a = vm.paidQuestion.value ?: throw AssertionError("fixture: question A did not open")
            assertEquals("fixture: A does not quote one on-chain memo", 1, a.confirmation.onChainMessages)

            // Well after A opened, the plan grows (member B now needs an on-chain memo too) and the admin taps Pay on A.
            now.addAndGet(guardWindowMs() + 1)
            plan += B
            f.awaitNewJobs(vm) { vm.confirmPaidAction(a.questionId) }
            assertEquals("fixture: A's Pay paid although its plan grew", 0, paid.size)
            val b = vm.paidQuestion.value ?: throw AssertionError("fixture: A's Pay did not ask again for the larger plan")
            assertTrue("fixture: the re-ask kept A's id", b.questionId != a.questionId)
            assertEquals("fixture: the re-ask does not quote the 2 memos", 2, b.confirmation.onChainMessages)

            // The second tap of the double-tap lands on B's dialog in the same instant: it carries B's id.
            f.awaitNewJobs(vm) { vm.confirmPaidAction(b.questionId) }

            assertEquals(
                "a Pay with B's id 0 ms after A's Pay opened B (askForQuotedPlan's re-ask, inside the " +
                    "PAID_QUESTION_REPLACE_GUARD_MS window of ${guardWindowMs()} ms) paid ${paid.size} time(s) $paid for a " +
                    "${b.confirmation.onChainMessages}-memo question the admin never read",
                0,
                paid.size,
            )
            assertEquals(
                "a Pay inside the guard window closed B instead of leaving it open",
                b.questionId,
                vm.paidQuestion.value?.questionId,
            )

            now.addAndGet(guardWindowMs() + 1)
            f.awaitNewJobs(vm) { vm.confirmPaidAction(b.questionId) }
            assertEquals("B's own Pay after the window did not pay B exactly once", listOf(setOf(A, B)), paid.toList())
            assertEquals("B is still open after its Pay", null, vm.paidQuestion.value)
        }

    /** Case 1b: a tap that asks again from inside its pay (kickMemberQuoted, askToIntroduce), not through askForQuotedPlan. */
    @Test
    fun `a question a Pay's own tap opens at once is guarded against a Pay with its id at 0 ms`() =
        runBlocking {
            val (vm, f) = groupScreen()
            val now = AtomicLong(CLOCK_START_MS)
            assertTrue("fixture: GroupViewModel has no paidQuestionClock", installClock(vm) { now.get() })

            val bPaid = AtomicInteger()
            val aRan = AtomicInteger()
            askBeforePaying(vm, PaidAction.GROUP_REMOVE_MEMBER, onChain = 1, onDeclined = {}) {
                aRan.incrementAndGet()
                // What kickMemberQuoted / askToIntroduce do when the plan grew: ask again for more, nothing sent.
                askBeforePaying(vm, PaidAction.GROUP_REMOVE_MEMBER, onChain = 3, onDeclined = {}) { bPaid.incrementAndGet() }
            }
            val a = vm.paidQuestion.value ?: throw AssertionError("fixture: question A did not open")
            now.addAndGet(guardWindowMs() + 1)
            f.awaitNewJobs(vm) { vm.confirmPaidAction(a.questionId) }
            assertEquals("fixture: A's tap did not run", 1, aRan.get())
            val b = vm.paidQuestion.value ?: throw AssertionError("fixture: A's tap did not ask again")
            assertEquals("fixture: the re-ask does not quote 3 memos", 3, b.confirmation.onChainMessages)

            f.awaitNewJobs(vm) { vm.confirmPaidAction(b.questionId) }

            assertEquals(
                "a Pay with B's id 0 ms after A's Pay opened B from A's own tap (the kickMemberQuoted / askToIntroduce " +
                    "re-ask) paid B (${b.confirmation.onChainMessages} memos) inside the guard window",
                0,
                bPaid.get(),
            )
            assertEquals("a Pay inside the guard window closed B", b.questionId, vm.paidQuestion.value?.questionId)

            now.addAndGet(guardWindowMs() + 1)
            f.awaitNewJobs(vm) { vm.confirmPaidAction(b.questionId) }
            assertEquals("B's own Pay after the window did not pay B exactly once", 1, bPaid.get())
            assertEquals("A's tap ran again", 1, aRan.get())
        }

    /** Case 3: the guard branch itself, at 0 ms (the round-2 group test only paid B after the window). */
    @Test
    fun `a Pay with B's id at 0 ms after B replaced the open question A pays nothing and leaves B open`() =
        runBlocking {
            val (vm, f) = groupScreen()
            val now = AtomicLong(CLOCK_START_MS)
            assertTrue("fixture: GroupViewModel has no paidQuestionClock", installClock(vm) { now.get() })

            val aPaid = AtomicInteger()
            val aDeclined = AtomicInteger()
            val bPaid = AtomicInteger()
            askBeforePaying(vm, PaidAction.GROUP_KEY_SYNC, onChain = 1, onDeclined = { aDeclined.incrementAndGet() }) {
                aPaid.incrementAndGet()
            }
            val a = vm.paidQuestion.value ?: throw AssertionError("fixture: question A did not open")
            now.addAndGet(guardWindowMs() + 1)
            askBeforePaying(vm, PaidAction.GROUP_REMOVE_MEMBER, onChain = 2, onDeclined = {}) { bPaid.incrementAndGet() }
            val b = vm.paidQuestion.value ?: throw AssertionError("fixture: B did not open")
            assertTrue("fixture: B did not replace A", b.questionId != a.questionId)

            f.awaitNewJobs(vm) { vm.confirmPaidAction(b.questionId) }
            assertEquals("a Pay with B's id 0 ms after B replaced the open A paid B", 0, bPaid.get())
            assertEquals("a Pay with B's id ran A's pay", 0, aPaid.get())
            assertEquals("a Pay inside the guard window closed B", b.questionId, vm.paidQuestion.value?.questionId)
            assertEquals("A's decline did not run exactly once when B replaced it", 1, aDeclined.get())

            now.addAndGet(guardWindowMs() + 1)
            f.awaitNewJobs(vm) { vm.confirmPaidAction(b.questionId) }
            assertEquals("B's own Pay after the window did not pay B exactly once", 1, bPaid.get())
        }

    private suspend fun groupScreen(): Pair<GroupViewModel, GroupPaidOnceFixture> {
        val admin = MA3.adminPhone(listOf(A to MemberStatus.ACTIVE, B to MemberStatus.ACTIVE, D to MemberStatus.ACTIVE))
        listOf(A, B, D).forEach { MA3.memberPhone(it, admin) }
        net.register()
        val seam = AnnounceSeam()
        val f = GroupPaidOnceFixture().apply { scheduler = this@AGroupQuestionOpenedByAPayWaitsOutTheGuardTest.scheduler }
        val vm = MA3.groupVm(admin, f, seam)
        MA3.load(vm, f)
        assertEquals("fixture: opening the group paid", 0, seam.proposals.size)
        return vm to f
    }

    private companion object {
        const val CLOCK_START_MS = 1_000_000L

        fun guardWindowMs(): Long = GroupViewModel.PAID_QUESTION_REPLACE_GUARD_MS

        /** GroupViewModel.askBeforePaying(action, quoted, onDeclined, extraOnChain, pay) for [onChain] memos. */
        fun askBeforePaying(
            vm: GroupViewModel,
            action: PaidAction,
            onChain: Int,
            onDeclined: () -> Unit,
            pay: () -> Unit,
        ) {
            val quotedClass = Class.forName("co.electriccoin.zcash.ui.screen.chat.viewmodel.GroupViewModel\$QuotedFanOut")
            val quoted =
                quotedClass.declaredConstructors
                    .first { it.parameterCount == 2 }
                    .apply { isAccessible = true }
                    .newInstance(emptyList<String>(), emptySet<String>())
            val ask =
                GroupViewModel::class.java.declaredMethods
                    .first { it.name == "askBeforePaying" && it.parameterCount == 5 }
                    .apply { isAccessible = true }
            try {
                ask.invoke(vm, action, quoted, onDeclined, onChain, pay)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        }

        /** GroupViewModel.askForQuotedPlan(action, plan, onDeclined, relaysMissed, pay). */
        fun askForQuotedPlan(
            vm: GroupViewModel,
            action: PaidAction,
            plan: () -> Collection<String>,
            relaysMissed: Set<String>,
            pay: (Any) -> Unit,
        ) {
            val ask =
                GroupViewModel::class.java.declaredMethods
                    .first { it.name == "askForQuotedPlan" && it.parameterCount == 5 }
                    .apply { isAccessible = true }
            val onDeclined: () -> Unit = {}
            try {
                ask.invoke(vm, action, plan, onDeclined, relaysMissed, pay)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        }

        @Suppress("UNCHECKED_CAST")
        fun paidRecipientsOf(quoted: Any): Set<String> =
            quoted.javaClass
                .getDeclaredMethod("getPaidRecipients")
                .apply { isAccessible = true }
                .invoke(quoted) as Set<String>

        fun installClock(
            vm: GroupViewModel,
            clock: () -> Long,
        ): Boolean {
            val field = GroupViewModel::class.java.declaredFields.firstOrNull { it.name == "paidQuestionClock" } ?: return false
            field.isAccessible = true
            field.set(vm, clock)
            return true
        }
    }
}
