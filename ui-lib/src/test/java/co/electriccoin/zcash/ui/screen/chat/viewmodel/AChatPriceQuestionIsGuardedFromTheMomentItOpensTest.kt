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
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * ZC-2614 (high, money; money-path rule 1 "never pay before the question"; Fable review of 8474a3d4e). The ZC-2608 guard
 * arms only for a question that opens within `PAID_QUESTION_REPLACE_GUARD_MS` (1,000 ms) after a Pay (`openedRightAfterPay`,
 * ChatViewModel.kt:9359-9361) or that replaces an open one. A re-ask that opens later than that after its Pay (the mode
 * switch's `planModeSwitch` re-plan waits for the wallet first) and the very first question of a chat (no Pay before it)
 * open unguarded: a Pay naming them at 0 ms pays, a price the user never read.
 *
 * The contract this pins (the fix provides it): every price question is guarded for the window from the moment it opens.
 * A Pay naming it inside the window pays nothing and leaves it open; after the window the same Pay pays it once.
 * `paidQuestionClock` is frozen here so no real time passes.
 *
 * Source pin (same issue): the price dialog's Pay hold ([co.electriccoin.zcash.ui.screen.chat.view.PaidActionConfirmDialog])
 * is keyed on the question id, not on the confirmation value: two questions with equal figures compare equal, so
 * `LaunchedEffect(confirmation)` does not hold the second one. Every call site passes the id, AndroidZchatCompose's
 * New Chat dialog included (AndroidChat.kt ~761).
 *
 * World: the [ModeSwitchAsksBeforeEveryPaymentTest] Shielded chat switched to Tunnel, as in
 * [AChatQuestionOpenedByAPayWaitsOutTheGuardTest]. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AChatPriceQuestionIsGuardedFromTheMomentItOpensTest {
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

    /** Case (a): the re-ask opens more than the window after A's Pay (the re-plan waited for the wallet). */
    @Test
    fun `a mode switch re-ask that opens after the window from A's Pay is guarded against a Pay with its id at 0 ms`() =
        runBlocking {
            val now = AtomicLong(CLOCK_START_MS)
            val window = ChatViewModel.PAID_QUESTION_REPLACE_GUARD_MS
            val chat = SwitchChat(now)
            chat.prefs.ownBootSent[PEER] = true // our KEX went out earlier; the contact has not answered
            val vm = chat.viewModel()
            assertTrue("fixture: ChatViewModel has no paidQuestionClock", installClock(vm) { now.get() })

            vm.switchConversationMode(PEER, ConversationMode.TUNNEL)
            awaitIdle(vm)
            val a = question(vm) ?: throw AssertionError("fixture: the switch asked nothing: ${HandshakeHarness.sendMessageState(vm)}")
            assertEquals("fixture: A does not quote only our ZBOOT", 1, a.confirmation.onChainMessages)

            // Well after A opened, the earlier KEX is re-armed and the user taps Pay on A. The re-plan reads the wallet and
            // the contact's relay key; that wait takes longer than the guard window, so B opens window + 1 ms after the Pay.
            now.addAndGet(window + 1)
            chat.prefs.ownBootSent[PEER] = false
            chat.advanceOnReplan.set(window + 1)
            vm.confirmPaidAction(a.questionId)
            awaitIdle(vm)
            assertEquals("fixture: the re-plan never read the relay key (no wallet wait modelled)", -1L, chat.advanceOnReplan.get())
            assertEquals("fixture: A's Pay paid although the switch now makes more", 0, chat.seam.proposalRequests.get())
            val b = question(vm) ?: throw AssertionError("fixture: A's Pay did not ask again: ${HandshakeHarness.sendMessageState(vm)}")
            assertTrue("fixture: the re-ask kept A's id", b.questionId != a.questionId)
            assertEquals("fixture: the re-ask does not quote KEX and ZBOOT", 2, b.confirmation.onChainMessages)

            // A Pay naming B in the instant B opened.
            vm.confirmPaidAction(b.questionId)
            awaitIdle(vm)

            assertEquals(
                "a Pay with B's id 0 ms after B opened (planModeSwitch's re-ask, opened ${window + 1} ms after A's Pay, so " +
                    "outside openedRightAfterPay's window) built ${chat.seam.proposalRequests.get()} payment(s) for B " +
                    "(${b.confirmation.onChainMessages} transactions, ${b.confirmation.totalCost.value} zat), a price the " +
                    "user never read",
                0,
                chat.seam.proposalRequests.get(),
            )
            assertEquals("a Pay inside B's guard window changed the mode", ConversationMode.VAULT, chat.mode)
            assertEquals(
                "a Pay inside B's guard window closed B instead of leaving it open: ${HandshakeHarness.sendMessageState(vm)}",
                b.questionId,
                question(vm)?.questionId,
            )

            now.addAndGet(window + 1)
            vm.confirmPaidAction(b.questionId)
            awaitIdle(vm)
            assertEquals("B's own Pay after the window did not pay our KEX once", 1, chat.seam.proposalRequests.get())
            assertEquals("B's own Pay after the window did not switch to Tunnel", ConversationMode.TUNNEL, chat.mode)
        }

    /** Case (c): the very first question of a chat, with no Pay before it. */
    @Test
    fun `the first price question of a chat is guarded against a Pay with its id at 0 ms`() =
        runBlocking {
            val now = AtomicLong(CLOCK_START_MS)
            val window = ChatViewModel.PAID_QUESTION_REPLACE_GUARD_MS
            val chat = SwitchChat(now)
            chat.prefs.ownBootSent[PEER] = false // our KEX is not out: the switch pays it at Pay
            val vm = chat.viewModel()
            assertTrue("fixture: ChatViewModel has no paidQuestionClock", installClock(vm) { now.get() })

            vm.switchConversationMode(PEER, ConversationMode.TUNNEL)
            awaitIdle(vm)
            val a = question(vm) ?: throw AssertionError("fixture: the switch asked nothing: ${HandshakeHarness.sendMessageState(vm)}")
            assertEquals("fixture: the first question does not quote KEX and ZBOOT", 2, a.confirmation.onChainMessages)
            assertEquals("fixture: opening the question paid", 0, chat.seam.proposalRequests.get())

            vm.confirmPaidAction(a.questionId)
            awaitIdle(vm)

            assertEquals(
                "a Pay with the chat's first question's id 0 ms after it opened (no Pay before it, so the ZC-2608 guard " +
                    "never armed) built ${chat.seam.proposalRequests.get()} payment(s) " +
                    "(${a.confirmation.onChainMessages} transactions, ${a.confirmation.totalCost.value} zat), a price the " +
                    "user never read",
                0,
                chat.seam.proposalRequests.get(),
            )
            assertEquals("a Pay inside the guard window changed the mode", ConversationMode.VAULT, chat.mode)
            assertEquals(
                "a Pay inside the guard window closed the question: ${HandshakeHarness.sendMessageState(vm)}",
                a.questionId,
                question(vm)?.questionId,
            )

            now.addAndGet(window + 1)
            vm.confirmPaidAction(a.questionId)
            awaitIdle(vm)
            assertEquals("the question's own Pay after the window did not pay our KEX once", 1, chat.seam.proposalRequests.get())
            assertEquals("the question's own Pay after the window did not switch to Tunnel", ConversationMode.TUNNEL, chat.mode)
        }

    /** Case (d): the dialog's hold restarts for each question id, at every call site. */
    @Test
    fun `the price dialog's Pay hold is keyed on the question id at every call site`() {
        val dialogPath = "ui-lib/src/main/java/co/electriccoin/zcash/ui/screen/chat/view/PaidActionConfirmDialog.kt"
        val src = ChatResourceText.source(dialogPath)
        val start = src.indexOf("fun PaidActionConfirmDialog(")
        assertTrue("fixture: PaidActionConfirmDialog.kt has no PaidActionConfirmDialog", start >= 0)
        val params = argumentsAt(src, src.indexOf('(', start))
        val confirmAt = src.indexOf("confirmButton", start)
        assertTrue("fixture: PaidActionConfirmDialog has no confirmButton", confirmAt > 0)
        val body = src.substring(start, confirmAt)
        val effectKeys = Regex("""LaunchedEffect\(([^)]*)\)""").findAll(body).map { it.groupValues[1].trim() }.toList()
        assertTrue("fixture: PaidActionConfirmDialog has no LaunchedEffect", effectKeys.isNotEmpty())
        assertTrue(
            "PaidActionConfirmDialog ($dialogPath) takes no question id (parameters: ${params.replace(Regex("\\s+"), " ")}): " +
                "its Pay hold can only be keyed on the confirmation value, and two questions with equal figures compare equal",
            Regex("""\bquestionId\s*:""").containsMatchIn(params),
        )
        assertTrue(
            "PaidActionConfirmDialog's Pay hold is LaunchedEffect(${effectKeys.joinToString()}) ($dialogPath): keyed on the " +
                "confirmation value, not the question id, so a second question with equal figures keeps the first one's " +
                "enabled Pay",
            effectKeys.all { it.contains("questionId") },
        )
        val rememberKeys = Regex("""remember\(([^)]*)\)""").findAll(body).map { it.groupValues[1].trim() }.toList()
        assertTrue(
            "PaidActionConfirmDialog's Pay state is remember(${rememberKeys.joinToString()}) ($dialogPath): keyed on the " +
                "confirmation value, not the question id",
            rememberKeys.all { it.contains("questionId") },
        )

        val main = File(ChatResourceText.repoRoot, "ui-lib/src/main/java")
        val callSites =
            main
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .flatMap { file ->
                    val text = file.readText()
                    Regex("""(?<!fun )\bPaidActionConfirmDialog\(""").findAll(text).map { m ->
                        val open = m.range.last
                        val line = text.substring(0, m.range.first).count { it == '\n' } + 1
                        Triple(file.relativeTo(ChatResourceText.repoRoot).path, line, argumentsAt(text, open))
                    }
                }.toList()
        assertTrue("fixture: no PaidActionConfirmDialog call site found", callSites.size >= 2)
        assertTrue(
            "fixture: AndroidZchatCompose's call site (AndroidChat.kt) not found",
            callSites.any { it.first.endsWith("AndroidChat.kt") },
        )
        val unkeyed = callSites.filterNot { Regex("""\bquestionId\s*=""").containsMatchIn(it.third) }
        assertTrue(
            "these PaidActionConfirmDialog call sites pass no question id, so the dialog's Pay hold cannot restart for a " +
                "new question with equal figures: ${unkeyed.joinToString { "${it.first}:${it.second}" }}",
            unkeyed.isEmpty(),
        )
    }

    // --------------------------------------------------------------- harness

    private fun question(vm: ChatViewModel): SendMessageState.NeedsPaidActionConfirmation? =
        HandshakeHarness.sendMessageState(vm) as? SendMessageState.NeedsPaidActionConfirmation

    private companion object {
        const val PEER = "usynthetic2614modeswitchpeer01"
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

        /** The text between the parenthesis at [open] and its matching close. */
        fun argumentsAt(
            src: String,
            open: Int,
        ): String {
            var depth = 0
            for (i in open until src.length) {
                when (src[i]) {
                    '(' -> depth++
                    ')' -> if (--depth == 0) return src.substring(open + 1, i)
                }
            }
            return src.substring(open + 1)
        }
    }

    /** A Shielded chat with [PEER]: our E2E key stored, theirs not; no relay key; the standing consent given. */
    private class SwitchChat(
        private val now: AtomicLong,
    ) {
        val prefs = AutoSpendPrefs(consent = true).apply { session(PEER, complete = false, mode = ConversationMode.VAULT) }
        val seam = HandshakeSeam(PEER)
        private val zbootQuoted: MutableSet<String> = ConcurrentHashMap.newKeySet()
        private val pendingModeSyncs = ConcurrentHashMap<String, String>()

        /**
         * The wallet wait of the re-plan after a Pay: when set (not -1), the first relay-key read after it advances the
         * clock by that much once and is reset to -1. The read is the re-plan's own (`modeSwitchPlan`), after the Pay.
         */
        val advanceOnReplan = AtomicLong(-1L)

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
                    "getPeerNostrPubkey" to { _ ->
                        val by = advanceOnReplan.getAndSet(-1L)
                        if (by >= 0) now.addAndGet(by)
                        null
                    },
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
