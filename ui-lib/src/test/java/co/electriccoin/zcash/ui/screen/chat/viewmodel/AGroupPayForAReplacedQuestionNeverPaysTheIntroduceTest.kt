package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.model.MemberStatus
import co.electriccoin.zcash.ui.screen.chat.model.PaidAction
import co.electriccoin.zcash.ui.screen.chat.model.PaidActionConfirmation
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * ZC-2600 (medium, money-path rule 1 in groups; Fable review of 25c052d6d F4). GroupViewModel's paid questions carry no
 * id: `askBeforePaying` (GroupViewModel.kt:516) overwrites `pendingPaidAction` and `pendingPaidActionDeclined`, and
 * `confirmPaidAction()` (:535) runs whatever waits now. `introduceMembers` asks after its relay pass (a coroutine), so its
 * GROUP_INTRODUCE question can replace another open group question A; a Pay meant for A then pays the introductions, and
 * A's decline (its undo, for a group message the composer's re-arm) never runs.
 *
 * The contract this pins (the fix provides it, the same as ZC-2579 in ChatViewModel): every group question carries an id
 * (a `questionId` on the [PaidActionConfirmation] the screen shows, or a `paidQuestionId` the view model exposes), the
 * dialog's Pay names it (`GroupViewModel.confirmPaidAction(questionId)`); a Pay for a replaced question pays nothing, the
 * replaced question's decline runs once, and the open question pays once on its own Pay (after the replacement guard
 * window, when the fix adds one: `PAID_QUESTION_REPLACE_GUARD_MS`, read on `paidQuestionClock` when present). At HEAD
 * (no id) the dialog's Pay is the no-argument call AndroidChat.kt:2994 makes today, and it pays the 6 introductions.
 *
 * Question A is raised through the view model's own `askBeforePaying` (a group key sync quoted at one on-chain memo whose
 * pay and decline are counted here); the introduce is the real one over the MA3 announcer world (the creator C with A, B
 * and D, none reachable over the relays: 6 pairs), as [MemberAnnounceNeverPaysWithoutQuoteTest]. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AGroupPayForAReplacedQuestionNeverPaysTheIntroduceTest {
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

    @Test
    fun `a Pay meant for a group question the introduce replaced pays nothing, its decline runs, and the introduce pays on its own Pay`() =
        runBlocking {
            val admin = MA3.adminPhone(listOf(A to MemberStatus.ACTIVE, B to MemberStatus.ACTIVE, D to MemberStatus.ACTIVE))
            listOf(A, B, D).forEach { MA3.memberPhone(it, admin) }
            net.register()
            val seam = AnnounceSeam()
            val f = GroupPaidOnceFixture().apply { scheduler = this@AGroupPayForAReplacedQuestionNeverPaysTheIntroduceTest.scheduler }
            val vm = MA3.groupVm(admin, f, seam)
            val now = AtomicLong(CLOCK_START_MS)
            val clockInstalled = installClock(vm) { now.get() }
            MA3.load(vm, f)
            assertEquals("fixture: opening the group paid", 0, seam.proposals.size)

            // Question A: a group control quoted at one on-chain memo; its pay and its decline are counted.
            val aPaid = AtomicInteger()
            val aDeclined = AtomicInteger()
            askA(vm, onDeclined = { aDeclined.incrementAndGet() }, pay = { aPaid.incrementAndGet() })
            val a = vm.paidActionConfirmation.value ?: throw AssertionError("fixture: question A did not open")
            assertEquals("fixture: question A is not the key sync", PaidAction.GROUP_KEY_SYNC, a.action)
            val idA = questionIdOf(vm, a)

            // The admin's introduce tap (or its relay pass ending) raises GROUP_INTRODUCE, which replaces A.
            assertTrue("fixture: GroupViewModel has no introduceMembers", MA3.callGroupVm(vm, f, "introduceMembers"))
            val b = vm.paidActionConfirmation.value ?: throw AssertionError("fixture: the introduce asked nothing")
            assertEquals("fixture: the introduce question did not replace A", PaidAction.GROUP_INTRODUCE, b.action)
            assertEquals("fixture: the introduce does not quote the 6 pairs", 6, b.onChainMessages)
            assertEquals("fixture: something was paid before any Pay", 0, seam.proposals.size)

            // The admin's Pay on A's dialog, which was on screen when the finger came down.
            val tapA = if (idA == null) "confirmPaidAction() (no question id on A)" else "confirmPaidAction($idA)"
            f.awaitNewJobs(vm) { if (idA == null) vm.confirmPaidAction() else confirmById(vm, idA) }

            assertEquals(
                "a Pay on the replaced question A's dialog ($tapA) paid ${seam.proposals.size} introduce memo(s) for " +
                    "GROUP_INTRODUCE (${b.onChainMessages} quoted), a question the admin never confirmed",
                0,
                seam.proposals.size,
            )
            assertEquals("a Pay on A's dialog ran A's own pay after A was replaced", 0, aPaid.get())
            assertEquals(
                "the introduce question replaced A and A's decline did not run once (its undo is lost)",
                1,
                aDeclined.get(),
            )
            assertEquals(
                "a Pay on A's dialog closed the introduce question",
                PaidAction.GROUP_INTRODUCE,
                vm.paidActionConfirmation.value?.action,
            )

            // The introduce's own Pay, with its id (after the replacement guard window, when the fix has one), pays it once.
            val open = vm.paidActionConfirmation.value ?: throw AssertionError("the introduce question is not open")
            val idB = questionIdOf(vm, open)
            assertNotNull(
                "the open group question carries no id (PaidActionConfirmation.questionId or GroupViewModel.paidQuestionId): " +
                    "a Pay cannot name the question it was shown",
                idB,
            )
            val window = guardWindowMs()
            if (clockInstalled) now.addAndGet(window + 1) else Thread.sleep(window + GUARD_MARGIN_MS)
            f.awaitNewJobs(vm) { confirmById(vm, idB!!) }
            assertEquals("the introduce's own Pay did not pay exactly the 6 quoted pairs", 6, seam.proposals.size)
            assertEquals("A was paid by the introduce's Pay", 0, aPaid.get())
            assertEquals("A's decline ran again", 1, aDeclined.get())
        }

    @Test
    fun `the group price dialog names the question it shows`() {
        val src = ChatResourceText.source("ui-lib/src/main/java/co/electriccoin/zcash/ui/screen/chat/AndroidChat.kt")
        val start = src.indexOf("private fun GroupPaidActionDialog(")
        assertTrue("fixture: AndroidChat.kt has no GroupPaidActionDialog", start > 0)
        val dismiss = src.indexOf("onDismiss", start)
        val block = src.substring(start, src.indexOf('\n', dismiss))
        val line = src.substring(0, start).count { it == '\n' } + 1
        assertTrue(
            "GroupPaidActionDialog (AndroidChat.kt:$line) calls the no-argument confirmPaidAction(): its Pay names no question",
            !Regex("""confirmPaidAction\(\s*\)""").containsMatchIn(block),
        )
        assertTrue(
            "GroupPaidActionDialog (AndroidChat.kt:$line) does not pass a question id to confirmPaidAction",
            Regex("""confirmPaidAction\(\s*[\w.]*[qQ]uestionId\s*\)""").containsMatchIn(block),
        )
    }

    private companion object {
        const val CLOCK_START_MS = 1_000_000L
        const val GUARD_FALLBACK_MS = 1_000L
        const val GUARD_MARGIN_MS = 250L

        /** GroupViewModel.askBeforePaying(action, quoted, onDeclined, extraOnChain, pay) for one on-chain key-sync memo. */
        fun askA(
            vm: GroupViewModel,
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
                ask.invoke(vm, PaidAction.GROUP_KEY_SYNC, quoted, onDeclined, 1, pay)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        }

        /** The id of [shown]: on the confirmation, or the view model's id of the open question; null when absent. */
        fun questionIdOf(
            vm: GroupViewModel,
            shown: PaidActionConfirmation,
        ): Any? =
            shown.javaClass.methods
                .firstOrNull { it.name == "getQuestionId" && it.parameterCount == 0 }
                ?.invoke(shown)
                ?: GroupViewModel::class.java.methods
                    .firstOrNull { it.name == "getPaidQuestionId" && it.parameterCount == 0 }
                    ?.invoke(vm)
                    ?.let { if (it is kotlinx.coroutines.flow.StateFlow<*>) it.value else it }

        fun confirmById(
            vm: GroupViewModel,
            id: Any,
        ) {
            val method =
                GroupViewModel::class.java.methods.firstOrNull { it.name == "confirmPaidAction" && it.parameterCount == 1 }
                    ?: throw AssertionError("there is no GroupViewModel.confirmPaidAction(questionId)")
            try {
                method.invoke(vm, id)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        }

        fun guardWindowMs(): Long =
            listOf(GroupViewModel::class.java, ChatViewModel::class.java)
                .firstNotNullOfOrNull { cls ->
                    cls.declaredFields.firstOrNull { it.name == "PAID_QUESTION_REPLACE_GUARD_MS" && Modifier.isStatic(it.modifiers) }
                }?.apply { isAccessible = true }
                ?.get(null) as? Long ?: GUARD_FALLBACK_MS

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
