package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.model.MemberStatus
import co.electriccoin.zcash.ui.screen.chat.model.PaidAction
import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * ZC-2614 (high, money; money-path rule 1 "never pay before the question"; Fable review of 8474a3d4e), the group half.
 * GroupViewModel's ZC-2608 guard arms only for a question that opens within `PAID_QUESTION_REPLACE_GUARD_MS` after a Pay
 * (`openedRightAfterPay`, GroupViewModel.kt:579-581) or that replaces an open one. A re-ask that opens later than the
 * window after its Pay (a tap that waited before it found its plan grew) is unguarded: a Pay naming it at 0 ms pays it.
 *
 * The contract this pins (the fix provides it): every group price question is guarded for the window from the moment it
 * opens; a Pay naming it inside the window pays nothing and leaves it open; after the window the same Pay pays it once.
 * `paidQuestionClock` is frozen here. And the group window is the chat's: GroupViewModel's guard constant equals
 * `ChatViewModel.PAID_QUESTION_REPLACE_GUARD_MS` (or is that constant), since the one shared price dialog holds its Pay
 * for the chat's window.
 *
 * Over the MA3 announcer world (as [AGroupQuestionOpenedByAPayWaitsOutTheGuardTest]). Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AGroupPriceQuestionIsGuardedFromTheMomentItOpensTest {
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

    /** Case (b): A's tap waits longer than the window, then finds its plan grew and asks again. */
    @Test
    fun `a group re-ask that opens after the window from A's Pay is guarded against a Pay with its id at 0 ms`() =
        runBlocking {
            val (vm, f) = groupScreen()
            val now = AtomicLong(CLOCK_START_MS)
            assertTrue("fixture: GroupViewModel has no paidQuestionClock", installClock(vm) { now.get() })
            val window = guardWindowMs()

            val bPaid = AtomicInteger()
            val aRan = AtomicInteger()
            askBeforePaying(vm, PaidAction.GROUP_REMOVE_MEMBER, onChain = 1, onDeclined = {}) {
                aRan.incrementAndGet()
                // The tap waits (a wallet or relay read) longer than the guard window, then finds more to pay and asks again.
                now.addAndGet(window + 1)
                askBeforePaying(vm, PaidAction.GROUP_REMOVE_MEMBER, onChain = 3, onDeclined = {}) { bPaid.incrementAndGet() }
            }
            val a = vm.paidQuestion.value ?: throw AssertionError("fixture: question A did not open")
            now.addAndGet(window + 1)
            f.awaitNewJobs(vm) { vm.confirmPaidAction(a.questionId) }
            assertEquals("fixture: A's tap did not run", 1, aRan.get())
            val b = vm.paidQuestion.value ?: throw AssertionError("fixture: A's tap did not ask again")
            assertTrue("fixture: the re-ask kept A's id", b.questionId != a.questionId)
            assertEquals("fixture: the re-ask does not quote 3 memos", 3, b.confirmation.onChainMessages)

            // A Pay naming B in the instant B opened.
            f.awaitNewJobs(vm) { vm.confirmPaidAction(b.questionId) }

            assertEquals(
                "a Pay with B's id 0 ms after B opened (a group re-ask opened ${window + 1} ms after A's Pay, so outside " +
                    "openedRightAfterPay's window) paid B (${b.confirmation.onChainMessages} memos, " +
                    "${b.confirmation.totalCost.value} zat), a question the admin never read",
                0,
                bPaid.get(),
            )
            assertEquals("a Pay inside B's guard window closed B", b.questionId, vm.paidQuestion.value?.questionId)

            now.addAndGet(window + 1)
            f.awaitNewJobs(vm) { vm.confirmPaidAction(b.questionId) }
            assertEquals("B's own Pay after the window did not pay B exactly once", 1, bPaid.get())
            assertEquals("A's tap ran again", 1, aRan.get())
            assertEquals("B is still open after its Pay", null, vm.paidQuestion.value)
        }

    /** Case (e): one window for both view models (the shared dialog holds its Pay for the chat's window). */
    @Test
    fun `the group guard window is the chat's guard window`() {
        assertEquals(
            "GroupViewModel.PAID_QUESTION_REPLACE_GUARD_MS differs from ChatViewModel.PAID_QUESTION_REPLACE_GUARD_MS: the " +
                "shared price dialog holds its Pay for the chat's window, so a group question would be held for another",
            ChatViewModel.PAID_QUESTION_REPLACE_GUARD_MS,
            GroupViewModel.PAID_QUESTION_REPLACE_GUARD_MS,
        )
        val path = "ui-lib/src/main/java/co/electriccoin/zcash/ui/screen/chat/viewmodel/GroupViewModel.kt"
        val decl =
            Regex("""PAID_QUESTION_REPLACE_GUARD_MS\s*(?::\s*Long\s*)?=\s*([^\n]+)""")
                .find(ChatResourceText.source(path))
                ?.groupValues
                ?.get(1)
                ?.trim()
        assertTrue("fixture: GroupViewModel.kt declares no PAID_QUESTION_REPLACE_GUARD_MS", decl != null)
        val shared = decl!!.contains("ChatViewModel.PAID_QUESTION_REPLACE_GUARD_MS")
        val sameLiteral = decl.replace("_", "").removeSuffix("L") == ChatViewModel.PAID_QUESTION_REPLACE_GUARD_MS.toString()
        assertTrue("GroupViewModel's guard constant ($path) is `$decl`, neither the chat's constant nor its value", shared || sameLiteral)
    }

    private suspend fun groupScreen(): Pair<GroupViewModel, GroupPaidOnceFixture> {
        val admin = MA3.adminPhone(listOf(A to MemberStatus.ACTIVE, B to MemberStatus.ACTIVE, D to MemberStatus.ACTIVE))
        listOf(A, B, D).forEach { MA3.memberPhone(it, admin) }
        net.register()
        val seam = AnnounceSeam()
        val f = GroupPaidOnceFixture().apply { scheduler = this@AGroupPriceQuestionIsGuardedFromTheMomentItOpensTest.scheduler }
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
