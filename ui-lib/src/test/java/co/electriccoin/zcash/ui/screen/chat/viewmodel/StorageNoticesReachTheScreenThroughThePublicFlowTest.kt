package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ChatSendCopy
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.awaitIdle
import co.electriccoin.zcash.ui.screen.chat.viewmodel.PaymentHarness.paymentViewModel
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.state
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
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
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.Collections

/**
 * ZC-2642, ZC-2650 round 3 (GPT review of 560e1d17d, finding 3). The round-2 test of the queued path's storage notice
 * installed an unlimited channel of its own and counted per field. This one uses the production channel as it is: the
 * screen (AndroidChat's chat detail) learns of the notice only by collecting the public [ChatViewModel.storageNotices].
 *
 * Wanted: two queued Pays refused (their rows could not be stored) while another send is Sending, both before the screen's
 * collector runs, still reach the screen: at least one storage notice is delivered through [ChatViewModel.storageNotices]
 * (identical notices may be coalesced, at most one per refused Pay), the running send's state stays, and exactly one field
 * of ChatViewModel carries these notices.
 *
 * The failing store: every `commitPendingMessage` of the contact's rows throws. World: [PaymentHarness] (a keyed contact).
 * Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StorageNoticesReachTheScreenThroughThePublicFlowTest {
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
    fun `two queued Pays refused before the screen collects still reach it through storageNotices, from one field`() =
        runBlocking<Unit> {
            val prefs = PaymentPrefs(PEER)
            val seam = PaymentSeam(PEER)
            val vm = paymentViewModel(prefs, seam)
            var failed = 0
            PaymentHarness.setField(vm, "zchatPreferences", commitFails(prefs.proxy) { failed++ })
            PaymentHarness.setSendMessageState(vm, SendMessageState.Sending)

            assertFalse("a queued send whose row was not stored reported accepted", vm.sendMessage(PEER, TEXT_1, CHOSEN))
            awaitIdle(vm)
            assertFalse("a second queued send whose row was not stored reported accepted", vm.sendMessage(PEER, TEXT_2, CHOSEN))
            awaitIdle(vm)
            assertEquals("fixture: the two row writes were not both tried", 2, failed)
            assertEquals("a queued send whose row was not stored reached the SDK", 0, seam.submits.get())
            assertTrue("the running send's state changed (${state(vm)})", state(vm) is SendMessageState.Sending)

            // The screen collects only now, as AndroidChat's LaunchedEffect does, through the public flow.
            val delivered = Collections.synchronizedList(mutableListOf<String>())
            val screen = CoroutineScope(Job() + Dispatchers.Unconfined)
            try {
                screen.launch { vm.storageNotices.collect { delivered += it } }
                PaymentHarness.eventually(WAIT_MS) { delivered.isNotEmpty() }
                PaymentHarness.eventually(QUIET_MS) { false }
            } finally {
                screen.cancel()
            }
            val storage = delivered.count { it == ChatSendCopy.STORAGE_PAUSED_PAID_STEP }
            assertTrue(
                "two queued Pays refused before the screen collected never reached it through storageNotices (delivered " +
                    "${delivered.size} notice(s), $storage storage)",
                storage >= 1,
            )
            assertTrue("more storage notices than refused Pays reached the screen: $storage", storage <= 2)
            assertEquals("storageNotices delivered a notice that is not the storage notice: $delivered", storage, delivered.size)

            val carriers =
                ChatViewModel::class.java.declaredFields
                    .filter { !Modifier.isStatic(it.modifiers) && NOTICE.containsMatchIn(it.name) }
                    .filter { field ->
                        listOf(Flow::class.java, ReceiveChannel::class.java, SendChannel::class.java)
                            .any { it.isAssignableFrom(field.type) }
                    }.map { it.name }
            assertEquals("not exactly one field of ChatViewModel carries the one-shot notices: $carriers", 1, carriers.size)
        }

    /** [inner], whose `commitPendingMessage` of [PEER]'s rows throws ([onFail] counts each). */
    private fun commitFails(
        inner: ZchatPreferences,
        onFail: () -> Unit,
    ): ZchatPreferences =
        Proxy.newProxyInstance(
            ZchatPreferences::class.java.classLoader,
            arrayOf(ZchatPreferences::class.java),
        ) { p, method, args ->
            val row = args?.firstOrNull() as? ZchatPreferences.PendingMessageData
            when {
                method.name == "toString" -> "CommitFails"
                method.name == "hashCode" -> System.identityHashCode(p)
                method.name == "equals" -> p === args?.get(0)
                method.name == "commitPendingMessage" && row?.peerAddress == PEER -> {
                    onFail()
                    throw IllegalStateException("synthetic durable write failure")
                }
                else ->
                    try {
                        method.invoke(inner, *(args ?: emptyArray()))
                    } catch (e: InvocationTargetException) {
                        throw e.targetException
                    }
            }
        } as ZchatPreferences

    private companion object {
        const val PEER = "usyntheticstoragenoticespeer1"
        const val CHOSEN = 50_000L
        const val WAIT_MS = 5_000L
        const val QUIET_MS = 300L
        const val TEXT_1 = "synthetic first queued message whose row could not be stored"
        const val TEXT_2 = "synthetic second queued message whose row could not be stored"
        val NOTICE = Regex("notice", RegexOption.IGNORE_CASE)
    }
}
