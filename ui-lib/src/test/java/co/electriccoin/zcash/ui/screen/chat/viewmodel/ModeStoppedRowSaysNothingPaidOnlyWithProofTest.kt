package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptState
import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ChatSendCopy
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ZC-2804 (owner test 24 Nov, O5/O7): a reply that went the paid Shielded way and waited for its funds is stopped when the
 * chat becomes Tunnel, with RETRY_MODE_CHANGED: "Keep the original chat mode and accept its message cost before retrying."
 * In Tunnel its Retry is refused (an on-chain row in a relay mode, ChatViewModel ~20167-20174), so the text loops: it says
 * neither that nothing was paid nor what works.
 *
 * Wanted (Fable lane-3-lite critique, required changes 4 and 5): a new reason, `ChatSendCopy.MODE_STOPPED_NOTHING_PAID`
 * (resource `chat_send_mode_stopped_nothing_paid`, EN and ES), that says "Not sent — nothing was paid" and names a next
 * step that works: send it again as a new message (free over the relays) and delete this row. It is chosen from the row
 * re-read from the store after the stop was written, never from the call's own text, and only when all of these hold:
 * the row belongs to this peer and is FAILED and not pending (or still the never-submitted queue state); no submit marker
 * and no txids (as `shieldedLinkRowNeverSubmitted` and the Retry check); no other attempt evidence (superseded txids, as
 * `carriesSendAttempt`); its run paid no setup (not in `rowsWithKexPaid`, none of the three setup-paid reasons); for a
 * bundle row every entry of its set is NOT_SENT. Added here (app-texts rule 2, "never free for a path that can pay"): the
 * chat is now in a relay mode with the contact's relay key bound, so the free new send the text names is real. Otherwise
 * today's text, or "may have been sent". RETRY_MODE_CHANGED keeps its text at its other sites.
 *
 * The pure seam, by name: `model.ModeStoppedRow.reason(row: PendingMessageData?, peerAddress: String, setupPaidInRun:
 * Boolean, bundleSetStates: List<SendAttemptState>?, relayReady: Boolean): String` (bundleSetStates null: not readable).
 * The view-model cases run the real funds-wait stop over [FundsConfirmingChat]. Everything is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ModeStoppedRowSaysNothingPaidOnlyWithProofTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() {
        LiveSenders.resetForTest()
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        FirstMessagePlanChat.resetOwedKexState()
        NostrChatBridge.unregisterPublisher()
    }

    @After
    fun tearDown() {
        kexPaidRows().clear()
        NostrChatBridge.unregisterPublisher()
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
        FirstMessagePlanChat.resetOwedKexState()
        LiveSenders.resetForTest()
    }

    private fun nothingPaid(): String = FirstMessagePlanChat.copy(NEW_REASON)

    /** The new reason, or null before it exists (a guard case then checks the wording only). */
    private fun nothingPaidOrNull(): String? = runCatching { ChatSendCopy::class.java.getField(NEW_REASON).get(null) as String }.getOrNull()

    // ---- 1. the decision, one case per condition ----

    private fun reason(
        row: ZchatPreferences.PendingMessageData?,
        peer: String = PEER,
        setupPaidInRun: Boolean = false,
        bundleSetStates: List<SendAttemptState>? = null,
        relayReady: Boolean = true,
    ): String {
        val k =
            runCatching { Class.forName(DECISION_CLASS) }.getOrElse {
                throw AssertionError("there is no decision for a mode-stopped row's text ($DECISION_CLASS)")
            }
        val method =
            k.methods.firstOrNull { it.name == "reason" && it.parameterCount == 5 }
                ?: throw AssertionError("$DECISION_CLASS has no reason(row, peer, setupPaidInRun, bundleSetStates, relayReady)")
        val target = runCatching { k.getField("INSTANCE").get(null) }.getOrNull()
        return try {
            method.invoke(target, row, peer, setupPaidInRun, bundleSetStates, relayReady) as String
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    private val stopped =
        ZchatPreferences.PendingMessageData(
            id = "pending_zc2804_stopped",
            text = "synthetic zc2804 reply",
            timestampMillis = 1_000L,
            peerAddress = PEER,
            isPending = false,
            status = MessageStatus.FAILED.name,
            sendAmountZatoshi = 1_000L,
            submitTracked = true,
            acceptedPriceZatoshi = 17_000L,
            acceptedMode = ConversationMode.VAULT.name,
        )

    private fun assertNotNothingPaid(
        why: String,
        text: String,
    ) {
        nothingPaidOrNull()?.let { assertNotEquals("$why, yet the row says nothing was paid", it, text) }
        assertFalse("$why, yet the row says nothing was paid: $text", text.contains("nothing was paid", ignoreCase = true))
    }

    @Test
    fun `a stopped row with every proof says nothing was paid`() {
        assertEquals("a never-submitted FAILED row does not say nothing was paid", nothingPaid(), reason(stopped))
        val queued = stopped.copy(isPending = true, status = MessageStatus.SENDING.name)
        assertEquals("a row still in the never-submitted queue state does not say nothing was paid", nothingPaid(), reason(queued))
        val bundle = stopped.copy(firstContactBundle = "synthetic-bundle")
        assertEquals(
            "a bundle row whose whole set is NOT_SENT does not say nothing was paid",
            nothingPaid(),
            reason(bundle, bundleSetStates = listOf(SendAttemptState.NOT_SENT, SendAttemptState.NOT_SENT)),
        )
    }

    @Test
    fun `a row the store did not give back does not say nothing was paid`() {
        assertNotNothingPaid("the row was not read", reason(null))
    }

    @Test
    fun `a row of another contact does not say nothing was paid`() {
        assertNotNothingPaid("the row belongs to another contact", reason(stopped, peer = "usyntheticzc2804another00001"))
    }

    @Test
    fun `a row still in flight does not say nothing was paid`() {
        assertNotNothingPaid("the row is pending, not FAILED", reason(stopped.copy(isPending = true, submitTracked = false)))
        assertNotNothingPaid("the row is FAILED yet pending", reason(stopped.copy(isPending = true, status = MessageStatus.FAILED.name)))
        assertNotNothingPaid("the row is SENT", reason(stopped.copy(status = MessageStatus.SENT.name)))
    }

    @Test
    fun `a row whose submit started or that holds a txid does not say nothing was paid`() {
        assertNotNothingPaid("the row's submit started", reason(stopped.copy(submitStartedAtMillis = 2_000L)))
        assertNotNothingPaid("the row holds a txid", reason(stopped.copy(submittedTxIds = listOf("synthetic-zc2804-txid"))))
    }

    @Test
    fun `a row with other attempt evidence does not say nothing was paid`() {
        assertNotNothingPaid("the row holds a superseded txid", reason(stopped.copy(supersededTxIds = listOf("synthetic-zc2804-old"))))
    }

    @Test
    fun `a row whose run paid a setup does not say nothing was paid`() {
        assertNotNothingPaid("its run paid the key exchange (rowsWithKexPaid)", reason(stopped, setupPaidInRun = true))
        val setupPaidReasons =
            listOf("FAILED_BUILD_TOO_LONG_KEX_PAID", "FAILED_FUNDS_CONFIRMING_SETUP_PAID", "ACCEPT_FIRST_NOT_SENT_SETUP_PAID")
        for (setupPaid in setupPaidReasons) {
            val text = ChatSendCopy::class.java.getField(setupPaid).get(null) as String
            assertNotNothingPaid("its stored reason says a setup was paid ($setupPaid)", reason(stopped.copy(failureReason = text)))
        }
    }

    @Test
    fun `a bundle row whose set is not all NOT_SENT does not say nothing was paid`() {
        val bundle = stopped.copy(firstContactBundle = "synthetic-bundle")
        assertNotNothingPaid("its set was not read", reason(bundle, bundleSetStates = null))
        assertNotNothingPaid("an entry is LIVE", reason(bundle, bundleSetStates = listOf(SendAttemptState.NOT_SENT, SendAttemptState.LIVE)))
        assertNotNothingPaid("an entry is MINED", reason(bundle, bundleSetStates = listOf(SendAttemptState.MINED)))
    }

    @Test
    fun `a chat whose new message would not be free does not name the free new send`() {
        assertNotNothingPaid("the chat is not in a relay mode with a bound relay key", reason(stopped, relayReady = false))
    }

    // ---- 2. the text ----

    @Test
    fun `the text says nothing was paid and names a next step that works, in English and Spanish`() {
        val text = nothingPaid()
        assertNotEquals("the new reason is the old one", ChatSendCopy.RETRY_MODE_CHANGED, text)
        assertTrue("it does not start with 'Not sent — nothing was paid': $text", text.startsWith("Not sent — nothing was paid"))
        for (step in listOf("send it again as a new message", "free over the relays", "delete this row")) {
            assertTrue("it does not say '$step': $text", step in text)
        }
        assertFalse("it sends the user to Retry, which a relay chat refuses for this row: $text", "Retry" in text)
        val id = ChatSendCopy.localizedResource(text) ?: throw AssertionError("the new reason has no string resource")
        assertEquals("chat_send_mode_stopped_nothing_paid", ChatResourceText.stringName(id))
        assertEquals("the resource is not the constant's text", text, ChatResourceText.english(id))
        val es = ChatResourceText.strings("values-es")["chat_send_mode_stopped_nothing_paid"] ?: throw AssertionError("no Spanish text")
        assertNotEquals("the Spanish text is English", text, es)
        assertTrue("the Spanish text does not say nothing was paid: $es", "no se pagó nada" in es)
        assertTrue("the Spanish text does not name the relays: $es", "relays" in es)
        assertTrue(
            "the old Retry text changed",
            ChatResourceText.english(ChatSendCopy.localizedResource(ChatSendCopy.RETRY_MODE_CHANGED)!!) == ChatSendCopy.RETRY_MODE_CHANGED,
        )
    }

    // ---- 3. the real stop: the text comes from the re-read row ----

    private class StopWorld(
        val world: FundsConfirmingChat,
        val vm: ChatViewModel,
        val rowId: String,
        val unreadableAfterStop: AtomicBoolean,
        val relayKeyBound: AtomicBoolean,
    )

    private suspend fun waitingReply(): StopWorld {
        val world = FundsConfirmingChat(PEER)
        val vm = world.screen()
        val row = world.acceptWhileConfirming(vm, TYPED)
        assertTrue("fixture: the reply does not wait for its funds", world.isWaiting(row.id))
        // From here no automatic handshake may pay.
        world.consent = false
        val inner =
            ChatViewModel::class.java
                .getDeclaredField("zchatPreferences")
                .apply { isAccessible = true }
                .get(vm) as ZchatPreferences
        val unreadable = AtomicBoolean(false)
        val armed = AtomicBoolean(false)
        val bound = AtomicBoolean(true)
        val store =
            Proxy.newProxyInstance(ZchatPreferences::class.java.classLoader, arrayOf(ZchatPreferences::class.java)) { _, method, args ->
                when {
                    method.name == "getPeerNostrPubkey" && args?.get(0) == PEER && bound.get() -> ClaimMarkChat.relayKey(2804)
                    method.name == "getPeerNostrRelay" && args?.get(0) == PEER && bound.get() -> RELAY_URL
                    method.name == "getPendingMessages" && armed.get() -> throw IllegalStateException("synthetic: the store cannot be read")
                    else -> {
                        val value =
                            try {
                                method.invoke(inner, *(args ?: emptyArray()))
                            } catch (e: InvocationTargetException) {
                                throw e.targetException
                            }
                        if (method.name == "commitPendingMessage" && unreadable.get()) {
                            val written = args!![0] as ZchatPreferences.PendingMessageData
                            if (written.id == row.id && written.status == MessageStatus.FAILED.name) armed.set(true)
                        }
                        value
                    }
                }
            } as ZchatPreferences
        PaymentHarness.setField(vm, "zchatPreferences", store)
        // A relay message is published through the reply-tag helpers (their constructor values, as ClaimMarkChat sets them).
        AutoSpendVm.setField(vm, "replyRefSentinel", '\u0001')
        AutoSpendVm.setField(vm, "replyRefPrefix", "\u0001RPL:")
        AutoSpendVm.setField(vm, "replyPreviewSep", '\u001f')
        return StopWorld(world, vm, row.id, unreadable, bound)
    }

    /** The answer was sent and Tunnel adopted: the chat's mode is Tunnel now; a block resumes the waiting reply. */
    private fun tunnelAdoptedThenBlock(w: StopWorld) {
        w.world.chat.fixture.mode = ConversationMode.TUNNEL
        w.world.plan = "Fundable"
        w.world.block(w.vm)
    }

    private fun stopText(w: StopWorld): String? = (HandshakeHarness.sendMessageState(w.vm) as? SendMessageState.Error)?.message

    @Test
    fun `a reply stopped by the Tunnel adoption says nothing was paid and how to send it free`() =
        runBlocking {
            val w = waitingReply()
            tunnelAdoptedThenBlock(w)
            assertTrue("fixture: the stopped reply paid", w.world.staysAt(0))
            assertEquals("fixture: a payment was built", 0, w.world.chat.proposals())

            val row = w.world.row()
            assertEquals("fixture: the reply was not stopped", MessageStatus.FAILED.name, row?.status)
            assertEquals("the stopped reply's stored reason", nothingPaid(), row?.failureReason)
            assertEquals("the stop's message", nothingPaid(), stopText(w))
        }

    @Test
    fun `the next step the text names works - the new message is free and the stopped row's Retry pays nothing`() =
        runBlocking {
            val w = waitingReply()
            val published = mutableListOf<String>()
            NostrChatBridge.registerPublisher { payload, _ ->
                published += payload
                NostrChatBridge.PublishResult(1, "synthetic-zc2804-event-${published.size}", 1)
            }
            tunnelAdoptedThenBlock(w)
            assertEquals("fixture: the reply was not stopped", MessageStatus.FAILED.name, w.world.row()?.status)

            val accepted = w.world.chat.typeAndSend(w.vm, AGAIN)
            assertTrue("the new message the text names was refused: ${stopText(w)}", accepted)
            assertEquals("the new message the text calls free built a payment", 0, w.world.chat.proposals())
            assertTrue("the new message the text calls free paid", w.world.staysAt(0))

            w.vm.retryMessage(PEER, w.rowId)
            HandshakeHarness.awaitIdle(w.vm)
            assertEquals("the stopped row's Retry built a payment", 0, w.world.chat.proposals())
            assertTrue("the stopped row's Retry paid", w.world.staysAt(0))
            assertTrue("fixture: nothing went over the relays", published.isNotEmpty())
            assertEquals("the stopped row does not name this next step", nothingPaid(), w.world.row()?.failureReason)
        }

    @Test
    fun `a reply whose run paid its setup does not say nothing was paid`() =
        runBlocking {
            val w = waitingReply()
            kexPaidRows().add(w.rowId)
            tunnelAdoptedThenBlock(w)
            assertEquals("fixture: the reply was not stopped", MessageStatus.FAILED.name, w.world.row()?.status)
            val stored = w.world.row()?.failureReason
            assertNotNothingPaid("its run paid the key exchange", stored.orEmpty())
            assertNotNothingPaid("its run paid the key exchange", stopText(w).orEmpty())
        }

    @Test
    fun `a stop whose row cannot be read back does not say nothing was paid`() =
        runBlocking {
            val w = waitingReply()
            w.unreadableAfterStop.set(true)
            tunnelAdoptedThenBlock(w)
            assertTrue("fixture: the store was never made unreadable (no stop was written)", stopText(w) != null)
            assertNotNothingPaid("the stopped row was not read back", stopText(w).orEmpty())
        }

    @Test
    fun `a stop in a Tunnel chat with no relay key yet does not promise a free new message`() =
        runBlocking {
            val w = waitingReply()
            w.relayKeyBound.set(false)
            tunnelAdoptedThenBlock(w)
            assertEquals("fixture: the reply was not stopped", MessageStatus.FAILED.name, w.world.row()?.status)
            assertNotNothingPaid("no relay key is bound, so a new message is not free", stopText(w).orEmpty())
        }

    @Suppress("UNCHECKED_CAST")
    private fun kexPaidRows(): MutableSet<String> =
        ChatViewModel::class.java
            .getDeclaredField("rowsWithKexPaid")
            .apply { isAccessible = true }
            .get(null) as MutableSet<String>

    private companion object {
        const val PEER = "usyntheticzc2804stoppedrow001"
        const val TYPED = "synthetic zc2804 reply before the answer"
        const val AGAIN = "synthetic zc2804 the same reply, sent again"
        const val NEW_REASON = "MODE_STOPPED_NOTHING_PAID"
        const val DECISION_CLASS = "co.electriccoin.zcash.ui.screen.chat.model.ModeStoppedRow"
        const val RELAY_URL = "wss://relay.zsend.xyz"
    }
}
