package co.electriccoin.zcash.ui.screen.chat.viewmodel

import cash.z.ecc.android.sdk.model.Zatoshi
import co.electriccoin.zcash.ui.common.datasource.InsufficientFundsException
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ZC-2836 (high) and ZC-2837 (medium), Fable re-review of e444659f5 (ZC-2832), findings 1 and 2. The chat-request banner is a
 * money status (money-path rules 1 and 3; app-texts rule 2):
 *
 * 1. While an Accept's answer may have been sent (MAY_HAVE_BEEN_SENT) or could not be finished (Unfinished), and the request
 *    still stands (no settle), the banner never says "Nothing has been paid": its line stays the may-have-been-sent /
 *    unfinished line also after the user acknowledges the banner ([ChatViewModel.acknowledgeAcceptNotice], the banner-body
 *    tap), and the banner's full text is not the plain "Nothing has been paid" request text while such a line stands.
 *    Only a settle (the answer mined, or proven not sent) may clear it.
 * 2. Every Accept run's line reaches the screen that shows the banner: the reasons are kept per contact for the process, not
 *    per view-model instance. The chat list and the chat detail are two instances; every instance runs the block tick, so a
 *    resumed run may end on the list instance first.
 * 3. (ZC-2837) A run that sends nothing is never silent: the chat-open retry of an Accept the user tapped
 *    ([ChatViewModel.retryKexAckIfResponder]) and Allow's run refused for too little ZEC each leave a line, of the expected
 *    class.
 *
 * Fixtures: [AcceptWaitPhone] and the [OpenChatTunnelOfferPhone] over [LedgerWorld], as AcceptBannerLineIsNeverStaleOrFalseTest.
 * Every address, key and transaction id is synthetic; no wire or stored format is involved.
 */
class AcceptBannerNeverSaysNothingPaidWhileTheAnswerMayHaveGoneTest {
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

    // ---- 1. May have been sent / unfinished: never "nothing paid", not even after the banner is acknowledged ----

    @Test
    fun `acknowledging the banner after a block-resumed Accept may have been sent keeps the may-have-been-sent line`() =
        runBlocking {
            val w = mayHaveBeenSentOnTheBlock(w = waitStandingAfterTheTap(), on = null)
            val peer = w.phone.world.peer
            acknowledge(w.vm, peer)
            HandshakeHarness.awaitIdle(w.vm)
            assertNotNull("fixture: the hold no longer stands (the request was settled)", w.phone.hold[peer])
            val line = acceptLine(w.vm, peer)
            assertNotNull(
                "the answer may have been sent (its hold stands, nothing settled it) and one tap on the banner removed the " +
                    "line: the banner is left saying \"Nothing has been paid\" with Accept enabled",
                line,
            )
            assertTrue(
                "after the acknowledge the banner no longer says the answer may have been sent: $line",
                MAYBE.containsMatchIn(line!!),
            )
            assertFalse("after the acknowledge the banner says nothing was paid: $line", NOTHING_PAID.containsMatchIn(line))
            assertEquals("acknowledging the line paid", 1, w.submits())
        }

    @Test
    fun `the request banner's full text does not say nothing has been paid while the Accept line may have been sent`() {
        val detailPath = "ui-lib/src/main/java/co/electriccoin/zcash/ui/screen/chat/view/ChatDetailView.kt"
        val src = ChatResourceText.source(detailPath)
        val start = src.indexOf("if (awaitingChatAccept &&")
        assertTrue("fixture: $detailPath has no chat-request banner", start >= 0)
        val end = src.indexOf("R.string.chat_request_accept)", start)
        assertTrue("fixture: $detailPath's request banner has no Accept button", end > start)
        val banner = src.substring(start, end)
        val fullAt = banner.indexOf("fullText =")
        val noticeAt = banner.indexOf("notice =", fullAt)
        assertTrue("fixture: the request banner has no fullText before its notice", fullAt >= 0 && noticeAt > fullAt)
        val fullText = banner.substring(fullAt, noticeAt)
        val english = texts("values")
        val spanish = texts("values-es")
        val saysNothingPaid =
            RESOURCE
                .findAll(fullText)
                .map { it.groupValues[2] }
                .filter { name ->
                    NOTHING_HAS_BEEN_PAID.containsMatchIn(english[name].orEmpty()) ||
                        NADA_PAGADO.containsMatchIn(spanish[name].orEmpty())
                }.toList()
        assertTrue("fixture: the request banner's full text names none of the request texts", RESOURCE.containsMatchIn(fullText))
        assertTrue(
            "the request banner's full text is always ${saysNothingPaid.joinToString()} (\"Nothing has been paid.\" / \"No se ha " +
                "pagado nada.\"), also while its line says the answer may have been sent or could not be finished: the full " +
                "text must depend on that line (or on the standing answer), not only on the chat kind",
            saysNothingPaid.isEmpty() || MAY_HAVE_GONE_STATE.containsMatchIn(fullText),
        )
    }

