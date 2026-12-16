package co.electriccoin.zcash.ui.screen.chat.viewmodel

import androidx.lifecycle.viewModelScope
import cash.z.ecc.android.sdk.model.Zatoshi
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ChatMessage
import co.electriccoin.zcash.ui.screen.chat.model.ChatSendCopy
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * ZC-2636, ZC-2640 (coverage; GPT and Fable reviews of round 6). The ZC-2624 fix binds a quoted ZBOOT to the row of the
 * send whose own question quoted it; these pin branches of it that no test held:
 *
 * - ZC-2636: a refused Retry-figure Pay removes its OWN row's staged entry at once (ChatViewModel ~:20199-20205), for the
 *   mode-change refusal and the Accept-first refusal; the round-6 REDs only looked at a later send's allowance.
 * - ZC-2640 (Overlapping case 1): while send B (no ZBOOT quoted, asked nothing) runs, held send A keeps its own entry, and
 *   A, released, writes its allowance owned by A's row.
 * - ZC-2640 (park, then resume): a first message accepted while its funds confirm parks at its gate with its own entry
 *   unstaged (~:22553) and nothing on disk; a block resumes it (~:20846 stages under the row) and its send writes the
 *   allowance owned by that row.
 *
 * World: [ReRoutedFirstMessageChat] with [ZbootOwnerRowStore]. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class QuotedZbootIsBoundToItsOwnRowCoverageTest {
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
    fun `ZC-2636 a Retry-figure Pay refused as a mode change removes its own staged ZBOOT at once`() =
        runBlocking {
            val one = OneScreen("usynthetic2636ownentrymode")
            val asked = one.askRetryFigure()
            one.world.mode = ConversationMode.TUNNEL
            one.now.addAndGet(ChatViewModel.PAID_QUESTION_REPLACE_GUARD_MS + 1)
            one.vm.confirmPaidAction(asked.questionId)
            awaitIdle(one.vm)
            assertEquals(
                "fixture: the Retry-figure Pay was not refused as a mode change (state ${state(one.vm)})",
                ChatSendCopy.RETRY_MODE_CHANGED,
                FirstMessagePlanChat.error(one.vm),
            )
            assertFalse(
                "a Retry-figure Pay refused as a mode change left its own row's quoted ZBOOT staged (unsentZbootQuotes)",
                processWideHolds("unsentZbootQuotes", one.peer),
            )
            assertFalse("the refused Retry-figure Pay wrote an allowance", one.peer in one.world.quoted)
        }

    @Test
    fun `ZC-2636 a Retry-figure Pay refused Accept first removes its own staged ZBOOT at once`() =
        runBlocking {
            val one = OneScreen("usynthetic2636ownentryaccept")
            val asked = one.askRetryFigure()
            one.contactKeyArrives()
            one.now.addAndGet(ChatViewModel.PAID_QUESTION_REPLACE_GUARD_MS + 1)
            one.vm.confirmPaidAction(asked.questionId)
            awaitIdle(one.vm)
            assertEquals(
                "fixture: the Retry-figure Pay was not refused Accept first (state ${state(one.vm)})",
                ChatSendCopy.ACCEPT_FIRST_NOT_SENT,
                FirstMessagePlanChat.error(one.vm),
            )
            assertFalse(
                "a Retry-figure Pay refused Accept first left its own row's quoted ZBOOT staged (unsentZbootQuotes)",
                processWideHolds("unsentZbootQuotes", one.peer),
            )
            assertFalse("the refused Retry-figure Pay wrote an allowance", one.peer in one.world.quoted)
        }

    @Test
    fun `ZC-2640 Overlapping case 1 - the held send A, released after B ran, writes its own allowance owned by its row`() =
        runBlocking {
            val peer = "usynthetic2640overlapakeeps"
            val world = ReRoutedFirstMessageChat(peer, consent = true)
            val store = ZbootOwnerRowStore(world)
            val held = HeldAtTheGate()
            val now = AtomicLong(CLOCK_START_MS)
            world.relaysUp()
            val vmA = store.on(world.viewModel())
            val vmB = store.on(world.viewModel())
            for (vm in listOf(vmA, vmB)) assertTrue("fixture: no paidQuestionClock", installClocks(vm) { now.get() })
            FirstMessagePlanApi.install(vmA, held)
            seedRetryRow(world, vmB, ROW_B)

            assertTrue("fixture: A was not accepted", world.chat.typeAndSend(vmA, A_TEXT))
            val askedA = priceQuestion(vmA) ?: throw AssertionError("fixture: A asked no price: ${state(vmA)}")
            assertTrue("fixture: A's question does not quote our ZBOOT", askedA.confirmation.includesRelayIdentity)
            now.addAndGet(ChatViewModel.PAID_QUESTION_REPLACE_GUARD_MS + 1)
            vmA.confirmPaidAction(askedA.questionId)
            withTimeout(WAIT_MS) { held.atGate.await() }

            store.relayKey = RELAY_KEY
            val paidBeforeB = world.proposals()
            assertTrue("fixture: B's Retry was refused (state ${state(vmB)})", vmB.retryMessage(peer, ROW_B))
            joinScreen(vmB)
            assertTrue(
                "fixture: B was not paid",
                PaymentHarness.eventually(WAIT_MS) { world.proposals() > paidBeforeB && state(vmB) !is SendMessageState.Sending },
            )
            assertFalse("B (its quote had no ZBOOT) wrote an allowance (owner rows ${store.ownerRows})", peer in world.quoted)
            assertTrue("A's own staged ZBOOT is gone after B ran", processWideHolds("unsentZbootQuotes", peer))

            held.release.complete(Unit)
            awaitIdle(vmA, vmB)
            val owner = store.ownerRow()
            assertTrue(
                "A, released after B, did not write its own allowance owned by its row (owner $owner, on disk " +
                    "${store.rowOnDisk(owner)}; owner rows ${store.ownerRows})",
                peer in world.quoted && owner != null && owner != ROW_B && store.rowOnDisk(owner),
            )
        }

    @Test
    fun `ZC-2640 a first message parked for its funds holds no ZBOOT until a block resumes it, then its row owns it`() =
        runBlocking {
            val peer = "usynthetic2640parkresume"
            val world = ReRoutedFirstMessageChat(peer, consent = true)
            val store = ZbootOwnerRowStore(world)
            val now = AtomicLong(CLOCK_START_MS)
            world.relaysUp()
            val vm = store.on(world.viewModel())
            assertTrue("fixture: no paidQuestionClock", installClocks(vm) { now.get() })
            FirstMessagePlanApi.install(
                vm,
                FirstMessagePlanApi.ScriptedCheck("WaitForFunds", "WaitForFunds", "Fundable").proxyOrNull(),
            )

            assertTrue("fixture: the first message was not accepted", world.chat.typeAndSend(vm, A_TEXT))
            val asked = priceQuestion(vm) ?: throw AssertionError("fixture: no price question: ${state(vm)}")
            assertTrue("fixture: the question does not quote our ZBOOT", asked.confirmation.includesRelayIdentity)
            assertTrue("fixture: the question does not wait for funds", asked.confirmation.waitsForFunds)
            now.addAndGet(ChatViewModel.PAID_QUESTION_REPLACE_GUARD_MS + 1)
            vm.confirmPaidAction(asked.questionId)
            awaitIdle(vm)
            val waiting =
                world.chat.prefs
                    .getPendingMessages()
                    .firstOrNull { it.waitsForFunds() }
                    ?: throw AssertionError("fixture: no row waits for its funds (state ${state(vm)})")
            assertEquals("fixture: the parked first message paid something", 0, world.proposals())
            assertFalse("a parked first message kept its quoted ZBOOT staged", processWideHolds("unsentZbootQuotes", peer))
            assertFalse("a parked first message wrote its allowance", peer in world.quoted)

            PaymentHarness.setBlockHeight(vm, HEIGHT)
            world.chat.tick(vm, HEIGHT)
            awaitIdle(vm)
            assertTrue(
                "fixture: the resumed first message was not paid (state ${state(vm)}, row ${world.chat.storedRow(waiting.id)?.status})",
                PaymentHarness.eventually(WAIT_MS) { world.proposals() >= 2 },
            )
            assertTrue(
                "the resumed first message did not write its allowance owned by its own row (owner ${store.ownerRow()}, " +
                    "row ${waiting.id}; owner rows ${store.ownerRows})",
                peer in world.quoted && store.ownerRow() == waiting.id,
            )
        }

    /** One chat screen with a first message stopped above its accepted price (as in the ZC-2624 refused-Retry RED). */
    private class OneScreen(
        val peer: String,
    ) {
        val world = ReRoutedFirstMessageChat(peer, consent = true)
        val now = AtomicLong(CLOCK_START_MS)
        lateinit var vm: ChatViewModel
        private val theirKey = E2EEncryption.generateKeyPair().publicKey

        @Volatile private var arrived = false

        suspend fun askRetryFigure(): SendMessageState.NeedsPaidActionConfirmation {
            world.relaysUp()
            vm = world.viewModel()
            assertTrue("fixture: no paidQuestionClock", installClocks(vm) { now.get() })
            installContactKey()
            val at = Instant.now()
            world.chat.prefs.commitPendingMessage(
                ZchatPreferences.PendingMessageData(
                    id = ROW_STOPPED,
                    text = STOPPED_TEXT,
                    timestampMillis = at.toEpochMilli(),
                    peerAddress = peer,
                    isPending = false,
                    status = MessageStatus.FAILED.name,
                    sendAmountZatoshi = ChatViewModel.DEFAULT_MESSAGE_AMOUNT,
                    submitTracked = true,
                    failureReason = ChatSendCopy.FAILED_ABOVE_ACCEPTED_PRICE,
                    acceptedPriceZatoshi = ACCEPTED_BELOW_THE_NEW_FIGURE,
                ),
            )
            PaymentHarness.setField(
                vm,
                "pendingMessages",
                MutableStateFlow(listOf(shownFailed(ROW_STOPPED, STOPPED_TEXT, peer, at, ChatSendCopy.FAILED_ABOVE_ACCEPTED_PRICE))),
            )
            assertTrue("fixture: Retry of the stopped row was refused (state ${state(vm)})", vm.retryMessage(peer, ROW_STOPPED))
            awaitIdle(vm)
            val asked = priceQuestion(vm) ?: throw AssertionError("fixture: the Retry asked no new figure: ${state(vm)}")
            assertTrue("fixture: the Retry figure does not quote our ZBOOT", asked.confirmation.includesRelayIdentity)
            return asked
        }

        /** The contact's key exchange arrives: their key stored, received, waiting for the user's Accept. */
        fun contactKeyArrives() {
            arrived = true
        }

        private fun installContactKey() {
            val inner = world.prefs
            val wrapped =
                Proxy.newProxyInstance(
                    ZchatPreferences::class.java.classLoader,
                    arrayOf(ZchatPreferences::class.java),
                ) { p, method, args ->
                    val forPeer = args?.firstOrNull() == peer
                    when {
                        forPeer && method.name == "getE2EPeerPublicKey" -> theirKey.takeIf { arrived }
                        forPeer && method.name == "getReceivedKexPubkey" -> theirKey.takeIf { arrived }
                        forPeer && method.name == "getInboundKexAwaitingAccept" -> theirKey.takeIf { arrived }
                        method.name == "toString" -> "ContactKeyOnCue"
                        method.name == "hashCode" -> System.identityHashCode(p)
                        method.name == "equals" -> p === args?.get(0)
                        else ->
                            try {
                                method.invoke(inner, *(args ?: emptyArray()))
                            } catch (e: InvocationTargetException) {
                                throw e.targetException
                            }
                    }
                } as ZchatPreferences
            PaymentHarness.setField(vm, "zchatPreferences", wrapped)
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

    private companion object {
        const val CLOCK_START_MS = 1_000_000L
        const val WAIT_MS = 5_000L
        const val HEIGHT = 3_500_100L
        const val B_ACCEPTED = 100_000L
        const val ACCEPTED_BELOW_THE_NEW_FIGURE = 20_000L
        const val ROW_B = "pending_2640overlaprowb"
        const val ROW_STOPPED = "pending_2636stoppedrow"
        const val A_TEXT = "synthetic first words from screen A"
        const val B_TEXT = "synthetic first words from screen B"
        const val STOPPED_TEXT = "synthetic first words that stopped above their price"
        const val RELAY_KEY = "1111111111111111111111111111111111111111111111111111111111111111"

        fun shownFailed(
            id: String,
            text: String,
            peer: String,
            at: Instant,
            reason: String,
        ) = ChatMessage(
            id = id,
            txId = null,
            text = text,
            timestamp = at,
            isOutgoing = true,
            peerAddress = peer,
            isPending = false,
            status = MessageStatus.FAILED,
            sendAmountZatoshi = ChatViewModel.DEFAULT_MESSAGE_AMOUNT,
            failureReason = reason,
        )

        /** A FAILED first message on [vm]'s screen with an accepted price that covers its KEX and message (not its ZBOOT). */
        fun seedRetryRow(
            world: ReRoutedFirstMessageChat,
            vm: ChatViewModel,
            id: String,
        ) {
            val at = Instant.now()
            world.chat.prefs.commitPendingMessage(
                ZchatPreferences.PendingMessageData(
                    id = id,
                    text = B_TEXT,
                    timestampMillis = at.toEpochMilli(),
                    peerAddress = world.peer,
                    isPending = false,
                    status = MessageStatus.FAILED.name,
                    sendAmountZatoshi = ChatViewModel.DEFAULT_MESSAGE_AMOUNT,
                    submitTracked = true,
                    failureReason = ChatSendCopy.FIRST_MESSAGE_PLAN_UNCHECKED_ROW,
                    acceptedPriceZatoshi = B_ACCEPTED,
                ),
            )
            PaymentHarness.setField(
                vm,
                "pendingMessages",
                MutableStateFlow(listOf(shownFailed(id, B_TEXT, world.peer, at, ChatSendCopy.FIRST_MESSAGE_PLAN_UNCHECKED_ROW))),
            )
        }

        suspend fun joinScreen(vm: ChatViewModel) {
            withTimeout(WAIT_MS) {
                vm.viewModelScope.coroutineContext.job.children
                    .forEach { it.join() }
            }
        }
    }
}
