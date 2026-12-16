package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.model.SubmitResult
import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptRules
import co.electriccoin.zcash.ui.screen.chat.model.AutomaticSetupQueue
import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ZC-2848 (high), ZC-2846 (stale half) and ZC-2849 (high), Fable re-check of 5f74ab1cb (ZC-2836), findings 1 to 3. The
 * chat-request banner is a money status (money-path rules 1 and 3; app-texts rule 2):
 *
 * 1. (ZC-2848) An Accept whose answer may have been sent (MAY_HAVE_BEEN_SENT: the hold and the KEXACK send-attempt entry
 *    with its ids stand) still says so after the process restarts: the durable ledger entry, not only the process memory,
 *    makes [ChatViewModel.acceptAnswerMayHaveGone] true and the banner line the may-have-been-sent line. Never "Nothing has
 *    been paid" while the answer may be on chain.
 * 2. (ZC-2846, stale half) Once the answer is proven not sent (two history passes past its expiry mark the entry NOT_SENT),
 *    the may-have-been-sent line and [ChatViewModel.acceptAnswerMayHaveGone] go: the banner no longer says the answer is
 *    being checked; its line is gone or says nothing was sent.
 * 3. (ZC-2849) While the answer may have gone and Accept is enabled, the banner's full text still names the count and the
 *    price of what Accept sends (quote first), in English and Spanish; or Accept is disabled then.
 *
 * Fixtures: [AcceptWaitPhone] over [LedgerWorld], as AcceptBannerNeverSaysNothingPaidWhileTheAnswerMayHaveGoneTest. A
 * restart ends the process memory ([AcceptWaitPhone.restart] plus the process-wide Accept reasons) and builds a fresh
 * view model on the same store and ledger. Every address, key and transaction id is synthetic; no wire or stored format is
 * involved.
 */
class AcceptBannerKeepsMayHaveBeenSentAcrossARestartAndShowsThePriceTest {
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

    // ---- 1. ZC-2848: may have been sent survives a restart ----

    @Test
    fun `after a restart an Accept that may have been sent still says so, never nothing has been paid`() =
        runBlocking {
            val w = mayHaveBeenSentOnTheBlock(waitStandingAfterTheTap())
            val peer = w.phone.world.peer
            val key = w.phone.hold.getValue(peer)
            val ledger = w.phone.world.ledger
            val entry = ledger.one("KEXACK")
            assertNotNull("fixture: no KEXACK send-attempt entry stands after MAY_HAVE_BEEN_SENT", entry)
            assertEquals("fixture: the KEXACK entry is not LIVE: $entry", "LIVE", entry!!.state)
            assertTrue("fixture: the KEXACK entry has no ids: $entry", entry.txIds.isNotEmpty())

            val fresh = restart(w)
            HandshakeHarness.awaitIdle(fresh)
            assertEquals("fixture: the restart lost the hold", key, w.phone.hold[peer])
            assertEquals("fixture: the restart changed the KEXACK entry", "LIVE", ledger.one("KEXACK")?.state)
            assertEquals("fixture: the restarted screen paid", 1, w.submits())
            fresh.resetSendState()
            assertTrue(
                "after a restart the Accept's answer may still be on chain (hold and KEXACK entry with ids stand) and " +
                    "acceptAnswerMayHaveGone is false: the banner says \"Nothing has been paid\" with Accept enabled",
                fresh.acceptAnswerMayHaveGone(peer),
            )
            val line = acceptLine(fresh, peer)
            assertNotNull(
                "after a restart the Accept's answer may still be on chain and the banner has no line: only \"Nothing has " +
                    "been paid\" is left",
                line,
            )
            assertTrue("after a restart the banner's line does not say the answer may have been sent: $line", MAYBE.containsMatchIn(line!!))
            assertFalse("after a restart the banner's line says nothing was paid: $line", NOTHING_PAID.containsMatchIn(line))
        }

    // ---- 2. ZC-2846 stale half: proven not sent ends the may-have-been-sent state ----

    @Test
    fun `an Accept answer proven not sent clears the may-have-been-sent line and state`() =
        runBlocking {
            val w = mayHaveBeenSentOnTheBlock(waitStandingAfterTheTap())
            val world = w.phone.world
            val peer = world.peer
            val key = w.phone.hold.getValue(peer)
            assertTrue("fixture: the may-have-been-sent state does not stand before the proof", w.vm.acceptAnswerMayHaveGone(peer))
            // The history pass reads the wallet's scanned height (the block feed that resumed the Accept knows no scan).
            walletHeightsFor(w.vm, world)
            world.walletListsStoredUnmined()
            // Past the dead block at this height (NU7's 30-block margin, not the 10 blocks of the default from).
            world.twoPassesPastExpiry(w.vm, from = SendAttemptRules.deadBlock(world.seam.expiry) + 1)
            HandshakeHarness.awaitIdle(w.vm)
            assertEquals(
                "fixture: two passes past expiry did not prove the answer not sent: ${world.ledger.all()}",
                "NOT_SENT",
                world.ledger.one("KEXACK")?.state,
            )
            assertEquals("fixture: the proof settled the request (its hold went)", key, w.phone.hold[peer])
            assertEquals("fixture: the proof paid", 1, w.submits())
            w.vm.resetSendState()
            assertFalse(
                "the answer was proven not sent and acceptAnswerMayHaveGone is still true: the banner keeps saying it may " +
                    "have been sent",
                w.vm.acceptAnswerMayHaveGone(peer),
            )
            val line = acceptLine(w.vm, peer)
            assertFalse(
                "the answer was proven not sent and the banner still says it may have been sent / is being checked: $line",
                line != null && MAYBE.containsMatchIn(line),
            )
            assertTrue(
                "the answer was proven not sent; the banner's line must be gone or say nothing was sent: $line",
                line == null || NOTHING_PAID.containsMatchIn(line),
            )
        }

