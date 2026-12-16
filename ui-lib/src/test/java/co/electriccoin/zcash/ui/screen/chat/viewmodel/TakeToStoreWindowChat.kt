package co.electriccoin.zcash.ui.screen.chat.viewmodel

import androidx.lifecycle.viewModelScope
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.installClocks
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.priceQuestion
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.state
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * ZC-2645, ZC-2643 — two chat screens of one process on one new contact (Shielded, the contact's relay key unknown, so each
 * first-message question quotes our ZBOOT). Send A is held in its take-to-store window: its take has written the quoted-ZBOOT
 * allowance (owner `unstored:<A>`, ZC-2639) and its row is not stored yet; the hold is the write of A's fresh row
 * (`commitPendingMessage`, ChatViewModel.commitFreshRow, ~:22760, the first store write after the take since ZC-2642), held
 * before it reaches the store and released before its 3 s limit. A's send runs on a thread of its own while it is held
 * (the write is synchronous); screen B sends on the test's thread. Optionally [Death]: every store call after a chosen
 * write throws (a killed process writes nothing more). World: [ReRoutedFirstMessageChat] with [ZbootOwnerRowStore].
 * Synthetic only.
 */
internal class TakeToStoreWindowChat(
    val peer: String,
) {
    val world = ReRoutedFirstMessageChat(peer, consent = true)
    val store = ZbootOwnerRowStore(world)
    val now = AtomicLong(CLOCK_START_MS)
    lateinit var heldA: HeldAtTheRowCommit
    lateinit var vmA: ChatViewModel
    lateinit var vmB: ChatViewModel
    private var aSend: Deferred<Unit>? = null

    /** Both screens over [prefs] (the store, or a [Death] over it), with A's row write held ([heldA]). */
    suspend fun start(prefs: ZchatPreferences = store.prefs) {
        world.relaysUp()
        vmA = store.on(world.viewModel())
        vmB = store.on(world.viewModel())
        heldA = HeldAtTheRowCommit(prefs, peer, A_TEXT, Thread.currentThread())
        for (vm in listOf(vmA, vmB)) {
            PaymentHarness.setField(vm, "zchatPreferences", heldA.prefs)
            assertTrue("fixture: ChatViewModel has no paidQuestionClock", installClocks(vm) { now.get() })
        }
    }

    /** A is typed, asked (quoting our ZBOOT) and paid on its own thread; it is held at its row write, after its take. */
    suspend fun payAAndHoldItAfterItsTake() {
        aSend = CoroutineScope(Dispatchers.IO).async { send(vmA, A_TEXT) }
        withTimeout(WAIT_MS) { heldA.held.await() }
        assertTrue("fixture: A's row write was held on the test's own thread", !heldA.onTestThread)
    }

    /** Lets A's held row write go on; returns once A's Pay returned. */
    suspend fun releaseA() {
        heldA.release.complete(Unit)
        withTimeout(WAIT_MS) { aSend?.await() }
        assertTrue("fixture: A's row write was held past its limit", !heldA.timedOut)
    }

    /** A screen's message is typed, asked (quoting our ZBOOT) and paid; only that screen's own jobs are joined. */
    suspend fun send(
        vm: ChatViewModel,
        text: String,
    ) {
        vm.saveDraft(peer, text)
        assertTrue("fixture: the message was not accepted", vm.sendMessage(peer, text))
        vm.clearDraft(peer)
        joinScreen(vm)
        val asked = priceQuestion(vm) ?: throw AssertionError("fixture: no first-message question: ${state(vm)}")
        assertTrue("fixture: the question does not quote our ZBOOT", asked.confirmation.includesRelayIdentity)
        now.addAndGet(ChatViewModel.PAID_QUESTION_REPLACE_GUARD_MS + 1)
        vm.confirmPaidAction(asked.questionId)
        joinScreen(vm)
    }

    suspend fun joinScreen(vm: ChatViewModel) {
        withTimeout(WAIT_MS) {
            vm.viewModelScope.coroutineContext.job.children
                .forEach { it.join() }
        }
    }

    fun rowsOnDisk(): List<String> =
        world.chat.prefs
            .getPendingMessages()
            .filter { it.peerAddress == peer }
            .map { it.id }

    /** The restart: a new process (no in-memory state), the same disk. */
    suspend fun restart(): ChatViewModel {
        ReRoutedFirstMessageChat.resetProcessState()
        LiveSenders.resetForTest()
        world.relaysUp()
        return store.on(world.viewModel())
    }

    /**
     * [inner], where the first write of [text]'s row (`commitPendingMessage`) is held, before it reaches [inner], until
     * [release] (at most [HOLD_LIMIT_MS]). Released beforehand, nothing is held.
     */
    class HeldAtTheRowCommit(
        private val inner: ZchatPreferences,
        private val peer: String,
        private val text: String,
        private val testThread: Thread,
    ) {
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        private val released = CountDownLatch(1)

        @Volatile var onTestThread = false

        @Volatile var timedOut = false

        init {
            release.invokeOnCompletion { released.countDown() }
        }

        val prefs: ZchatPreferences =
            Proxy.newProxyInstance(
                ZchatPreferences::class.java.classLoader,
                arrayOf(ZchatPreferences::class.java),
            ) { p, method, args ->
                when (method.name) {
                    "toString" -> "HeldAtTheRowCommit"
                    "hashCode" -> System.identityHashCode(p)
                    "equals" -> p === args?.get(0)
                    else -> {
                        val row = args?.firstOrNull() as? ZchatPreferences.PendingMessageData
                        if (method.name == "commitPendingMessage" &&
                            row?.peerAddress == peer &&
                            row.text == text &&
                            !held.isCompleted &&
                            !release.isCompleted
                        ) {
                            held.complete(Unit)
                            if (Thread.currentThread() === testThread) {
                                onTestThread = true
                            } else if (!released.await(HOLD_LIMIT_MS, TimeUnit.MILLISECONDS)) {
                                timedOut = true
                            }
                        }
                        try {
                            method.invoke(inner, *(args ?: emptyArray()))
                        } catch (e: InvocationTargetException) {
                            throw e.targetException
                        }
                    }
                }
            } as ZchatPreferences
    }

    /** [inner], where every call after the first one [trigger] accepts throws: the process died right there. */
    class Death(
        private val inner: ZchatPreferences,
        private val trigger: (method: String, args: Array<out Any?>?) -> Boolean,
    ) {
        @Volatile var died = false

        val prefs: ZchatPreferences =
            Proxy.newProxyInstance(
                ZchatPreferences::class.java.classLoader,
                arrayOf(ZchatPreferences::class.java),
            ) { p, method, args ->
                when (method.name) {
                    "toString" -> "Death"
                    "hashCode" -> System.identityHashCode(p)
                    "equals" -> p === args?.get(0)
                    else -> {
                        if (died) throw CancellationException("synthetic process death: ${method.name} never ran")
                        val result =
                            try {
                                method.invoke(inner, *(args ?: emptyArray()))
                            } catch (e: InvocationTargetException) {
                                throw e.targetException
                            }
                        if (trigger(method.name, args)) died = true
                        result
                    }
                }
            } as ZchatPreferences
    }

    companion object {
        const val UNSTORED = "unstored:"
        const val CLOCK_START_MS = 1_000_000L
        const val WAIT_MS = 5_000L
        const val HOLD_LIMIT_MS = 3_000L
        const val A_TEXT = "synthetic first words from screen A"
        const val B_TEXT = "synthetic first words from screen B"
    }
}
