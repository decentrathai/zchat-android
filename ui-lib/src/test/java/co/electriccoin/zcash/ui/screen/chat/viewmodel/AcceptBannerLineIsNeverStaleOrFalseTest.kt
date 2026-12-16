package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.model.SubmitResult
import co.electriccoin.zcash.ui.screen.chat.model.AutomaticSetupQueue
import co.electriccoin.zcash.ui.screen.chat.model.ChatSendCopy
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ZC-2832 (high), Fable re-review of 58d564aac (ZC-2823), findings 1 (P1), 2, 3 and 4. The request banner's Accept line
 * (`ChatViewModel.acceptNotices`, drawn at ChatDetailView's chat-request banner) is a money status; it must never be stale or
 * false, and every Accept run, with or without a tap, reports on it.
 *
 * Contracts pinned here (money-path rules 1, 3; app-texts rule 2, "never promise more than the code does"):
 * 1. "Nothing paid yet; your Accept goes by itself once your ZEC confirms." ([ChatSendCopy.KEX_ANSWER_WAITS_FOR_FUNDS]) only
 *    while the funds wait for that key stands. Once the wait ends the line never promises "goes by itself":
 *    - the block-resumed run (userTap = false) ended MAY_HAVE_BEEN_SENT: the line says it may have been sent, never "nothing
 *      paid";
 *    - the resumed build failed on a non-funds error once the ZEC was spendable (lightwalletd unreachable);
 *    - the wait passed its one-hour limit.
 * 2. A settled request (its answer sent, [settleChatRequest]) clears that contact's reason, so the banner never says "nothing
 *    was sent" after the answer went, and a later request from the same contact opens with no old line.
 * 3. Allow on the consent question (a run without a tap) whose build fails writes the banner's line (no toast required).
 * 4. The banner can be acknowledged: ChatDetailView wires the request banner's `onNoticeAcknowledged`, AndroidChat routes it to
 *    `ChatViewModel.acknowledgeAcceptNotice(peerAddress)`, and that clears the contact's reason. It pays and arms nothing.
 * 5. While a funds wait stands for the key, the line is the waiting text, not "Your answer is being sent." (nothing has been
 *    submitted while the run waits for a block).
 *
 * Fixtures: [AcceptWaitPhone] (a tap whose build meets "still confirming" and waits for a block) and the
 * AcceptReasonStaysOnTheBannerTest phone ([OpenChatTunnelOfferPhone] over [LedgerWorld]). Every address, key and
 * transaction id is synthetic; no wire or stored format is involved.
 */
class AcceptBannerLineIsNeverStaleOrFalseTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() {
        LedgerTests.setUp(sendScopes)
        clearProcessMemory()
    }

    @After
    fun tearDown() {
        clearProcessMemory()
        LedgerTests.tearDown(sendScopes)
    }

    // ---- 1. The waiting promise ends with the wait ----

    @Test
    fun `a block-resumed Accept that may have been sent says so, never nothing paid or goes by itself`() =
        runBlocking {
            val w = waitStandingAfterTheTap()
            val seam = w.phone.world.seam
            val key = w.phone.hold.getValue(w.phone.world.peer)
            // The SDK stores the answer and its submit is then rejected with its id: MAY_HAVE_BEEN_SENT, not PENDING.
            seam.outcome = { _, ids -> SubmitResult.Failure(ids, REJECT_CODE, "synthetic: rejected after it was stored") }
            w.fundsSpendable()
            resumeOnBlocks(w) { w.submits() > 0 }
            assertEquals("fixture: the resumed run did not submit the answer once", 1, w.submits())
            assertEquals("fixture: the answer was not stored once", 1, seam.stored.size)
            assertEquals(
                "fixture: the request was settled (PENDING), not the MAY_HAVE_BEEN_SENT path",
                key,
                w.phone.hold[w.phone.world.peer],
            )
            assertNull("fixture: the wait still stands after MAY_HAVE_BEEN_SENT", w.vm.acceptWaitingForFunds(w.phone.world.peer))
            w.vm.resetSendState()
            val line = acceptLine(w.vm, w.phone.world.peer)
            assertNotNull("the block-resumed Accept may have been sent and the banner says nothing", line)
            assertFalse(
                "the answer may have been sent and the banner still says it goes by itself: $line",
                BY_ITSELF.containsMatchIn(line!!),
            )
            assertFalse("the answer may have been sent and the banner says nothing was paid: $line", NOTHING_PAID.containsMatchIn(line))
            assertTrue("the banner does not say the answer may have been sent: $line", MAYBE.containsMatchIn(line))
        }

    @Test
    fun `a block-resumed Accept whose build fails once spendable never promises it goes by itself`() =
        runBlocking {
            val w = waitStandingAfterTheTap()
            val seam = w.phone.world.seam
            val built = seam.proposals.get()
            w.fundsSpendable()
            seam.failNextProposalWith = RuntimeException("synthetic: UNAVAILABLE, lightwalletd unreachable")
            resumeOnBlocks(w) { seam.proposals.get() > built }
            assertTrue("fixture: the resumed run did not reach the build", seam.proposals.get() > built)
            assertEquals("fixture: the failed build paid", 0, w.submits())
            assertNull("fixture: the wait still stands after the failed build", w.vm.acceptWaitingForFunds(w.phone.world.peer))
            assertFalse("fixture: the run still holds its claim", w.phone.world.peer in w.vm.acceptsInFlight.value)
            w.vm.resetSendState()
            val line = acceptLine(w.vm, w.phone.world.peer)
            assertFalse(
                "nothing waits any more (the build failed, no wait is armed) and the banner still says the Accept goes by itself: $line",
                line != null && BY_ITSELF.containsMatchIn(line),
            )
        }

    @Test
    fun `a wait past its one-hour limit never leaves the banner promising it goes by itself`() =
        runBlocking {
            val w = waitStandingAfterTheTap()
            expireTheWait(w.phone.world.peer)
            AcceptWaitPhone.tip(w.vm, AcceptWaitPhone.START_TIP)
            HandshakeHarness.awaitIdle(w.vm)
            assertEquals("fixture: the expired wait paid", 0, w.submits())
            assertNull("fixture: the expired wait still reads as standing", w.vm.acceptWaitingForFunds(w.phone.world.peer))
            w.vm.resetSendState()
            val line = acceptLine(w.vm, w.phone.world.peer)
            assertFalse(
                "the wait passed its one-hour limit (nothing will go by itself) and the banner still promises it: $line",
                line != null && BY_ITSELF.containsMatchIn(line),
            )
        }

    // ---- 2. Settled: the reason goes ----

    @Test
    fun `a request answered after a failed tap clears its reason, and a later request opens with no old line`() =
        runBlocking {
            val (phone, vm) = tunnelChat(consent = true, spendable = FUNDED)
            phone.world.seam.failNextProposalWith = RuntimeException("synthetic: UNAVAILABLE")
            tap(phone, vm)
            vm.resetSendState()
            assertNotNull("fixture: the failed tap left no reason on the banner", acceptLine(vm, phone.world.peer))
            // The chat open answers the same request (retryKexAckIfResponder): the answer goes and the request is settled.
            vm.retryKexAckIfResponder(phone.world.peer)
            assertTrue("fixture: the chat open did not pay the answer", PaymentHarness.eventually(SETTLE_MS) { submits(phone) == 1 })
            HandshakeHarness.awaitIdle(vm)
            assertNull("fixture: the request was not settled (its hold stands)", phone.hold[phone.world.peer])
            vm.resetSendState()
            val after = acceptLine(vm, phone.world.peer)
            assertNull("the answer was sent and the request settled, yet the banner keeps the failed tap's reason: $after", after)
            phone.heldKex(ConversationMode.TUNNEL)
            val later = acceptLine(vm, phone.world.peer)
            assertNull("a later request from the same contact opens with the old request's line: $later", later)
        }

    @Test
    fun `a waiting Accept that the block pays clears the waiting line`() =
        runBlocking {
            val w = waitStandingAfterTheTap()
            w.fundsSpendable()
            resumeOnBlocks(w) { w.submits() > 0 }
            assertEquals("fixture: the funded block did not pay the one answer", 1, w.submits())
            assertNull("fixture: the request was not settled (its hold stands)", w.phone.hold[w.phone.world.peer])
            w.vm.resetSendState()
            val line = acceptLine(w.vm, w.phone.world.peer)
            assertNull("the answer was paid and the request settled, yet the banner still says: $line", line)
        }

    // ---- 3. A run without a tap reports ----

    @Test
    fun `Allow on the consent question whose build fails writes the banner line`() =
        runBlocking {
            val (phone, vm) = tunnelChat(consent = false, spendable = FUNDED, modeUnset = true)
            val seam = phone.world.seam
            val ask = tap(phone, vm)
            assertTrue(
                "fixture: a funded Accept was not asked the consent question: $ask",
                ask is SendMessageState.NeedsHandshakeSpendConsent,
            )
            assertEquals("fixture: the question built an answer", 0, proposals(phone))
            seam.failNextProposalWith = RuntimeException("synthetic: UNAVAILABLE, lightwalletd unreachable")
            vm.grantHandshakeSpendConsent()
            assertTrue(
                "fixture: Allow did not reach the answer's build",
                PaymentHarness.eventually(SETTLE_MS) { proposals(phone) >= 1 },
            )
            assertTrue(
                "fixture: the Allow run still holds its claim",
                PaymentHarness.eventually(SETTLE_MS) { phone.world.peer !in vm.acceptsInFlight.value },
            )
            HandshakeHarness.awaitIdle(vm)
            assertEquals("fixture: the failed build paid", 0, submits(phone))
            vm.resetSendState()
            val line = acceptLine(vm, phone.world.peer)
            assertNotNull(
                "Allow's answer failed to build and the banner says nothing: \"being sent\" went, Accept is enabled again, no word why",
                line,
            )
            assertFalse("after the failed build the banner still says the answer is being sent: $line", BEING_SENT.containsMatchIn(line!!))
            assertFalse("after the failed build the banner promises the Accept goes by itself: $line", BY_ITSELF.containsMatchIn(line))
        }

    // ---- 4. The banner can be acknowledged ----

    @Test
    fun `ChatDetailView wires the request banner's acknowledge and AndroidChat routes it to the view model`() {
        val detailPath = "ui-lib/src/main/java/co/electriccoin/zcash/ui/screen/chat/view/ChatDetailView.kt"
        val src = ChatResourceText.source(detailPath)
        val start = src.indexOf("if (awaitingChatAccept &&")
        assertTrue("fixture: $detailPath has no chat-request banner", start >= 0)
        val end = src.indexOf("R.string.chat_request_accept)", start)
        assertTrue("fixture: $detailPath's request banner has no Accept button", end > start)
        val banner = src.substring(start, end)
        assertTrue("fixture: the request banner draws no acceptNotice", banner.contains("acceptNotice"))
        assertTrue(
            "the request banner's onNoticeAcknowledged is not wired: a standing Accept line holds the banner open and only an " +
                "Accept tap (a spend action) clears it",
            banner.contains("onNoticeAcknowledged ="),
        )
        val chatPath = "ui-lib/src/main/java/co/electriccoin/zcash/ui/screen/chat/AndroidChat.kt"
        assertTrue(
            "$chatPath never calls acknowledgeAcceptNotice: the request banner's acknowledge clears nothing",
            ChatResourceText.source(chatPath).contains("acknowledgeAcceptNotice("),
        )
    }

    @Test
    fun `acknowledging the Accept line clears it and pays nothing`() =
        runBlocking {
            val (phone, vm) = tunnelChat(consent = true, spendable = FUNDED)
            phone.world.seam.failNextProposalWith = RuntimeException("synthetic: UNAVAILABLE")
            tap(phone, vm)
            vm.resetSendState()
            assertNotNull("fixture: the failed tap left no reason on the banner", acceptLine(vm, phone.world.peer))
            val acknowledge =
                ChatViewModel::class.java.methods.firstOrNull {
                    it.name == "acknowledgeAcceptNotice" && it.parameterCount == 1 && it.parameterTypes[0] == String::class.java
                } ?: throw AssertionError(
                    "ChatViewModel has no acknowledgeAcceptNotice(peerAddress): the request banner's line cannot be acknowledged",
                )
            try {
                acknowledge.invoke(vm, phone.world.peer)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
            HandshakeHarness.awaitIdle(vm)
            assertNull("the acknowledged Accept line is still on the banner", acceptLine(vm, phone.world.peer))
            assertEquals("acknowledging the line built an answer", 1, proposals(phone))
            assertEquals("acknowledging the line paid", 0, submits(phone))
            assertNull("acknowledging the line armed a funds wait", vm.acceptWaitingForFunds(phone.world.peer))
        }

    // ---- 5. A standing wait wins over "being sent" ----

    @Test
    fun `while a funds wait stands for the key the line is the waiting text, not being sent`() =
        runBlocking {
            val w = AcceptWaitPhone.acceptedWhileConfirming()
            val peer = w.phone.world.peer
            val inFlight = peer in w.vm.acceptsInFlight.value
            val waiting = w.vm.acceptWaitingForFunds(peer)
            w.vm.resetSendState()
            val line =
                try {
                    acceptLine(w.vm, peer)
                } finally {
                    endTheTappedRunAtTheFundsGate(w)
                }
            assertTrue("fixture: the tapped run does not hold its claim while it waits for a block", inFlight)
            assertNotNull("fixture: no funds wait stands for the key while the run waits for a block", waiting)
            assertEquals("fixture: something was paid while the run waited", 0, w.submits())
            assertNotNull("the Accept waits for its funds and the banner says nothing", line)
            assertFalse(
                "nothing has been submitted (the run waits for the funds) and the banner says the answer is being sent: $line",
                BEING_SENT.containsMatchIn(line!!),
            )
            assertTrue("the banner does not show the waiting text while the funds wait stands: $line", BY_ITSELF.containsMatchIn(line))
        }

    // ---- fixture ----

    /** A tap armed the funds wait; its run then ended at the funds gate with the wait kept (ZC-1375). The chat stays open. */
    private suspend fun waitStandingAfterTheTap(): AcceptWaitPhone {
        val w = AcceptWaitPhone.acceptedWhileConfirming()
        endTheTappedRunAtTheFundsGate(w)
        val peer = w.phone.world.peer
        assertNotNull("fixture: the wait does not stand after the gated run", w.vm.acceptWaitingForFunds(peer))
        assertFalse("fixture: the tapped run still holds its claim", peer in w.vm.acceptsInFlight.value)
        assertEquals(
            "fixture: the waiting line is not the funds-wait text",
            ChatSendCopy.KEX_ANSWER_WAITS_FOR_FUNDS,
            acceptLine(w.vm, peer),
        )
        return w
    }

    /** The waiting run's next attempt is stopped by the funds gate before any build (nothing can pay one handshake yet). */
    private suspend fun endTheTappedRunAtTheFundsGate(w: AcceptWaitPhone) {
        val built = proposals(w.phone)
        w.phone.world.base.consent = false
        w.accounts.set(AcceptWaitPhone.wallet(0L, AcceptWaitPhone.WALLET + AcceptWaitPhone.CONFIRMING))
        w.heights.advance()
        PaymentHarness.eventually(SETTLE_MS) { !w.heights.isWaiting() }
        HandshakeHarness.awaitIdle(w.vm)
        assertEquals("fixture: the gated attempt reached the build", built, proposals(w.phone))
        assertEquals("fixture: the gated attempt paid", 0, w.submits())
    }

    /** New tips reach the screen, one at a time, until [done] or three blocks. */
    private suspend fun resumeOnBlocks(
        w: AcceptWaitPhone,
        done: () -> Boolean,
    ) {
        for (height in AcceptWaitPhone.START_TIP until AcceptWaitPhone.START_TIP + BLOCKS) {
            AcceptWaitPhone.tip(w.vm, height)
            PaymentHarness.eventually(SETTLE_MS, done)
            HandshakeHarness.awaitIdle(w.vm)
            if (done()) return
        }
    }

    /** The standing wait of [peer] reaches its one-hour limit (its `until` is in the past). */
    private fun expireTheWait(peer: String) {
        val wait = processMap("acceptsWaitingForFunds")[peer] ?: throw AssertionError("fixture: no wait stands for the contact")
        val until = wait.javaClass.getDeclaredField("until")
        until.isAccessible = true
        until.setLong(wait, System.currentTimeMillis() - 1L)
    }

    private suspend fun tunnelChat(
        consent: Boolean,
        spendable: Long,
        modeUnset: Boolean = false,
    ): Pair<OpenChatTunnelOfferPhone, ChatViewModel> {
        val accounts = AcceptWaitPhone.SwitchableAccounts(AcceptWaitPhone.wallet(spendable, 0L))
        val mode = if (modeUnset) ConversationMode.VAULT else ConversationMode.TUNNEL
        val phone = OpenChatTunnelOfferPhone(LedgerWorld(mode = mode, consent = consent, accountSource = accounts))
        phone.heldKex(mode)
        if (modeUnset) phone.modes.remove(phone.world.peer)
        val vm = phone.screen()
        PaymentHarness.setField(vm, "synchronizerProvider", HeightFeed().provider)
        return phone to vm
    }

    /** One Accept tap (a fresh screen state); what the screen's send state is after it. */
    private suspend fun tap(
        phone: OpenChatTunnelOfferPhone,
        vm: ChatViewModel,
    ): SendMessageState {
        vm.resetSendState()
        vm.acceptInboundKexRequest(phone.world.peer)
        HandshakeHarness.awaitIdle(vm)
        return HandshakeHarness.sendMessageState(vm)
    }

    private fun proposals(phone: OpenChatTunnelOfferPhone): Int =
        phone.world.seam.proposals
            .get()

    private fun submits(phone: OpenChatTunnelOfferPhone): Int =
        phone.world.seam.submits
            .get()

    private fun acceptLine(
        vm: ChatViewModel,
        peer: String,
    ): String? {
        val flow =
            ChatViewModel::class.java.methods
                .firstOrNull { it.name == "getAcceptNotices" && it.parameterCount == 0 }
                ?.invoke(vm) as StateFlow<*>?
                ?: throw AssertionError("ChatViewModel has no acceptNotices (ZC-2823's banner line)")
        return (flow.value as Map<*, *>)[peer] as String?
    }

    private fun processMap(name: String): MutableMap<*, *> =
        ChatViewModel::class.java
            .declaredClasses
            .plus(ChatViewModel::class.java)
            .firstNotNullOf { owner ->
                owner.declaredFields.firstOrNull { it.name == name }?.let { field ->
                    field.isAccessible = true
                    val holder = if (Modifier.isStatic(field.modifiers)) null else owner.getField("INSTANCE").get(null)
                    field.get(holder) as MutableMap<*, *>
                }
            }

    private fun clearProcessMemory() {
        AcceptWaitPhone.clearProcessMemory()
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        AutomaticSetupQueue.askAgain.clear()
        companionField("keystoneAutomaticSetupExplained").let { (it as AtomicBoolean).set(false) }
        (companionField("kexAckInFlight") as MutableSet<*>).clear()
        (companionField("storagePausedKexAckPeers") as MutableSet<*>).clear()
        (companionField("acceptedChatRequests") as ConcurrentHashMap<*, *>).clear()
    }

    private companion object {
        const val FUNDED = 1_000_000L
        const val SETTLE_MS = 5_000L
        const val BLOCKS = 3L
        const val REJECT_CODE = 18
        val BY_ITSELF = Regex("""by itself""", RegexOption.IGNORE_CASE)
        val BEING_SENT = Regex("""being sent""", RegexOption.IGNORE_CASE)
        val NOTHING_PAID = Regex("""nothing (was )?(sent or )?paid|nothing paid|not sent""", RegexOption.IGNORE_CASE)
        val MAYBE = Regex("""may (already )?have been sent|being checked|checking""", RegexOption.IGNORE_CASE)

        fun companionField(name: String): Any? {
            val field = ChatViewModel::class.java.getDeclaredField(name)
            field.isAccessible = true
            return field.get(null)
        }
    }
}