    // ---- 3. ZC-2849: the price stays on screen while Accept can pay ----

    @Test
    fun `while the answer may have gone and Accept is enabled the banner's full text names the count and price`() {
        val detailPath = "ui-lib/src/main/java/co/electriccoin/zcash/ui/screen/chat/view/ChatDetailView.kt"
        val src = ChatResourceText.source(detailPath)
        val start = src.indexOf("if (awaitingChatAccept &&")
        assertTrue("fixture: $detailPath has no chat-request banner", start >= 0)
        val acceptAt = src.indexOf("R.string.chat_request_accept)", start)
        assertTrue("fixture: $detailPath's request banner has no Accept button", acceptAt > start)
        val banner = src.substring(start, acceptAt)
        val fullAt = banner.indexOf("fullText =")
        val noticeAt = banner.indexOf("notice =", fullAt)
        assertTrue("fixture: the request banner has no fullText before its notice", fullAt >= 0 && noticeAt > fullAt)
        val fullText = banner.substring(fullAt, noticeAt)
        val buttonAt = banner.lastIndexOf("TextButton(")
        assertTrue("fixture: the request banner has no Accept TextButton", buttonAt >= 0)
        val button = banner.substring(buttonAt)

        // Option b: Accept is disabled while the answer may have gone.
        val acceptDisabledThen = Regex("""enabled\s*=[^\n]*acceptAnswerMayHaveGone""").containsMatchIn(button)
        if (acceptDisabledThen) return

        // Option a: the may-have-gone full text (its branch; the whole full text when no branch names it) passes the count
        // and the quote, and the resources it names carry both placeholders in English and Spanish.
        val branchAt = fullText.indexOf("acceptAnswerMayHaveGone")
        val branch = if (branchAt < 0) fullText else block(fullText, branchAt)
        val names = RESOURCE.findAll(branch).map { it.groupValues[2] }.toList()
        assertTrue("fixture: the may-have-gone full text names no resource: $branch", names.isNotEmpty())
        val missing = mutableListOf<String>()
        if (!branch.contains("chatRequestTransactions")) missing += "the count (chatRequestTransactions)"
        if (!branch.contains("handshakeSpendQuote(")) missing += "the price (handshakeSpendQuote)"
        for (dir in listOf("values", "values-es")) {
            val all = texts(dir)
            val text = names.joinToString(" ") { all[it].orEmpty() }
            if (!COUNT.containsMatchIn(text)) missing += "$dir: a count placeholder in ${names.joinToString()}"
            if (!PRICE.containsMatchIn(text)) missing += "$dir: a price placeholder in ${names.joinToString()}"
        }
        assertTrue(
            "while the Accept's answer may have been sent or could not be finished, Accept stays enabled and the banner's " +
                "full text (${names.joinToString()}) drops what Accept sends and costs: a re-tap pays with no price on " +
                "screen. Missing: ${missing.joinToString("; ")}",
            missing.isEmpty(),
        )
    }

    // ---- fixture ----

    /** The process ends and starts again: its memory goes (Accept reasons included), the store and ledger stay. */
    private suspend fun restart(w: AcceptWaitPhone): ChatViewModel {
        clearAcceptReasons()
        return w.restart()
    }

    /** A tap armed the funds wait; its run then ended at the funds gate with the wait kept (ZC-1375). The chat stays open. */
    private suspend fun waitStandingAfterTheTap(): AcceptWaitPhone {
        val w = AcceptWaitPhone.acceptedWhileConfirming()
        val proposals = w.phone.world.seam.proposals
        val built = proposals.get()
        w.phone.world.base.consent = false
        w.accounts.set(AcceptWaitPhone.wallet(0L, AcceptWaitPhone.WALLET + AcceptWaitPhone.CONFIRMING))
        w.heights.advance()
        PaymentHarness.eventually(SETTLE_MS) { !w.heights.isWaiting() }
        HandshakeHarness.awaitIdle(w.vm)
        assertEquals("fixture: the gated attempt reached the build", built, proposals.get())
        assertEquals("fixture: the gated attempt paid", 0, w.submits())
        val peer = w.phone.world.peer
        assertNotNull("fixture: the wait does not stand after the gated run", w.vm.acceptWaitingForFunds(peer))
        assertFalse("fixture: the tapped run still holds its claim", peer in w.vm.acceptsInFlight.value)
        return w
    }

