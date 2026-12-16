package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.awaitIdle
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.chatViewModelWith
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
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.atomic.AtomicLong

/**
 * ZC-2617 (high, money and consent; money-path rule 2 "automatic spends need their consent"). "Allow handshake
 * transactions?" ([SendMessageState.NeedsHandshakeSpendConsent], raised by `automaticHandshakeSpendAllowed`,
 * ChatViewModel.kt:6765, and by the block tick's `raiseHandshakeQuestionWhenFunded`, :6832) carries no id and no guard.
 * HandshakeSpendConsentDialog (AndroidChat.kt ~2921) has no hold, and its Allow sits in the same confirmButton slot as the
 * price dialog's Pay. A finger that comes down on Allow in the instant the question opens (the second tap of a double-tap
 * on a Pay or on another dialog) calls `grantHandshakeSpendConsent()`, which writes the standing consent and at once sends
 * the held KEXACKs and Accepts.
 *
 * Which Pay reaches :6765 (the trace of 8474a3d4e left it open): a Shielded first-message Pay does not. Its pay runs
 * `sendMessage(costConfirmed = true)`, whose relay route returns false for a Shielded chat (:7496), so doSendMessage pays the
 * owed KEX through `payOwedKex` (:22607), which reads no standing consent. The :7593 bootstrap is the Tunnel branch with no
 * relay key; `sendMessage` takes it at :19354, before any first-message question (:19389), so a Tunnel message asks no
 * price. Only a first-message Pay whose chat became Tunnel while its question was open re-routes there. So this pins the
 * contract on the consent question itself, opened by the :6765 gate (a held KEXACK, as [ConsentGrantReleasesQueuedKexAckTest]),
 * which covers every opener.
 *
 * The contract this pins (the fix provides it): the consent question is guarded like a price question. It carries an id and
 * `grantHandshakeSpendConsent` names it (or an Allow inside the window after it opens is refused). An Allow at 0 ms grants
 * nothing: no consent written, nothing sent, the question stays open. After the window, Allow grants once. The window is
 * read on `paidQuestionClock` (frozen here, so no real time passes), and every other `…Clock` function field of the view
 * model is frozen to the same clock.
 *
 * Source pin: HandshakeSpendConsentDialog holds Allow for the guard window (a `LaunchedEffect` keyed on the question id
 * with a `delay` naming the guard constant, driving the Allow button's `enabled =`).
 *
 * Real ChatViewModel, use case and repository ([HandshakeHarness]); keys per run; every address synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AnAllowRightAfterTheHandshakeQuestionOpensGrantsNothingTest {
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
    fun `an Allow at 0 ms after the handshake question opens grants nothing, and after the window it grants once`() =
        runBlocking {
            val peer = "usynthetic2617consentguard0001"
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

            // The chat open retries the KEXACK; with no standing consent it is held and the question opens (:6765).
            vm.retryKexAckIfResponder(peer)
            awaitIdle(vm)
            val ask =
                HandshakeHarness.sendMessageState(vm) as? SendMessageState.NeedsHandshakeSpendConsent
                    ?: throw AssertionError("fixture: the held KEXACK raised no consent question: ${HandshakeHarness.sendMessageState(vm)}")
            assertEquals("fixture: opening the question paid", 0, seam.proposalRequests.get())
            assertFalse("fixture: the consent was given before the question", prefs.consent)
            val id = questionIdOf(ask)

            // Allow in the instant the question opened (0 ms).
            allow(vm, id)
            awaitIdle(vm)

            assertEquals(
                "an Allow 0 ms after \"Allow handshake transactions?\" opened (${ask.pendingPeers} transaction(s), " +
                    "${ask.estimatedCost.value} zat) sent ${seam.proposalRequests.get()} held KEXACK(s): the question has no " +
                    "guard window, so the second tap of a double-tap pays automatic handshakes the user never read",
                0,
                seam.proposalRequests.get(),
            )
            assertFalse("an Allow 0 ms after the consent question opened wrote the standing consent", prefs.consent)
            assertEquals("an Allow inside the guard window broadcast something", 0, seam.broadcasts.size)
            assertTrue(
                "an Allow inside the guard window closed the consent question: ${HandshakeHarness.sendMessageState(vm)}",
                HandshakeHarness.sendMessageState(vm) is SendMessageState.NeedsHandshakeSpendConsent,
            )
            if (id != null) {
                val open = HandshakeHarness.sendMessageState(vm) as SendMessageState.NeedsHandshakeSpendConsent
                assertEquals("an Allow inside the guard window replaced the consent question", id, questionIdOf(open))
            }

            now.addAndGet(window + 1)
            allow(vm, id)
            awaitIdle(vm)
            assertTrue("Allow after the window did not write the standing consent", prefs.consent)
            assertEquals("Allow after the window did not send the held KEXACK exactly once", 1, seam.proposalRequests.get())
            assertEquals(prefs.e2ePeerKey[peer], prefs.sentKexAck[peer])
        }

    @Test
    fun `the handshake consent dialog holds Allow for the guard window each time a question appears`() {
        val path = "ui-lib/src/main/java/co/electriccoin/zcash/ui/screen/chat/AndroidChat.kt"
        val src = ChatResourceText.source(path)
        val start = src.indexOf("fun HandshakeSpendConsentDialog(")
        assertTrue("fixture: AndroidChat.kt has no HandshakeSpendConsentDialog", start >= 0)
        val confirmAt = src.indexOf("confirmButton", start)
        assertTrue("fixture: HandshakeSpendConsentDialog has no confirmButton", confirmAt > 0)
        val line = src.substring(0, start).count { it == '\n' } + 1
        val body = src.substring(start, confirmAt)
        val effect = Regex("""LaunchedEffect\(([^)]*)\)\s*\{([^}]*)\}""").find(body)
        assertTrue(
            "HandshakeSpendConsentDialog ($path:$line) has no LaunchedEffect holding Allow for the guard window: an Allow 0 ms " +
                "after the question opened writes the standing consent and sends the held handshakes",
            effect != null && Regex("""delay\([^)]*GUARD[^)]*\)""").containsMatchIn(effect.groupValues[2]),
        )
        assertTrue(
            "HandshakeSpendConsentDialog's hold is LaunchedEffect(${effect!!.groupValues[1]}) ($path:$line): not keyed on the " +
                "question id, so a second question with equal figures keeps the first one's enabled Allow",
            effect.groupValues[1].contains("questionId"),
        )
        val button = Regex("""Button\(([^{]*)\)\s*\{""").find(src, confirmAt) ?: throw AssertionError("fixture: no Allow button")
        val enabled =
            Regex("""\benabled\s*=\s*([^,)]+)""")
                .find(button.groupValues[1])
                ?.groupValues
                ?.get(1)
                ?.trim()
        assertTrue(
            "HandshakeSpendConsentDialog's Allow ($path) has no `enabled =` tied to the guard window",
            enabled != null && enabled != "true",
        )
    }

    private companion object {
        const val CLOCK_START_MS = 1_000_000L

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

        /** The consent question's id when the contract exists; null at HEAD (the question carries none). */
        fun questionIdOf(ask: SendMessageState.NeedsHandshakeSpendConsent): Any? =
            ask.javaClass.methods
                .firstOrNull { it.name == "getQuestionId" && it.parameterCount == 0 }
                ?.invoke(ask)

        /** Allow naming [id] when `grantHandshakeSpendConsent(questionId)` exists; else the no-argument Allow of today. */
        fun allow(
            vm: ChatViewModel,
            id: Any?,
        ) {
            val grants = ChatViewModel::class.java.methods.filter { it.name == "grantHandshakeSpendConsent" }
            val byId = if (id == null) null else grants.firstOrNull { it.parameterCount == 1 }
            val plain = grants.firstOrNull { it.parameterCount == 0 }
            try {
                when {
                    byId != null -> byId.invoke(vm, id)
                    plain != null -> plain.invoke(vm)
                    else -> throw AssertionError("fixture: ChatViewModel has no grantHandshakeSpendConsent to call")
                }
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        }
    }
}
