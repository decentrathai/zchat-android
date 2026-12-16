package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ChatMessage
import co.electriccoin.zcash.ui.screen.chat.model.ChatSendCopy
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.awaitIdle
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.installClocks
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.priceQuestion
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.processWideHolds
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.state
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.time.Instant
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong

/**
 * ZC-2624 (high, money; money-path rules 1 and 2; Fable review of round 5, finding 1). The Retry of a row stopped above
 * its accepted price (FAILED_ABOVE_ACCEPTED_PRICE) asks its new figure (ChatViewModel.askRetryFigure); with the KEX owed
 * that figure quotes KEX + message + our ZBOOT. Its Pay (~:20194-20197) puts the contact into `unsentZbootQuotes` and then
 * calls `retryMessage(costConfirmed = true)`. When that returns false only `confirmedFormerBundleRetries` is cleaned: the
 * quoted ZBOOT stays, keyed by the contact, for whatever send of that contact reaches `takeUnsentZbootQuote` next.
 *
 * A: the chat became Tunnel while the question was open, so the Pay is refused RETRY_MODE_CHANGED (~:19993-20000). The
 * chat is Shielded again; our key comes to exist (here: we answer the contact's key exchange; our own automatic KEX, e.g.
 * a Tunnel bootstrap, is held while the stopped row stands, firstMessageStoppedForDecision ~:20675). A plain message then
 * asks nothing and its gate (~:22535) writes the stale quote to disk as its ZBOOT allowance.
 * B: the contact's key exchange is waiting for Accept, so the Pay is refused "Accept first" (~:19413-19417). The user
 * accepts; the next typed message asks nothing and writes the same allowance.
 *
 * The allowance is what lets our ZBOOT go on-chain in a Shielded chat (`zbootMayPayOnChain`): the contact's key reply then
 * pays one ZBOOT (17,000 zatoshi) under a question whose message was never sent. ZC-590's rule: an allowance is on disk only
 * for a message whose own question quoted it and that the send took. Pinned on the allowance on disk, as the ZC-2622 RED is.
 *
 * World: [ReRoutedFirstMessageChat] (real ChatViewModel send path, standing consent, relays up), `paidQuestionClock` frozen.
 * The answer (A) and the Accept (B) are stood in for by what the paid answer leaves in the store (our key, our answer
 * marker, no hold): the Accept path (acceptInboundKexRequest, payKexAckOnce) does not read or write `unsentZbootQuotes`.
 * Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ARefusedRetryFigurePayLeavesNoQuotedZbootForALaterSendTest {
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
    fun `A - a Retry-figure Pay refused as a mode change leaves no quoted ZBOOT that a later Shielded message writes`() =
        runBlocking {
            val peer = "usynthetic2624retrymodechange"
            val world = ReRoutedFirstMessageChat(peer, consent = true)
            world.relaysUp()
            val vm = world.viewModel()
            val now = AtomicLong(CLOCK_START_MS)
            assertTrue("fixture: ChatViewModel has no paidQuestionClock", installClocks(vm) { now.get() })
            val contact = WaitingContactKey(world, vm)
            seedStoppedAbovePrice(world, vm, ROW_A)

            val asked = askRetryFigure(world, vm, ROW_A)

            // The chat becomes Tunnel while the Retry question is open; Pay after the guard window.
            world.mode = ConversationMode.TUNNEL
            now.addAndGet(ChatViewModel.PAID_QUESTION_REPLACE_GUARD_MS + 1)
            vm.confirmPaidAction(asked.questionId)
            awaitIdle(vm)
            assertEquals(
                "fixture: the Retry-figure Pay was not refused as a mode change (state ${state(vm)})",
                ChatSendCopy.RETRY_MODE_CHANGED,
                FirstMessagePlanChat.error(vm),
            )
            assertEquals("fixture: the refused Retry paid something", 0, world.proposals())
            val quoteLeftByRefusal = processWideHolds("unsentZbootQuotes", peer)

            // Back in Shielded. Our key comes from answering the contact's key exchange (the stopped row holds our own
            // automatic KEX: firstMessageStoppedForDecision, ~:20675, OwedKex.Busy ~:16191). A plain message then asks
            // nothing, and its send takes it.
            world.mode = ConversationMode.VAULT
            contact.arrives()
            contact.accepted()
            assertTrue("fixture: our key does not exist after the answer", world.chat.keyCreated())
            assertTrue("fixture: the later message was not accepted", world.chat.typeAndSend(vm, LATER))
            assertNull("fixture: the later Shielded message asked a question: ${state(vm)}", priceQuestion(vm))

            assertFalse(
                "a later Shielded message that asked no question wrote a quoted-ZBOOT allowance from a Retry-figure Pay " +
                    "refused as a mode change (${asked.confirmation.onChainMessages} transactions, " +
                    "${asked.confirmation.totalCost.value} zat, never sent); it stays on disk (state ${state(vm)}), so the " +
                    "contact's key reply pays our ZBOOT on-chain with no question for it (left by the refusal: " +
                    "unsentZbootQuotes=$quoteLeftByRefusal; allowance owner rows written: ${contact.ownerRows})",
                peer in world.quoted,
            )
        }

    @Test
    fun `B - a Retry-figure Pay refused Accept first leaves no quoted ZBOOT that the next message after Accept writes`() =
        runBlocking {
            val peer = "usynthetic2624retryacceptfirst"
            val world = ReRoutedFirstMessageChat(peer, consent = true)
            world.relaysUp()
            val vm = world.viewModel()
            val now = AtomicLong(CLOCK_START_MS)
            assertTrue("fixture: ChatViewModel has no paidQuestionClock", installClocks(vm) { now.get() })
            val contact = WaitingContactKey(world, vm)
            seedStoppedAbovePrice(world, vm, ROW_B)

            val asked = askRetryFigure(world, vm, ROW_B)

            // The contact's key exchange arrives while the question is open: it waits for the user's Accept.
            contact.arrives()
            now.addAndGet(ChatViewModel.PAID_QUESTION_REPLACE_GUARD_MS + 1)
            vm.confirmPaidAction(asked.questionId)
            awaitIdle(vm)
            assertEquals(
                "fixture: the Retry-figure Pay was not refused Accept first (state ${state(vm)})",
                ChatSendCopy.ACCEPT_FIRST_NOT_SENT,
                FirstMessagePlanChat.error(vm),
            )
            assertEquals("fixture: the refused Retry paid something", 0, world.proposals())
            assertFalse("fixture: the refused Retry wrote a ZBOOT allowance", peer in world.quoted)
            val quoteLeftByRefusal = processWideHolds("unsentZbootQuotes", peer)

            // The user taps Accept: our answer is paid, our key exists, the hold is gone.
            contact.accepted()

            assertTrue("fixture: the next message was not accepted", world.chat.typeAndSend(vm, LATER))
            assertNull("fixture: the next message asked a question: ${state(vm)}", priceQuestion(vm))

            assertFalse(
                "the next message after Accept, which asked no question, wrote a quoted-ZBOOT allowance from a Retry-figure " +
                    "Pay refused Accept first (${asked.confirmation.onChainMessages} transactions, " +
                    "${asked.confirmation.totalCost.value} zat, never sent); it stays on disk (state ${state(vm)}), so a " +
                    "later key reply pays our ZBOOT on-chain with no question for it (left by the refusal: " +
                    "unsentZbootQuotes=$quoteLeftByRefusal; allowance owner rows written: ${contact.ownerRows})",
                peer in world.quoted,
            )
        }

    /** Taps Retry on [id]: the new figure is asked, quoting KEX + message + our ZBOOT. */
    private suspend fun askRetryFigure(
        world: ReRoutedFirstMessageChat,
        vm: ChatViewModel,
        id: String,
    ) = run {
        assertTrue("fixture: Retry of the stopped row was refused (state ${state(vm)})", vm.retryMessage(world.peer, id))
        awaitIdle(vm)
        val asked = priceQuestion(vm) ?: throw AssertionError("fixture: the Retry asked no new figure: ${state(vm)}")
        assertTrue("fixture: the Retry figure does not quote our ZBOOT", asked.confirmation.includesRelayIdentity)
        assertEquals("fixture: the Retry figure does not quote KEX, message and ZBOOT", 3, asked.confirmation.onChainMessages)
        assertEquals("fixture: the Retry question paid something", 0, world.proposals())
        asked
    }

    /** A first message to the contact that stopped above its accepted price: FAILED, nothing submitted, on disk and shown. */
    private fun seedStoppedAbovePrice(
        world: ReRoutedFirstMessageChat,
        vm: ChatViewModel,
        id: String,
    ) {
        val at = Instant.now()
        world.chat.prefs.commitPendingMessage(
            ZchatPreferences.PendingMessageData(
                id = id,
                text = STOPPED_TEXT,
                timestampMillis = at.toEpochMilli(),
                peerAddress = world.peer,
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
            MutableStateFlow(
                listOf(
                    ChatMessage(
                        id = id,
                        txId = null,
                        text = STOPPED_TEXT,
                        timestamp = at,
                        isOutgoing = true,
                        peerAddress = world.peer,
                        isPending = false,
                        status = MessageStatus.FAILED,
                        sendAmountZatoshi = ChatViewModel.DEFAULT_MESSAGE_AMOUNT,
                        failureReason = ChatSendCopy.FAILED_ABOVE_ACCEPTED_PRICE,
                    ),
                ),
            ),
        )
    }

    /**
     * The contact's key exchange, as the store holds it: absent, then [arrives] (their key stored, received, waiting for
     * Accept), then [accepted] (our answer paid: our key, our answer marker on their key, no hold). Installed over [world]'s
     * store on [vm].
     */
    private class WaitingContactKey(
        world: ReRoutedFirstMessageChat,
        vm: ChatViewModel,
    ) {
        private val peer = world.peer
        private val inner = world.prefs
        private val theirKey = E2EEncryption.generateKeyPair().publicKey

        /** Every owner row the store is given for the contact's ZBOOT allowance (which send wrote it). */
        val ownerRows: MutableList<String?> = Collections.synchronizedList(mutableListOf())

        @Volatile private var stored = false

        @Volatile private var waiting = false

        @Volatile private var answered = false

        fun arrives() {
            stored = true
            waiting = true
        }

        fun accepted() {
            val ours = E2EEncryption.generateKeyPair()
            inner.setE2EOurKeys(peer, ours.publicKey, ours.privateKey)
            waiting = false
            answered = true
        }

        init {
            val wrapped =
                Proxy.newProxyInstance(
                    ZchatPreferences::class.java.classLoader,
                    arrayOf(ZchatPreferences::class.java),
                ) { p, method, args ->
                    val forPeer = args?.firstOrNull() == peer
                    when {
                        forPeer && method.name == "getE2EPeerPublicKey" -> theirKey.takeIf { stored }
                        forPeer && method.name == "getReceivedKexPubkey" -> theirKey.takeIf { stored }
                        forPeer && method.name == "getInboundKexAwaitingAccept" -> theirKey.takeIf { waiting }
                        forPeer && method.name == "getSentKexAckPubkey" -> theirKey.takeIf { answered }
                        method.name == "toString" -> "WaitingContactKey"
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
            PaymentHarness.setField(vm, "zchatPreferences", wrapped)
        }
    }

    private companion object {
        const val CLOCK_START_MS = 1_000_000L
        const val ACCEPTED_BELOW_THE_NEW_FIGURE = 20_000L
        const val ROW_A = "pending_2624retrymodechange"
        const val ROW_B = "pending_2624retryacceptfirst"
        const val STOPPED_TEXT = "synthetic first words that stopped above their price"
        const val LATER = "synthetic later words in the Shielded chat"
    }
}
