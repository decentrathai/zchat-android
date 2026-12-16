package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.awaitIdle
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.installClocks
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.priceQuestion
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.processWideHolds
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

/**
 * ZC-2622 (high, money; money-path rules 1 and 2; Fable and GPT reviews of round 4). A Shielded first-message Pay whose chat
 * became Tunnel while its question was open re-routes (ChatViewModel.sendMessage → handleNostrRouteIfApplicable, Tunnel,
 * ~:7586): the message goes to the relays' queue and `sendMessage` returns true, so the Pay lambda (~:19570-19606) never
 * runs its `!accepted` clean-up. The question's quoted ZBOOT stays in `unsentZbootQuotes` and its terms stay in
 * `acceptedFirstMessages`, process-wide, with no message on-chain for them.
 *
 * The trace: the chat becomes Shielded again. Our KEX went out in the Tunnel bootstrap (here under the standing consent), so
 * our key exists and the next typed message asks no first-message question (`firstOnChainMessageNeedsKex`, :8619, is false).
 * doSendMessage takes the stale terms as this send's (`acceptedNow`, :22238) and `takeUnsentZbootQuote` (:22510, :22137)
 * writes the stale quote to disk as this send's ZBOOT allowance (`recordZbootQuote`). The stale terms name the mode the Pay
 * was given in (Tunnel, `storedModeOf`, :19585), so `leftConsentMode` (:22685) then refuses the message with
 * RETRY_MODE_CHANGED: an ordinary message the user tapped is not sent, and the allowance it wrote stays on disk. In a
 * Shielded chat that allowance is what lets our ZBOOT go on-chain (`zbootMayPayOnChain`, :5983-5985): the contact's key
 * reply then pays one ZBOOT (17,000 zatoshi) under `ZbootOnChainRule.QUOTED_IN_SHIELDED` (:15774, :1496) for a question
 * whose message never went on-chain, with no fresh question. ZC-590's rule: an allowance is on disk only for a first message
 * the send took for that question.
 *
 * The contract this pins (the fix provides it): after the re-route nothing of the question's quote or terms stays for a
 * later send; a later Shielded message that asks nothing writes no ZBOOT allowance and is sent at its tap.
 *
 * World: [ReRoutedFirstMessageChat] with the standing consent given and the relays up. `paidQuestionClock` frozen.
 * Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AFirstMessageReRoutedToTunnelLeavesNoQuoteForALaterSendTest {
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

    @Test
    fun `a first message re-routed to Tunnel leaves no quoted ZBOOT that a later Shielded message turns into an allowance`() =
        runBlocking {
            val peer = "usynthetic2622reroutequote01"
            val world = ReRoutedFirstMessageChat(peer, consent = true)
            world.relaysUp()
            val vm = world.viewModel()
            val now = AtomicLong(CLOCK_START_MS)
            assertTrue("fixture: ChatViewModel has no paidQuestionClock", installClocks(vm) { now.get() })

            assertTrue("fixture: the first message was not accepted", world.chat.typeAndSend(vm, FIRST))
            val first = priceQuestion(vm) ?: throw AssertionError("fixture: the first message asked no price: ${state(vm)}")
            assertTrue("fixture: the first-message question does not quote our ZBOOT", first.confirmation.includesRelayIdentity)

            // The chat becomes Tunnel while the question is open; Pay after the window.
            world.mode = ConversationMode.TUNNEL
            now.addAndGet(ChatViewModel.PAID_QUESTION_REPLACE_GUARD_MS + 1)
            vm.confirmPaidAction(first.questionId)
            awaitIdle(vm)
            assertTrue("fixture: the re-routed Tunnel bootstrap made no key of ours (no KEX went out)", world.chat.keyCreated())
            assertFalse("fixture: the re-route wrote a ZBOOT allowance at once", peer in world.quoted)
            val paidByReRoute = world.proposals()

            // What the re-route left process-wide for a later send (reported below; the behaviour is what is pinned).
            val quoteLeft = processWideHolds("unsentZbootQuotes", peer)
            val termsLeft = processWideHolds("acceptedFirstMessages", peer)

            // The chat is Shielded again. The next typed message asks nothing (our key exists) and is paid at its tap.
            world.mode = ConversationMode.VAULT
            assertTrue("fixture: the later message was not accepted", world.chat.typeAndSend(vm, LATER))
            assertNull("fixture: the later Shielded message asked a question: ${state(vm)}", priceQuestion(vm))
            val rows =
                world.chat.prefs
                    .getPendingMessages()
                    .map { "${it.status}:${it.failureReason}" }

            assertFalse(
                "a later Shielded message that asked no question wrote a quoted-ZBOOT allowance from the re-routed first " +
                    "message's question (${first.confirmation.onChainMessages} transactions, " +
                    "${first.confirmation.totalCost.value} zat), and it stays on disk (state ${state(vm)}): the contact's key " +
                    "reply now pays our ZBOOT on-chain with no question for it (left by the re-route: " +
                    "unsentZbootQuotes=$quoteLeft, acceptedFirstMessages=$termsLeft)",
                peer in world.quoted,
            )
            assertEquals(
                "the later Shielded message, which asked nothing, was not sent: it took the re-routed question's terms " +
                    "(accepted in Tunnel) as its own and was refused as a mode change (state ${state(vm)}; rows $rows)",
                paidByReRoute + 1,
                world.proposals(),
            )
        }

    private companion object {
        const val CLOCK_START_MS = 1_000_000L
        const val FIRST = "synthetic first words to a new contact"
        const val LATER = "synthetic later words in the Shielded chat"
    }
}