    // ---- 2. The line is per contact for the process: the run on the other screen reaches the visible banner ----

    @Test
    fun `a resumed Accept that may have been sent on the chat list's block shows its line on the chat detail banner`() =
        runBlocking {
            val w = waitStandingAfterTheTap()
            val list = secondScreen(w.phone)
            mayHaveBeenSentOnTheBlock(w, on = list)
            val peer = w.phone.world.peer
            assertTrue(
                "fixture: the chat list's screen holds no may-have-been-sent line",
                acceptLine(list, peer)?.let(MAYBE::containsMatchIn) == true,
            )
            w.vm.resetSendState()
            val line = acceptLine(w.vm, peer)
            assertNotNull(
                "the Accept tapped on the chat detail may have been sent (its run ended on the chat list's block) and the " +
                    "detail's banner says nothing: only \"Nothing has been paid\" is left there",
                line,
            )
            assertTrue("the chat detail's banner does not say the answer may have been sent: $line", MAYBE.containsMatchIn(line!!))
        }

    @Test
    fun `a resumed Accept whose build fails on the chat list's block shows its line on the chat detail banner`() =
        runBlocking {
            val w = waitStandingAfterTheTap()
            val list = secondScreen(w.phone)
            val seam = w.phone.world.seam
            val built = seam.proposals.get()
            w.fundsSpendable()
            seam.failNextProposalWith = RuntimeException("synthetic: UNAVAILABLE, lightwalletd unreachable")
            resumeOnBlocks(list) { seam.proposals.get() > built }
            assertTrue("fixture: the chat list's resumed run did not reach the build", seam.proposals.get() > built)
            assertEquals("fixture: the failed build paid", 0, w.submits())
            assertNull("fixture: the wait still stands after the failed build", w.vm.acceptWaitingForFunds(w.phone.world.peer))
            val listLine = acceptLine(list, w.phone.world.peer)
            assertNotNull("fixture: the chat list's run wrote no line", listLine)
            w.vm.resetSendState()
            val line = acceptLine(w.vm, w.phone.world.peer)
            assertEquals(
                "the Accept tapped on the chat detail failed on the chat list's block and the detail's banner does not say so",
                listLine,
                line,
            )
        }

    // ---- 3. ZC-2837: no run that sends nothing is silent ----

    @Test
    fun `a chat-open retry of an accepted key whose build fails leaves the not-sent line on the banner`() =
        runBlocking {
            val (phone, vm) = tunnelChat(consent = true, spendable = FUNDED)
            val peer = phone.world.peer
            phone.world.seam.failNextProposalWith = RuntimeException("synthetic: UNAVAILABLE")
            tap(phone, vm)
            vm.resetSendState()
            val tapLine = acceptLine(vm, peer)
            assertEquals("fixture: the failed tap's line is not the try-again line", ChatSendCopy.ACCEPT_NOT_SENT_TRY_AGAIN, tapLine)
            acknowledge(vm, peer)
            HandshakeHarness.awaitIdle(vm)
            assertNull("fixture: the acknowledged try-again line is still on the banner", acceptLine(vm, peer))
            // The chat opens again: retryKexAckIfResponder runs the remembered Accept's answer (ZC-693); its build fails too.
            val built = proposals(phone)
            phone.world.seam.failNextProposalWith = RuntimeException("synthetic: UNAVAILABLE")
            vm.retryKexAckIfResponder(peer)
            assertTrue("fixture: the chat open did not build the answer", PaymentHarness.eventually(SETTLE_MS) { proposals(phone) > built })
            HandshakeHarness.awaitIdle(vm)
            assertEquals("fixture: the failed build paid", 0, submits(phone))
            assertNotNull("fixture: the hold no longer stands", phone.hold[peer])
            vm.resetSendState()
            val line = acceptLine(vm, peer)
            assertEquals(
                "the chat open ran the tapped Accept's answer, it failed to build, and the banner says nothing (Accept enabled, no " +
                    "word why)",
                ChatSendCopy.ACCEPT_NOT_SENT_TRY_AGAIN,
                line,
            )
        }

