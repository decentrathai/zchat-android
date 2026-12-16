package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.awaitIdle
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.chatViewModelWith
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.consentQuestion
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.installClocks
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.priceQuestion
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.state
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
import java.util.concurrent.atomic.AtomicLong

/**
 * ZC-2621 (b, c) (frozen-clock coverage; Fable and GPT reviews of c144cbce7). Every case freezes `paidQuestionClock`.
 *
 * (b) An Allow naming a consent question that is no longer open (ChatViewModel.grantHandshakeSpendConsent(questionId),
 * :9520-9525) grants nothing: no consent written, nothing sent, the open question stays. Then the open question's own Allow,
 * after its window, grants once.
 *
 * (c) A Shielded first-message Pay whose chat became Tunnel while its question was open re-routes: the Pay lambda
 * (~:19557-19606) calls `sendMessage(costConfirmed = true)`, the Tunnel route (~:7586) queues the message for the relays and
 * starts the bootstrap, and our KEX meets the consent gate (~:6544, :6763). Nothing is paid on-chain without consent, an
 * Allow 0 ms after the consent question opens grants nothing and leaves it open, and the Allow after the window writes the
 * consent.
 *
 * Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AConsentAllowForAStaleOrJustOpenedQuestionGrantsNothingTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        ReRoutedFirstMessageChat.resetProcessState()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
        ReRoutedFirstMessageChat.resetProcessState()
    }

    /** (b): the held KEXACK world of [AnAllowRightAfterTheHandshakeQuestionOpensGrantsNothingTest]. */
    @Test
    fun `an Allow naming a consent question that is no longer open grants nothing, and the open one's Allow grants once`() =
        runBlocking {
            val peer = "usynthetic2621consentstaleid01"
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

            vm.retryKexAckIfResponder(peer)
            awaitIdle(vm)
            val q1 = consentQuestion(vm) ?: throw AssertionError("fixture: the held KEXACK raised no consent question: ${state(vm)}")

            // Q1 goes (the screen's reset) and the question is raised again: Q2, a new id.
            vm.resetSendState()
            vm.retryKexAckIfResponder(peer)
            awaitIdle(vm)
            val q2 = consentQuestion(vm) ?: throw AssertionError("fixture: the re-raise asked nothing: ${state(vm)}")
            assertTrue("fixture: the re-raise kept Q1's id", q2.questionId != q1.questionId)

            // Long after both opened, an Allow naming Q1.
            now.addAndGet(window + 1)
            vm.grantHandshakeSpendConsent(q1.questionId)
            awaitIdle(vm)
            assertFalse("an Allow naming Q1 (${q1.questionId}), no longer open, wrote the standing consent", prefs.consent)
            assertEquals("an Allow naming a question no longer open sent the held KEXACK", 0, seam.proposalRequests.get())
            assertEquals(
                "an Allow naming a question no longer open closed or replaced the open one: ${state(vm)}",
                q2.questionId,
                consentQuestion(vm)?.questionId,
            )

            vm.grantHandshakeSpendConsent(q2.questionId)
            awaitIdle(vm)
            assertTrue("the open question's own Allow after the window wrote no consent", prefs.consent)
            assertEquals("the open question's own Allow did not send the held KEXACK once", 1, seam.proposalRequests.get())
        }

    /** (c): the first-message Pay re-routed to Tunnel meets the consent question, guarded from its open. */
    @Test
    fun `a Shielded first-message Pay re-routed to Tunnel pays nothing without consent, and an Allow at 0 ms grants nothing`() =
        runBlocking {
            val world = ReRoutedFirstMessageChat("usynthetic2621reroutetunnel01", consent = false)
            world.relaysUp()
            val vm = world.viewModel()
            val now = AtomicLong(CLOCK_START_MS)
            assertTrue("fixture: ChatViewModel has no paidQuestionClock", installClocks(vm) { now.get() })
            val window = ChatViewModel.PAID_QUESTION_REPLACE_GUARD_MS

            assertTrue("fixture: the first message was not accepted", world.chat.typeAndSend(vm, TYPED))
            val first = priceQuestion(vm) ?: throw AssertionError("fixture: the first message asked no price: ${state(vm)}")
            assertEquals("fixture: the first-message question does not quote KEX, message and ZBOOT", 3, first.confirmation.onChainMessages)
            assertEquals("fixture: opening the question paid", 0, world.proposals())

            // The chat becomes Tunnel while the question is open; the user taps Pay after reading it.
            world.mode = ConversationMode.TUNNEL
            now.addAndGet(window + 1)
            vm.confirmPaidAction(first.questionId)
            awaitIdle(vm)

            assertEquals(
                "the first-message Pay re-routed to Tunnel paid ${world.proposals()} transaction(s) with no handshake consent " +
                    "(state ${state(vm)})",
                0,
                world.proposals(),
            )
            val ask =
                consentQuestion(vm)
                    ?: throw AssertionError("fixture: the re-routed bootstrap's KEX raised no consent question: ${state(vm)}")

            // An Allow in the instant the consent question opened (the second tap of the double-tap on Pay).
            vm.grantHandshakeSpendConsent(ask.questionId)
            awaitIdle(vm)
            assertFalse("an Allow 0 ms after the re-routed KEX's consent question opened wrote the standing consent", world.consent)
            assertEquals("an Allow inside the guard window paid something", 0, world.proposals())
            assertEquals(
                "an Allow inside the guard window closed or replaced the consent question: ${state(vm)}",
                ask.questionId,
                consentQuestion(vm)?.questionId,
            )

            now.addAndGet(window + 1)
            vm.grantHandshakeSpendConsent(ask.questionId)
            awaitIdle(vm)
            assertTrue("the Allow after the window wrote no consent", world.consent)
            assertFalse("the Allow after the window left the question open", state(vm) is SendMessageState.NeedsHandshakeSpendConsent)
        }

    private companion object {
        const val CLOCK_START_MS = 1_000_000L
        const val TYPED = "synthetic first words to a new contact"
    }
}
