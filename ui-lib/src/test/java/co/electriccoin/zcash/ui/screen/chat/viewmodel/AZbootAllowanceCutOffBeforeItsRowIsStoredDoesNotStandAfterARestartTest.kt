package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.awaitIdle
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.installClocks
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.priceQuestion
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ReRoutedFirstMessageChat.Companion.state
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicLong

/**
 * ZC-2639 (medium, money; money-path rule 2; Fable review of round 6, finding 6). A fresh first message's send writes the
 * quoted-ZBOOT allowance at its take (ChatViewModel.takeUnsentZbootQuote, ~:22585; recordZbootQuote writes the account,
 * the owner row, then the allowance) and stores its row only later (~:22647, after the owed-KEX mark). The process dies
 * between the two: on disk the allowance stands, owned by a row id that is not on disk, for a message that never went out
 * (no row, no KEX, nothing paid). `owningRowDeleted` (~:2479) answers false for a row not on disk, so after the restart
 * the allowance still stands (`zbootQuoteStands`): the Accept of the contact's chat request counts our ZBOOT on-chain
 * (`chatRequestAcceptTransactions`, 2 instead of 1), and the contact's KEXACK or ZBOOT would pay it (about 17,000 zat)
 * under a question whose message was never sent.
 *
 * Wanted (ZC-590's rule): after the restart, an allowance pays nothing unless its owner row is on disk. Pinned on the
 * allowance on disk, its owner row (`getZbootQuotedRow`) and what the Accept counts; a control (the same send, no death)
 * shows the measure: a sent first message's allowance stands and its Accept counts our ZBOOT.
 *
 * The death: every store call after the allowance's write throws, as a killed process writes nothing more; the restart is
 * a new ChatViewModel over the same stores with ChatViewModel's process-wide state cleared. World:
 * [ReRoutedFirstMessageChat] (real send path, standing consent, relays up, the contact's relay key unknown) with
 * [ZbootOwnerRowStore]. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AZbootAllowanceCutOffBeforeItsRowIsStoredDoesNotStandAfterARestartTest {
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
    fun `an allowance written at the take of a send that died before its row was stored does not stand after a restart`() =
        runBlocking {
            val peer = "usynthetic2639deathafterthetake"
            val world = ReRoutedFirstMessageChat(peer, consent = true)
            world.relaysUp()
            val store = ZbootOwnerRowStore(world)
            val vm = store.on(world.viewModel())
            val now = AtomicLong(CLOCK_START_MS)
            assertTrue("fixture: ChatViewModel has no paidQuestionClock", installClocks(vm) { now.get() })
            val death = DeathAfterTheAllowance(store.prefs, peer)
            PaymentHarness.setField(vm, "zchatPreferences", death.prefs)

            assertTrue("fixture: the first message was not accepted", world.chat.typeAndSend(vm, TEXT))
            val asked = priceQuestion(vm) ?: throw AssertionError("fixture: no first-message question: ${state(vm)}")
            assertTrue("fixture: the question does not quote our ZBOOT", asked.confirmation.includesRelayIdentity)
            now.addAndGet(ChatViewModel.PAID_QUESTION_REPLACE_GUARD_MS + 1)
            vm.confirmPaidAction(asked.questionId)
            val wrote = PaymentHarness.eventually(WAIT_MS) { death.died }
            assertTrue("fixture: the send never wrote its allowance (state ${state(vm)})", wrote)

            val owner = store.ownerRow()
            assertTrue("fixture: the allowance is not on disk after the death", peer in world.quoted)
            assertNotNull("fixture: the allowance was written with no owner row (${store.ownerRows})", owner)
            assertFalse("fixture: the row $owner reached the disk before the death", store.rowOnDisk(owner))
            assertEquals("fixture: something was paid before the death", 0, world.proposals())
            assertFalse("fixture: our key exists after the death", world.chat.keyCreated())

            // The restart: a new process (no in-memory state), the same disk.
            ReRoutedFirstMessageChat.resetProcessState()
            LiveSenders.resetForTest()
            world.relaysUp()
            val fresh = store.on(world.viewModel())
            val accept = ZbootOwnerRowStore.acceptTransactions(fresh, peer)

            assertFalse(
                "after a restart, the quoted-ZBOOT allowance a send wrote at its take and then died before storing its row " +
                    "still stands: the Accept of the contact's request counts $accept transactions (our ZBOOT on-chain " +
                    "included), so the contact's KEXACK or ZBOOT pays about 17,000 zat for a message that never went out " +
                    "(allowance on disk: ${peer in world.quoted}; owner row $owner on disk: ${store.rowOnDisk(owner)}; " +
                    "rows on disk: ${world.chat.prefs.getPendingMessages().size}; paid: ${world.proposals()})",
                accept == 2 && !store.rowOnDisk(store.ownerRow()),
            )
        }

    @Test
    fun `control - the same first message sent with no death keeps its allowance and its Accept counts our ZBOOT`() =
        runBlocking {
            val peer = "usynthetic2639nodeathcontrol"
            val world = ReRoutedFirstMessageChat(peer, consent = true)
            world.relaysUp()
            val store = ZbootOwnerRowStore(world)
            val vm = store.on(world.viewModel())
            val now = AtomicLong(CLOCK_START_MS)
            assertTrue("fixture: ChatViewModel has no paidQuestionClock", installClocks(vm) { now.get() })

            assertTrue("fixture: the first message was not accepted", world.chat.typeAndSend(vm, TEXT))
            val asked = priceQuestion(vm) ?: throw AssertionError("fixture: no first-message question: ${state(vm)}")
            assertTrue("fixture: the question does not quote our ZBOOT", asked.confirmation.includesRelayIdentity)
            now.addAndGet(ChatViewModel.PAID_QUESTION_REPLACE_GUARD_MS + 1)
            vm.confirmPaidAction(asked.questionId)
            awaitIdle(vm)
            assertTrue("fixture: the first message was not paid (state ${state(vm)})", world.proposals() >= 2)

            assertTrue("the sent first message's allowance is not on disk (owner rows ${store.ownerRows})", peer in world.quoted)
            assertTrue("the sent first message's allowance has no owner row on disk", store.rowOnDisk(store.ownerRow()))
            assertEquals(
                "the Accept of a contact whose sent first message's question quoted our ZBOOT does not count it",
                2,
                ZbootOwnerRowStore.acceptTransactions(vm, peer),
            )
        }

    /** [inner], where every call after the contact's allowance is written throws: the process died right there. */
    private class DeathAfterTheAllowance(
        private val inner: ZchatPreferences,
        private val peer: String,
    ) {
        @Volatile var died = false

        val prefs: ZchatPreferences =
            Proxy.newProxyInstance(
                ZchatPreferences::class.java.classLoader,
                arrayOf(ZchatPreferences::class.java),
            ) { p, method, args ->
                when (method.name) {
                    "toString" -> "DeathAfterTheAllowance"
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
                        if (method.name == "setZbootQuoted" && args?.get(0) == peer && args[1] == true && result == true) {
                            died = true
                        }
                        result
                    }
                }
            } as ZchatPreferences
    }

    private companion object {
        const val CLOCK_START_MS = 1_000_000L
        const val WAIT_MS = 5_000L
        const val TEXT = "synthetic first words cut off by a process death"
    }
}
