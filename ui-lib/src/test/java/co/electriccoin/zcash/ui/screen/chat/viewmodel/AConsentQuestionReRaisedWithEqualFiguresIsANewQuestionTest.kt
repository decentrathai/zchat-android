package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.awaitIdle
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.chatViewModelWith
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

/**
 * ZC-2620 (high, consent; money-path rule 2; Fable and GPT reviews of c144cbce7). [SendMessageState.NeedsHandshakeSpendConsent]
 * keeps `questionId` and `openedAtMs` as vars outside `equals` (SendMessageState.kt:58-71). A consent question Q1 that is
 * displaced (any unconditional `_sendMessageState.value = …`: the screen's `resetSendState()` after a toast, a send's
 * `submittedSendState` at ChatViewModel.kt ~22974) and raised again with the same figures gets a new id (handshakeQuestion,
 * :9497-9512), but Q2 == Q1. A collector that did not run between the two writes (StateFlow conflation, Compose's
 * `collectAsState` with structural equality) skips Q2 as "no change", and StateFlow keeps the Q1 instance itself. The
 * screen keeps Q1's id, `grantHandshakeSpendConsent(Q1.id)` is refused as "no longer open" (:9520-9524), and as long as the
 * figures stay equal every re-raise keeps Q2 (`sameQuestion`), so every Allow the user taps is refused for good.
 *
 * The contract this pins (the fix provides it): two consent questions with different ids are different states, so a
 * screen that holds Q1 observes Q2 and its id; the Allow naming Q2's id, after the guard window, grants once.
 *
 * World: the held KEXACK of [AnAllowRightAfterTheHandshakeQuestionOpensGrantsNothingTest] (real ChatViewModel, use case and
 * repository, [HandshakeHarness]); `paidQuestionClock` and every other `…Clock` field frozen. Keys per run; addresses
 * synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AConsentQuestionReRaisedWithEqualFiguresIsANewQuestionTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        AutoSpendVm.resetProcessState()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
    }

    @Test
    fun `a consent question displaced and raised again with equal figures is a new state the screen observes, and its Allow grants once`() =
        runBlocking {
            val peer = "usynthetic2620consentreraise01"
            val peerKeys = E2EEncryption.generateKeyPair()
            val prefs =
                HandshakePrefs(peer, consent = false).apply {
                    e2ePeerKey[peer] = peerKeys.publicKey
                    receivedKex[peer] = peerKeys.publicKey
                }
            val seam = HandshakeSeam(peer)
            val vm = chatViewModelWith(prefs.proxy, seam)
            val now = AtomicLong(CLOCK_START_MS)
            assertTrue("fixture: ChatViewModel has no paidQuestionClock", installClocks(vm) { now.get() })
            val window = ChatViewModel.PAID_QUESTION_REPLACE_GUARD_MS

            // Q1: the chat open retries the held KEXACK; with no standing consent the question opens (:6765).
            vm.retryKexAckIfResponder(peer)
            awaitIdle(vm)
            val q1 = consentQuestion(vm) ?: throw AssertionError("fixture: the held KEXACK raised no consent question: ${state(vm)}")
            assertTrue("fixture: Q1 carries no id", q1.questionId != 0L)

            // The screen collects the state. It holds Q1 now.
            val screen = MutableStateFlow<SendMessageState>(q1)

            // Q1 is displaced by an unconditional write (the screen's reset after a toast), and in the same frame the next
            // chat open raises the question again for the same held KEXACK: same transactions, same cost.
            vm.resetSendState()
            now.addAndGet(window + 1)
            vm.retryKexAckIfResponder(peer)
            awaitIdle(vm)
            val q2 = consentQuestion(vm) ?: throw AssertionError("fixture: the re-raise asked nothing: ${state(vm)}")
            assertEquals("fixture: the re-raise does not ask the same transactions", q1.pendingPeers, q2.pendingPeers)
            assertEquals("fixture: the re-raise does not ask the same cost", q1.estimatedCost, q2.estimatedCost)
            assertTrue("fixture: the re-raise kept Q1's id (${q1.questionId})", q2.questionId != q1.questionId)
            assertEquals("fixture: something was paid behind the questions", 0, seam.proposalRequests.get())

            assertNotEquals(
                "the re-raised consent question Q2 (id ${q2.questionId}) equals Q1 (id ${q1.questionId}): " +
                    "NeedsHandshakeSpendConsent leaves questionId out of equals, so a collector that missed the reset skips Q2 " +
                    "and the screen keeps Q1's id, whose every Allow is refused as \"no longer open\"",
                q1,
                q2,
            )

            // What the screen's collector keeps when it missed the reset (conflation): the new state replaces the old one.
            screen.value = q2
            val shown = screen.value as SendMessageState.NeedsHandshakeSpendConsent
            assertEquals(
                "the screen still holds Q1 (id ${shown.questionId}) after Q2 (id ${q2.questionId}) was written: an equal " +
                    "state is not delivered, so the dialog's Allow names a question that is no longer open",
                q2.questionId,
                shown.questionId,
            )

            // The Allow of the dialog the screen shows, after the window, grants once.
            now.addAndGet(window + 1)
            vm.grantHandshakeSpendConsent(shown.questionId)
            awaitIdle(vm)
            assertTrue(
                "the Allow of the question on screen (id ${shown.questionId}) wrote no consent: the question open is " +
                    "${(consentQuestion(vm))?.questionId}",
                prefs.consent,
            )
            assertEquals("the Allow did not send the held KEXACK exactly once", 1, seam.proposalRequests.get())
            assertFalse("the Allow left the consent question open", state(vm) is SendMessageState.NeedsHandshakeSpendConsent)
        }

    private companion object {
        const val CLOCK_START_MS = 1_000_000L

        fun state(vm: ChatViewModel): SendMessageState = HandshakeHarness.sendMessageState(vm)

        fun consentQuestion(vm: ChatViewModel): SendMessageState.NeedsHandshakeSpendConsent? =
            state(vm) as? SendMessageState.NeedsHandshakeSpendConsent

        /** Freezes `paidQuestionClock` and every other `…Clock` function field of [vm] to [clock]. */
        fun installClocks(
            vm: ChatViewModel,
            clock: () -> Long,
        ): Boolean {
            val fields =
                ChatViewModel::class.java.declaredFields.filter {
                    it.name.endsWith("Clock") && Function0::class.java.isAssignableFrom(it.type)
                }
            fields.forEach {
                it.isAccessible = true
                it.set(vm, clock)
            }
            return fields.any { it.name == "paidQuestionClock" }
        }
    }
}