    @Test
    fun `Allow on the consent question whose answer is refused for too little ZEC leaves the shortfall line`() =
        runBlocking {
            val (phone, vm) = tunnelChat(consent = false, spendable = FUNDED, modeUnset = true)
            val seam = phone.world.seam
            val ask = tap(phone, vm)
            assertTrue(
                "fixture: a funded Accept was not asked the consent question: $ask",
                ask is SendMessageState.NeedsHandshakeSpendConsent,
            )
            assertEquals("fixture: the question built an answer", 0, proposals(phone))
            seam.failNextProposalWith = InsufficientFundsException(have = Zatoshi(SDK_HAVE), need = Zatoshi(SDK_NEED))
            vm.grantHandshakeSpendConsent()
            assertTrue("fixture: Allow did not reach the answer's build", PaymentHarness.eventually(SETTLE_MS) { proposals(phone) >= 1 })
            assertTrue(
                "fixture: the Allow run still holds its claim",
                PaymentHarness.eventually(SETTLE_MS) { phone.world.peer !in vm.acceptsInFlight.value },
            )
            HandshakeHarness.awaitIdle(vm)
            assertEquals("fixture: the refused build paid", 0, submits(phone))
            assertNull("fixture: the refusal armed a funds wait (nothing confirms)", vm.acceptWaitingForFunds(phone.world.peer))
            vm.resetSendState()
            val line = acceptLine(vm, phone.world.peer)
            assertNotNull("Allow's answer was refused for too little ZEC and the banner says nothing: no word why or what it needs", line)
            assertTrue(
                "Allow's answer was refused for too little ZEC and the banner's line is not a shortfall line: $line",
                ChatSendCopy.kexAnswerShortfallNeed(line!!) != null || ChatSendCopy.acceptFundsGateFigures(line) != null,
            )
        }

    // ---- fixture ----

    /** A tap armed the funds wait; its run then ended at the funds gate with the wait kept (ZC-1375). The chat stays open. */
    private suspend fun waitStandingAfterTheTap(): AcceptWaitPhone {
        val w = AcceptWaitPhone.acceptedWhileConfirming()
        endTheTappedRunAtTheFundsGate(w)
        val peer = w.phone.world.peer
        assertNotNull("fixture: the wait does not stand after the gated run", w.vm.acceptWaitingForFunds(peer))
        assertFalse("fixture: the tapped run still holds its claim", peer in w.vm.acceptsInFlight.value)
        return w
    }

