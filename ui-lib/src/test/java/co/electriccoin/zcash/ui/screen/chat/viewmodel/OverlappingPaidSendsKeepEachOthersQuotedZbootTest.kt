package co.electriccoin.zcash.ui.screen.chat.viewmodel

import androidx.lifecycle.viewModelScope
import cash.z.ecc.android.sdk.model.Zatoshi
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ChatMessage
import co.electriccoin.zcash.ui.screen.chat.model.ChatSendCopy
import co.electriccoin.zcash.ui.screen.chat.model.FirstMessagePlan
import co.electriccoin.zcash.ui.screen.chat.model.FirstMessagePlanCheck
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.awaitIdle
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.installClocks
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.priceQuestion
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.processWideHolds
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.state
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.time.Instant
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * ZC-2624 (high, money; money-path rules 1 and 2; GPT review of round 5). The quoted-ZBOOT allowance waits in
 * `unsentZbootQuotes`, keyed by the CONTACT, between a question's Pay and the gate where its send takes it
 * (`takeUnsentZbootQuote`, ~:22535). Two paid sends to one contact that overlap (two chat screens, or a queued row and a
 * typed message) share that one entry:
 *
 * 1. Send A's first-message Pay staged its quoted ZBOOT (~:19589) and A's gate is still checking its plan. Send B, whose
 *    own quote has no ZBOOT (the contact's relay key became known meanwhile), is the Retry of a stopped row with an
 *    accepted price: it asks nothing, and the doSendMessage retry (~:22529) adds nothing for it. B reaches the take first
 *    and writes A's quote to disk as B's own allowance (owned by B's row). B must not inherit A's allowance.
 * 2. As 1, but B is a plain Pay on a first-message question that quotes no ZBOOT: that Pay REMOVES the contact's entry
 *    (~:19589, the ZC-2622 else branch), so A's gate then takes nothing and A is sent without the allowance its own
 *    question quoted and its Pay gave. B's no-ZBOOT Pay must not erase A's allowance.
 *
 * Both directions are driven deterministically: A is held at its gate by a plan check that suspends on its second call (the
 * first answers A's question), on its own screen; B runs on a second screen of the same process and store. Pinned on the
 * allowance on disk (and, for 1, the owner row the store is given), as the ZC-2622 RED is.
 *
 * World: [ReRoutedFirstMessageChat] (real ChatViewModel send path, standing consent, relays up), `paidQuestionClock`
 * frozen; a store layer that learns the contact's relay key on cue and records the allowance's owner row. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OverlappingPaidSendsKeepEachOthersQuotedZbootTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() {
        LiveSenders.resetForTest()
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        ReRoutedFirstMessageChat.resetProcessState()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
        ReRoutedFirstMessageChat.resetProcessState()
        LiveSenders.resetForTest()
    }

    @Test
    fun `1 - a send whose own quote has no ZBOOT does not inherit the ZBOOT another send of the contact staged`() =
        runBlocking {
            val two = TwoScreens("usynthetic2624overlapinherit")
            two.start()
            two.seedRetryRowOnB(ROW_B)
            two.payAAndHoldItAtItsGate()

            // The contact's relay key becomes known: B's quote has no ZBOOT. B (Retry of a stopped row, accepted price) asks
            // nothing and reaches its gate while A is still held at its own.
            two.relayKey.known = true
            assertTrue("fixture: B's Retry was refused (state ${state(two.vmB)})", two.vmB.retryMessage(two.peer, ROW_B))
            two.awaitBDone()
            assertTrue("fixture: B was not paid (proposals ${two.world.proposals()})", two.world.proposals() > two.paidBeforeB)

            val ownersOfB = two.relayKey.ownerRows.filter { it == ROW_B }
            assertFalse(
                "send B (row $ROW_B, its quote had no ZBOOT, it asked nothing) wrote the ZBOOT allowance that send A's " +
                    "question quoted and A's Pay staged, while A was still at its gate (owner rows written: " +
                    "${two.relayKey.ownerRows}; B named $ROW_B ${ownersOfB.size} time(s)): B inherited A's allowance",
                two.peer in two.world.quoted,
            )
            two.releaseA()
        }

    @Test
    fun `2 - a no-ZBOOT Pay of another send does not erase the ZBOOT a held send of the contact was given`() =
        runBlocking {
            val two = TwoScreens("usynthetic2624overlaperase")
            two.start()
            two.payAAndHoldItAtItsGate()

            // The contact's relay key becomes known: B's first-message question quotes no ZBOOT; the user pays it.
            two.relayKey.known = true
            two.vmB.saveDraft(two.peer, B_TEXT)
            assertTrue("fixture: B's message was not accepted", two.vmB.sendMessage(two.peer, B_TEXT))
            two.vmB.clearDraft(two.peer)
            two.joinScreen(two.vmB)
            val askedB = priceQuestion(two.vmB) ?: throw AssertionError("fixture: B asked no price: ${state(two.vmB)}")
            assertFalse("fixture: B's question quotes our ZBOOT", askedB.confirmation.includesRelayIdentity)
            two.now.addAndGet(ChatViewModel.PAID_QUESTION_REPLACE_GUARD_MS + 1)
            two.vmB.confirmPaidAction(askedB.questionId)
            two.awaitBDone()
            val stagedAfterB = processWideHolds("unsentZbootQuotes", two.peer)

            // A's gate answers; A is sent.
            val paidBeforeA = two.world.proposals()
            two.releaseA()
            assertTrue(
                "fixture: A was not paid after its gate answered (state ${state(two.vmA)}, error " +
                    "${FirstMessagePlanChat.error(two.vmA)})",
                two.world.proposals() > paidBeforeA,
            )

            assertTrue(
                "send A, whose own question quoted our ZBOOT and whose Pay staged it, was sent without its ZBOOT allowance: " +
                    "send B's Pay on a question that quoted no ZBOOT erased the contact's entry while A was at its gate " +
                    "(unsentZbootQuotes after B: $stagedAfterB; owner rows written: ${two.relayKey.ownerRows})",
                two.peer in two.world.quoted,
            )
        }

    /** Two chat screens of one process on one contact: A (held at its gate by [held]) and B. */
    private class TwoScreens(
        val peer: String,
    ) {
        val world = ReRoutedFirstMessageChat(peer, consent = true)
        val relayKey = RelayKeyOnCue(world)
        val held = HeldAtTheGate()
        val now = AtomicLong(CLOCK_START_MS)
        lateinit var vmA: ChatViewModel
        lateinit var vmB: ChatViewModel
        var paidBeforeB = 0

        suspend fun start() {
            world.relaysUp()
            vmA = world.viewModel()
            vmB = world.viewModel()
            for (vm in listOf(vmA, vmB)) {
                PaymentHarness.setField(vm, "zchatPreferences", relayKey.prefs)
                assertTrue("fixture: ChatViewModel has no paidQuestionClock", installClocks(vm) { now.get() })
            }
            FirstMessagePlanApi.install(vmA, held)
        }

        /** A is typed, asked (quoting our ZBOOT) and paid; its gate's plan check holds it before the take. */
        suspend fun payAAndHoldItAtItsGate() {
            assertTrue("fixture: A was not accepted", world.chat.typeAndSend(vmA, A_TEXT))
            val askedA = priceQuestion(vmA) ?: throw AssertionError("fixture: A asked no price: ${state(vmA)}")
            assertTrue("fixture: A's question does not quote our ZBOOT", askedA.confirmation.includesRelayIdentity)
            now.addAndGet(ChatViewModel.PAID_QUESTION_REPLACE_GUARD_MS + 1)
            vmA.confirmPaidAction(askedA.questionId)
            withTimeout(WAIT_MS) { held.atGate.await() }
            assertTrue("fixture: A's Pay staged no quoted ZBOOT", processWideHolds("unsentZbootQuotes", peer))
            assertFalse("fixture: A wrote its allowance before its gate", peer in world.quoted)
            paidBeforeB = world.proposals()
        }

        /** A FAILED first message on B's screen with an accepted price that covers its KEX and message (not its ZBOOT). */
        fun seedRetryRowOnB(id: String) {
            val at = Instant.now()
            world.chat.prefs.commitPendingMessage(
                ZchatPreferences.PendingMessageData(
                    id = id,
                    text = B_TEXT,
                    timestampMillis = at.toEpochMilli(),
                    peerAddress = peer,
                    isPending = false,
                    status = MessageStatus.FAILED.name,
                    sendAmountZatoshi = ChatViewModel.DEFAULT_MESSAGE_AMOUNT,
                    submitTracked = true,
                    failureReason = ChatSendCopy.FIRST_MESSAGE_PLAN_UNCHECKED_ROW,
                    acceptedPriceZatoshi = B_ACCEPTED,
                ),
            )
            PaymentHarness.setField(
                vmB,
                "pendingMessages",
                MutableStateFlow(
                    listOf(
                        ChatMessage(
                            id = id,
                            txId = null,
                            text = B_TEXT,
                            timestamp = at,
                            isOutgoing = true,
                            peerAddress = peer,
                            isPending = false,
                            status = MessageStatus.FAILED,
                            sendAmountZatoshi = ChatViewModel.DEFAULT_MESSAGE_AMOUNT,
                            failureReason = ChatSendCopy.FIRST_MESSAGE_PLAN_UNCHECKED_ROW,
                        ),
                    ),
                ),
            )
        }

        /** B's screen jobs only (A's held run is in the process-wide send scope, which awaitIdle would join). */
        suspend fun joinScreen(vm: ChatViewModel) {
            withTimeout(WAIT_MS) {
                vm.viewModelScope.coroutineContext.job.children
                    .forEach { it.join() }
            }
        }

        /** B's run has ended: its screen is no longer sending and no further payment arrives. */
        suspend fun awaitBDone() {
            joinScreen(vmB)
            assertTrue(
                "fixture: B's send did not end (state ${state(vmB)})",
                PaymentHarness.eventually(WAIT_MS) { state(vmB) !is SendMessageState.Sending },
            )
            var last = -1
            while (last != world.proposals()) {
                last = world.proposals()
                PaymentHarness.eventually(QUIET_MS) { world.proposals() != last }
            }
        }

        suspend fun releaseA() {
            held.release.complete(Unit)
            awaitIdle(vmA, vmB)
        }
    }

    /** The plan check of A's screen: its first call (A's question) answers Fundable; its second (A's gate) waits for [release]. */
    private class HeldAtTheGate : FirstMessagePlanCheck {
        private val calls = AtomicInteger(0)
        val atGate = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        override suspend fun check(
            destination: String,
            messageMemos: Int,
            amountPerOutput: Zatoshi,
        ): FirstMessagePlan {
            if (calls.incrementAndGet() == 2) {
                atGate.complete(Unit)
                release.await()
            }
            return FirstMessagePlan.Fundable
        }
    }

    /** [world]'s store, with the contact's relay key known from [known] on and every allowance owner row recorded. */
    private class RelayKeyOnCue(
        world: ReRoutedFirstMessageChat,
    ) {
        @Volatile var known = false
        val ownerRows: MutableList<String?> = Collections.synchronizedList(mutableListOf())
        private val peer = world.peer
        private val inner = world.prefs

        val prefs: ZchatPreferences =
            Proxy.newProxyInstance(
                ZchatPreferences::class.java.classLoader,
                arrayOf(ZchatPreferences::class.java),
            ) { p, method, args ->
                val forPeer = args?.firstOrNull() == peer
                when {
                    forPeer && method.name == "getPeerNostrPubkey" -> RELAY_KEY.takeIf { known }
                    method.name == "toString" -> "RelayKeyOnCue"
                    method.name == "hashCode" -> System.identityHashCode(p)
                    method.name == "equals" -> p === args?.get(0)
                    else -> {
                        if (forPeer && method.name == "setZbootQuotedRow") ownerRows += args[1] as String?
                        try {
                            method.invoke(inner, *(args ?: emptyArray()))
                        } catch (e: InvocationTargetException) {
                            throw e.targetException
                        }
                    }
                }
            } as ZchatPreferences
    }

    private companion object {
        const val CLOCK_START_MS = 1_000_000L
        const val WAIT_MS = 5_000L
        const val QUIET_MS = 300L
        const val B_ACCEPTED = 100_000L
        const val ROW_B = "pending_2624overlaprowb"
        const val A_TEXT = "synthetic first words from screen A"
        const val B_TEXT = "synthetic first words from screen B"
        const val RELAY_KEY = "1111111111111111111111111111111111111111111111111111111111111111"
    }
}
