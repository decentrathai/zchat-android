package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ChatListState
import co.electriccoin.zcash.ui.screen.chat.model.ChatMessage
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.awaitIdle
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.chatViewModelWith
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * ZC-2608 (high, money; money-path rule 1 "never pay before the question"; Fable re-review of 86528c33b). The ZC-2579
 * round-2 guard (`ChatViewModel.PAID_QUESTION_REPLACE_GUARD_MS`) is armed only when a question replaces one still open
 * (ChatViewModel.kt:9352, `pendingPaidAction != null`). A Pay clears the waiting question before its tap runs, and the
 * mode switch's tap re-plans (`planModeSwitch`, :3818-3826, in a coroutine): when the switch now makes more than it quoted
 * it asks again, and that larger question B opens with nothing open, so it is unguarded. The second tap of a double-tap
 * on "Pay and continue" lands on B's dialog with B's id at 0 ms and pays B's key exchange, a price the user never read.
 *
 * The contract this pins (the fix provides it): a question that opens within the guard window after a Pay refuses a Pay
 * naming it inside that window (nothing is built or paid, it stays open); after the window its own Pay pays it.
 * `paidQuestionClock` is frozen here so no real time passes.
 *
 * Source pin (same issue): the shared price dialog ([PaidActionConfirmDialog]) keeps its Pay button disabled for the
 * guard window each time a question appears (a `LaunchedEffect` with a `delay` of the guard window, the button's
 * `enabled =` tied to it), so the second tap of a double-tap cannot land on a question that just opened.
 *
 * World: the [ModeSwitchAsksBeforeEveryPaymentTest] case "a switch that finds more to pay at Pay and continue than it
 * quoted asks again" (a Shielded chat whose earlier KEX is out, re-armed while the question is open). Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AChatQuestionOpenedByAPayWaitsOutTheGuardTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        NostrChatBridge.unregisterPublisher()
    }

    @After
    fun tearDown() {
        NostrChatBridge.unregisterPublisher()
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
    }

    @Test
    fun `a mode switch that asks again after its Pay is guarded against a Pay with the new id at 0 ms`() =
        runBlocking {
            val chat = SwitchChat()
            chat.prefs.ownBootSent[PEER] = true // our KEX went out earlier; the contact has not answered
            val vm = chat.viewModel()
            val now = AtomicLong(CLOCK_START_MS)
            assertTrue("fixture: ChatViewModel has no paidQuestionClock", installClock(vm) { now.get() })
            val window = ChatViewModel.PAID_QUESTION_REPLACE_GUARD_MS

            vm.switchConversationMode(PEER, ConversationMode.TUNNEL)
            awaitIdle(vm)
            val a = question(vm) ?: throw AssertionError("fixture: the switch asked nothing: ${HandshakeHarness.sendMessageState(vm)}")
            assertEquals("fixture: A does not quote only our ZBOOT", 1, a.confirmation.onChainMessages)

            // Well after A opened, the earlier KEX is re-armed (it provably sent nothing) and the user taps Pay on A.
            now.addAndGet(window + 1)
            chat.prefs.ownBootSent[PEER] = false
            vm.confirmPaidAction(a.questionId)
            awaitIdle(vm)
            assertEquals("fixture: A's Pay paid although the switch now makes more", 0, chat.seam.proposalRequests.get())
            val b = question(vm) ?: throw AssertionError("fixture: A's Pay did not ask again: ${HandshakeHarness.sendMessageState(vm)}")
            assertTrue("fixture: the re-ask kept A's id", b.questionId != a.questionId)
            assertEquals("fixture: the re-ask does not quote KEX and ZBOOT", 2, b.confirmation.onChainMessages)

            // The second tap of the double-tap lands on B's dialog in the same instant: it carries B's id.
            vm.confirmPaidAction(b.questionId)
            awaitIdle(vm)

            assertEquals(
                "a Pay with B's id 0 ms after A's Pay opened B (planModeSwitch's re-ask, inside the " +
                    "PAID_QUESTION_REPLACE_GUARD_MS window of $window ms) built ${chat.seam.proposalRequests.get()} " +
                    "payment(s) for B (${b.confirmation.onChainMessages} transactions, ${b.confirmation.totalCost.value} zat), " +
                    "a price the user never read",
                0,
                chat.seam.proposalRequests.get(),
            )
            assertEquals("a Pay inside the guard window changed the mode", ConversationMode.VAULT, chat.mode)
            assertEquals(
                "a Pay inside the guard window closed B instead of leaving it open: ${HandshakeHarness.sendMessageState(vm)}",
                b.questionId,
                question(vm)?.questionId,
            )

            now.addAndGet(window + 1)
            vm.confirmPaidAction(b.questionId)
            awaitIdle(vm)
            assertEquals("B's own Pay after the window did not pay our KEX once", 1, chat.seam.proposalRequests.get())
            assertEquals("B's own Pay after the window did not switch to Tunnel", ConversationMode.TUNNEL, chat.mode)
        }

    @Test
    fun `the price dialog keeps its Pay button disabled for the guard window each time a question appears`() {
        val path = "ui-lib/src/main/java/co/electriccoin/zcash/ui/screen/chat/view/PaidActionConfirmDialog.kt"
        val src = ChatResourceText.source(path)
        val start = src.indexOf("fun PaidActionConfirmDialog(")
        assertTrue("fixture: PaidActionConfirmDialog.kt has no PaidActionConfirmDialog", start >= 0)
        val confirmAt = src.indexOf("confirmButton", start)
        assertTrue("fixture: PaidActionConfirmDialog has no confirmButton", confirmAt > 0)
        val button = Regex("""Button\(([^{]*)\)\s*\{""").find(src, confirmAt) ?: throw AssertionError("fixture: no Pay Button")
        val buttonLine = src.substring(0, button.range.first).count { it == '\n' } + 1
        val enabled =
            Regex("""\benabled\s*=\s*([^,)]+)""")
                .find(button.groupValues[1])
                ?.groupValues
                ?.get(1)
                ?.trim()
        assertTrue(
            "the Pay button ($path:$buttonLine) has no `enabled =` tied to the guard window: a double-tap's second tap " +
                "lands on a question that opened 0 ms ago and pays it",
            enabled != null && enabled != "true",
        )
        val body = src.substring(start, confirmAt)
        assertTrue(
            "PaidActionConfirmDialog ($path) has no LaunchedEffect that holds the Pay button for the guard window " +
                "(a delay of PAID_QUESTION_REPLACE_GUARD_MS each time a question appears)",
            Regex("""LaunchedEffect\(""").containsMatchIn(body) &&
                Regex("""delay\([^)]*GUARD[^)]*\)""").containsMatchIn(body),
        )
    }

    // --------------------------------------------------------------- harness

    private fun question(vm: ChatViewModel): SendMessageState.NeedsPaidActionConfirmation? =
        HandshakeHarness.sendMessageState(vm) as? SendMessageState.NeedsPaidActionConfirmation

    private companion object {
        const val PEER = "usynthetic2608modeswitchpeer01"
        const val CLOCK_START_MS = 1_000_000L

        fun installClock(
            vm: ChatViewModel,
            clock: () -> Long,
        ): Boolean {
            val field = ChatViewModel::class.java.declaredFields.firstOrNull { it.name == "paidQuestionClock" } ?: return false
            field.isAccessible = true
            field.set(vm, clock)
            return true
        }
    }

    /** A Shielded chat with [PEER]: our E2E key stored, theirs not; no relay key; the standing consent given. */
    private class SwitchChat {
        val prefs = AutoSpendPrefs(consent = true).apply { session(PEER, complete = false, mode = ConversationMode.VAULT) }
        val seam = HandshakeSeam(PEER)
        private val zbootQuoted: MutableSet<String> = ConcurrentHashMap.newKeySet()
        private val pendingModeSyncs = ConcurrentHashMap<String, String>()

        val mode: ConversationMode get() = prefs.modes[PEER] ?: ConversationMode.VAULT

        private val store: ZchatPreferences =
            interceptPrefs(
                prefs.proxy,
                mapOf(
                    "hasAcknowledgedMessageCost" to { _ -> true },
                    "setConversationMode" to { a ->
                        (a!![1] as ConversationMode?)?.let { prefs.modes[a[0] as String] = it } ?: prefs.modes.remove(a[0] as String)
                        null
                    },
                    "getConversationModeOrNull" to { a -> prefs.modes[a!![0] as String] },
                    "getPeerNostrPubkey" to { _ -> null },
                    "isZbootQuoted" to { a -> a!![0] in zbootQuoted },
                    "setZbootQuotedAccount" to { _ -> true },
                    "setZbootQuoted" to { a ->
                        if (a!![1] as Boolean) zbootQuoted += a[0] as String else zbootQuoted -= a[0] as String
                        true
                    },
                    "setPendingModeSync" to { a ->
                        pendingModeSyncs[a!![0] as String] = a[1] as String
                        null
                    },
                    "clearPendingModeSync" to { a ->
                        pendingModeSyncs.remove(a!![0] as String)
                        null
                    },
                ),
            )

        suspend fun viewModel(): ChatViewModel {
            val vm = chatViewModelWith(store, seam).also(AutoSpendVm::wireBootstrapFields)
            AutoSpendVm.setField(vm, "messageProcessors", ConcurrentHashMap<String, Any>())
            AutoSpendVm.setField(vm, "decryptedTextCache", ConcurrentHashMap<String, String>())
            AutoSpendVm.setField(vm, "pendingMessages", MutableStateFlow(emptyList<ChatMessage>()))
            AutoSpendVm.setField(vm, "messageQueue", mutableListOf<Any?>())
            AutoSpendVm.setField(vm, "_chatListState", MutableStateFlow<ChatListState>(ChatListState.Loading))
            AutoSpendVm.setField(vm, "_showCostDisclaimer", MutableStateFlow(false))
            AutoSpendVm.setField(vm, "_blockHeight", MutableStateFlow<Long?>(null))
            return vm
        }
    }
}

/** [delegate] with the calls named in [handlers] answered by them instead. */
private fun interceptPrefs(
    delegate: ZchatPreferences,
    handlers: Map<String, (Array<Any?>?) -> Any?>,
): ZchatPreferences =
    Proxy.newProxyInstance(
        ZchatPreferences::class.java.classLoader,
        arrayOf(ZchatPreferences::class.java),
    ) { _, method, args ->
        val handler = handlers[method.name]
        if (handler != null) {
            handler(args)
        } else {
            try {
                method.invoke(delegate, *(args ?: emptyArray()))
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        }
    } as ZchatPreferences