    /**
     * The funds mature and a block resumes the waiting Accept on [on] (null: the tapped screen); the SDK stores the answer and
     * its submit is then rejected with its id: MAY_HAVE_BEEN_SENT, the hold still standing.
     */
    private suspend fun mayHaveBeenSentOnTheBlock(
        w: AcceptWaitPhone,
        on: ChatViewModel?,
    ): AcceptWaitPhone {
        val seam = w.phone.world.seam
        val key = w.phone.hold.getValue(w.phone.world.peer)
        seam.outcome = { _, ids -> SubmitResult.Failure(ids, REJECT_CODE, "synthetic: rejected after it was stored") }
        w.fundsSpendable()
        resumeOnBlocks(on ?: w.vm) { w.submits() > 0 }
        assertEquals("fixture: the resumed run did not submit the answer once", 1, w.submits())
        assertEquals("fixture: the answer was not stored once", 1, seam.stored.size)
        assertEquals("fixture: the request was settled (PENDING), not the MAY_HAVE_BEEN_SENT path", key, w.phone.hold[w.phone.world.peer])
        assertNull("fixture: the wait still stands after MAY_HAVE_BEEN_SENT", w.vm.acceptWaitingForFunds(w.phone.world.peer))
        w.vm.resetSendState()
        if (on == null) {
            val line = acceptLine(w.vm, w.phone.world.peer)
            assertTrue("fixture: the tapped screen's line is not may-have-been-sent: $line", line?.let(MAYBE::containsMatchIn) == true)
        }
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

    /** A second screen (the chat list's view model) over the same phone, in the same process. */
    private suspend fun secondScreen(phone: OpenChatTunnelOfferPhone): ChatViewModel =
        phone.screen().also { PaymentHarness.setField(it, "synchronizerProvider", HeightFeed().provider) }

    /** New tips reach [screen] only, one at a time, until [done] or three blocks. */
    private suspend fun resumeOnBlocks(
        screen: ChatViewModel,
        done: () -> Boolean,
    ) {
        for (height in AcceptWaitPhone.START_TIP until AcceptWaitPhone.START_TIP + BLOCKS) {
            AcceptWaitPhone.tip(screen, height)
            PaymentHarness.eventually(SETTLE_MS, done)
            HandshakeHarness.awaitIdle(screen)
            if (done()) return
        }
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

    /** The banner-body tap: ChatDetailView's onNoticeAcknowledged, routed by AndroidChat. */
    private fun acknowledge(
        vm: ChatViewModel,
        peer: String,
    ) {
        val method =
            ChatViewModel::class.java.methods.firstOrNull {
                it.name == "acknowledgeAcceptNotice" && it.parameterCount == 1 && it.parameterTypes[0] == String::class.java
            } ?: throw AssertionError("ChatViewModel has no acknowledgeAcceptNotice(peerAddress)")
        try {
            method.invoke(vm, peer)
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    /** Every string and plurals resource of [dir] by name (a plurals' items joined). */
    private fun texts(dir: String): Map<String, String> =
        ChatResourceText.strings(dir) + ChatResourceText.plurals(dir).mapValues { it.value.values.joinToString(" ") }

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

    private fun clearProcessMemory() {
        AcceptWaitPhone.clearProcessMemory()
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        AutomaticSetupQueue.askAgain.clear()
        companionField("keystoneAutomaticSetupExplained").let { (it as AtomicBoolean).set(false) }
        (companionField("kexAckInFlight") as MutableSet<*>).clear()
        (companionField("storagePausedKexAckPeers") as MutableSet<*>).clear()
        (companionField("acceptedChatRequests") as ConcurrentHashMap<*, *>).clear()
        clearOptionalProcessMap("acceptNoticeReasons")
    }

    /** A process-wide reasons map a fix may add under this name; cleared between tests when present. */
    private fun clearOptionalProcessMap(name: String) {
        val field = runCatching { ChatViewModel::class.java.getDeclaredField(name) }.getOrNull() ?: return
        field.isAccessible = true
        (field.get(null) as? MutableMap<*, *>)?.clear()
    }

    private companion object {
        const val FUNDED = 1_000_000L
        const val SETTLE_MS = 5_000L
        const val BLOCKS = 3L
        const val REJECT_CODE = 18
        const val SDK_HAVE = 5_000L
        const val SDK_NEED = 40_000L
        val NOTHING_PAID = Regex("""nothing (was )?(sent or )?paid|nothing (has been )?paid|not sent""", RegexOption.IGNORE_CASE)
        val MAYBE = Regex("""may (already )?have been sent|being checked|checking""", RegexOption.IGNORE_CASE)
        val NOTHING_HAS_BEEN_PAID = Regex("""Nothing has been paid""", RegexOption.IGNORE_CASE)
        val NADA_PAGADO = Regex("""No se ha pagado nada""", RegexOption.IGNORE_CASE)
        val RESOURCE = Regex("""R\.(plurals|string)\.(\w+)""")

        // The full text depends on the Accept line or on a standing (may have been sent / unfinished) answer.
        val MAY_HAVE_GONE_STATE = Regex("""acceptNotice|mayHave|maybeSent|unfinished|answerStands|answerMay""", RegexOption.IGNORE_CASE)

        fun companionField(name: String): Any? {
            val field = ChatViewModel::class.java.getDeclaredField(name)
            field.isAccessible = true
            return field.get(null)
        }
    }
}