    /**
     * The funds mature and a block resumes the waiting Accept; the SDK stores the answer and its submit is then rejected with
     * its id: MAY_HAVE_BEEN_SENT, the hold still standing.
     */
    private suspend fun mayHaveBeenSentOnTheBlock(w: AcceptWaitPhone): AcceptWaitPhone {
        val seam = w.phone.world.seam
        val peer = w.phone.world.peer
        val key = w.phone.hold.getValue(peer)
        seam.outcome = { _, ids -> SubmitResult.Failure(ids, REJECT_CODE, "synthetic: rejected after it was stored") }
        // The answer expires a little after the blocks that resume it (a later pass can prove it not sent).
        seam.expiry = AcceptWaitPhone.START_TIP + BLOCKS + EXPIRY_AHEAD
        w.fundsSpendable()
        for (height in AcceptWaitPhone.START_TIP until AcceptWaitPhone.START_TIP + BLOCKS) {
            AcceptWaitPhone.tip(w.vm, height)
            PaymentHarness.eventually(SETTLE_MS) { w.submits() > 0 }
            HandshakeHarness.awaitIdle(w.vm)
            if (w.submits() > 0) break
        }
        assertEquals("fixture: the resumed run did not submit the answer once", 1, w.submits())
        assertEquals("fixture: the answer was not stored once", 1, seam.stored.size)
        assertEquals("fixture: the request was settled (PENDING), not the MAY_HAVE_BEEN_SENT path", key, w.phone.hold[peer])
        assertEquals("fixture: the wait still stands after MAY_HAVE_BEEN_SENT", null, w.vm.acceptWaitingForFunds(peer))
        w.vm.resetSendState()
        val line = acceptLine(w.vm, peer)
        assertTrue("fixture: the line is not may-have-been-sent: $line", line?.let(MAYBE::containsMatchIn) == true)
        return w
    }

    /** [vm] reads its scanned and network heights from [world]'s synthetic wallet again, as the history pass needs. */
    private fun walletHeightsFor(
        vm: ChatViewModel,
        world: LedgerWorld,
    ) {
        val provider =
            SendAttemptHarness::class.java
                .getDeclaredMethod("provider", SendAttemptHarness.Wallet::class.java)
                .apply { isAccessible = true }
                .invoke(SendAttemptHarness, world.wallet)!!
        PaymentHarness.setField(vm, "synchronizerProvider", provider)
    }

    /** The `{ ... }` block that follows [from] in [text] (to the end of [text] when it has none or is not closed). */
    private fun block(
        text: String,
        from: Int,
    ): String {
        val open = text.indexOf('{', from)
        if (open < 0) return text.substring(from)
        var depth = 0
        for (i in open until text.length) {
            when (text[i]) {
                '{' -> depth++
                '}' -> if (--depth == 0) return text.substring(from, i + 1)
            }
        }
        return text.substring(from)
    }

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

    /** Every string and plurals resource of [dir] by name (a plurals' items joined). */
    private fun texts(dir: String): Map<String, String> =
        ChatResourceText.strings(dir) + ChatResourceText.plurals(dir).mapValues { it.value.values.joinToString(" ") }

    private fun clearProcessMemory() {
        AcceptWaitPhone.clearProcessMemory()
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        AutomaticSetupQueue.askAgain.clear()
        (companionField("keystoneAutomaticSetupExplained") as AtomicBoolean).set(false)
        (companionField("kexAckInFlight") as MutableSet<*>).clear()
        (companionField("storagePausedKexAckPeers") as MutableSet<*>).clear()
        (companionField("acceptedChatRequests") as ConcurrentHashMap<*, *>).clear()
        clearAcceptReasons()
    }

    /** ChatViewModel.acceptNoticeReasons, the process-wide Accept reasons (ZC-2836). */
    private fun clearAcceptReasons() {
        (companionField("acceptNoticeReasons") as MutableMap<*, *>).clear()
    }

    private companion object {
        const val SETTLE_MS = 5_000L
        const val BLOCKS = 3L
        const val REJECT_CODE = 18
        const val EXPIRY_AHEAD = 40L
        val NOTHING_PAID = Regex("""nothing (was )?(sent or )?paid|nothing (has been )?paid|not sent""", RegexOption.IGNORE_CASE)
        val MAYBE = Regex("""may (already )?have been sent|being checked|checking""", RegexOption.IGNORE_CASE)
        val RESOURCE = Regex("""R\.(plurals|string)\.(\w+)""")
        val COUNT = Regex("""%(\d+\$)?d""")
        val PRICE = Regex("""%(\d+\$)?s""")

        fun companionField(name: String): Any? {
            val field = ChatViewModel::class.java.getDeclaredField(name)
            field.isAccessible = true
            return field.get(null)
        }
    }
}
