package co.electriccoin.zcash.ui.screen.chat.viewmodel

import androidx.lifecycle.viewModelScope
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ZC-2819 (high, unverified): a possible double KEXACK. The chat list's Accept is building its answer when the list
 * screen closes (its view model's scope is cancelled); the in-flight claim is released, Accept is enabled again
 * (acceptsInFlight, ZC-2802/ZC-2803), and the user taps Accept on the chat screen. If the first answer's background
 * send could still go out after that release, or the second tap could build a new answer before the first one's sent
 * mark is seen, the contact's one key exchange would be answered (and paid) twice (money-path rule 3).
 *
 * Contract: whatever the cancelled build reached, the contact's key exchange is answered by exactly one submitted
 * KEXACK, across the two screens and across a restart in between.
 * (a) cancelled while the answer is being built (before its submit): the second screen's Accept pays the one answer;
 * (b) cancelled after its submit started: the second screen's Accept builds nothing (ALREADY_ACKED or PENDING);
 * (c) either cancel, then a restart (a new view model over the same store) before the second Accept: still one.
 *
 * Real ChatViewModel over [OpenChatTunnelOfferPhone] ([LedgerWorld]), the fixtures of
 * AcceptNeverEndsSilentlyAndNeverArmsASpendTest. Every address, key and transaction id is synthetic.
 */
class ACancelledAcceptBuildAndASecondScreensAcceptPayOneAnswerTest {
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

    @Test
    fun `a - list closed while its answer is built, then Accept on the chat screen - one KEXACK`() =
        runBlocking {
            val phone = heldRequestPhone()
            val list = screen(phone)
            val detail = screen(phone)
            val seam = phone.world.seam
            val hold = CompletableDeferred<Unit>()
            seam.holdProposals = hold

            list.acceptInboundKexRequest(phone.world.peer)
            withTimeout(HandshakeHarness.TIMEOUT_MS) { seam.proposalEntered.await() }
            closeWhileInFlight(list, phone)
            assertEquals("fixture: the cancelled build submitted", 0, seam.submits.get())

            detail.acceptInboundKexRequest(phone.world.peer)
            hold.complete(Unit)
            HandshakeHarness.awaitIdle(detail)

            assertEquals("the list's cancelled build and the chat screen's Accept paid more than one KEXACK", 1, seam.submits.get())
            assertEquals("the KEXACK is not for the held key", contactKey, sentKey(phone))
        }

    @Test
    fun `b - list closed after its submit started, then Accept on the chat screen - builds nothing, one KEXACK`() =
        runBlocking {
            val phone = heldRequestPhone()
            val list = screen(phone)
            val detail = screen(phone)
            val seam = phone.world.seam
            val hold = CompletableDeferred<Unit>()
            seam.holdSubmits = hold

            list.acceptInboundKexRequest(phone.world.peer)
            withTimeout(HandshakeHarness.TIMEOUT_MS) { seam.submitEntered.await() }
            closeWhileInFlight(list, phone)

            detail.acceptInboundKexRequest(phone.world.peer)
            HandshakeHarness.awaitIdle(detail)
            val proposalsAfterSecondTap = seam.proposals.get()
            hold.complete(Unit)
            HandshakeHarness.awaitIdle(detail)

            assertEquals(
                "the chat screen's Accept built a second answer while the first one's submit was out (not ALREADY_ACKED/PENDING)",
                1,
                proposalsAfterSecondTap,
            )
            assertEquals("the list's submitted answer and the chat screen's Accept paid more than one KEXACK", 1, seam.submits.get())
        }

    @Test
    fun `c1 - build cancelled, restart, Accept on a new screen - one KEXACK`() =
        runBlocking {
            val phone = heldRequestPhone()
            val list = screen(phone)
            val seam = phone.world.seam
            val hold = CompletableDeferred<Unit>()
            seam.holdProposals = hold

            list.acceptInboundKexRequest(phone.world.peer)
            withTimeout(HandshakeHarness.TIMEOUT_MS) { seam.proposalEntered.await() }
            closeWhileInFlight(list, phone)
            assertEquals("fixture: the cancelled build submitted", 0, seam.submits.get())
            seam.holdProposals = null
            hold.complete(Unit)

            phone.world.restart()
            val again = screen(phone)
            again.acceptInboundKexRequest(phone.world.peer)
            HandshakeHarness.awaitIdle(again)

            assertEquals("after a restart the cancelled build and the new Accept paid more than one KEXACK", 1, seam.submits.get())
        }

    @Test
    fun `c2 - submit started then cancelled, restart, Accept on a new screen - builds nothing, one KEXACK`() =
        runBlocking {
            val phone = heldRequestPhone()
            val list = screen(phone)
            val seam = phone.world.seam
            val hold = CompletableDeferred<Unit>()
            seam.holdSubmits = hold

            list.acceptInboundKexRequest(phone.world.peer)
            withTimeout(HandshakeHarness.TIMEOUT_MS) { seam.submitEntered.await() }
            closeWhileInFlight(list, phone)

            phone.world.restart()
            val again = screen(phone)
            again.acceptInboundKexRequest(phone.world.peer)
            HandshakeHarness.awaitIdle(again)
            val proposalsAfterSecondTap = seam.proposals.get()
            hold.complete(Unit)
            HandshakeHarness.awaitIdle(again)

            assertEquals(
                "after a restart the new Accept built a second answer while the first one's submit was out",
                1,
                proposalsAfterSecondTap,
            )
            assertEquals("after a restart the submitted answer and the new Accept paid more than one KEXACK", 1, seam.submits.get())
        }

    // ---- fixture ----

    private var contactKey: String = ""

    /** A Tunnel chat whose contact's paid key exchange is held for Accept; consent given, the wallet funded. */
    private fun heldRequestPhone(): OpenChatTunnelOfferPhone {
        val accounts = AcceptWaitPhone.SwitchableAccounts(AcceptWaitPhone.wallet(FUNDED, 0L))
        val phone = OpenChatTunnelOfferPhone(LedgerWorld(mode = ConversationMode.TUNNEL, consent = true, accountSource = accounts))
        contactKey = phone.heldKex(ConversationMode.TUNNEL)
        return phone
    }

    /** One screen (a ChatViewModel) over [phone]'s store. */
    private suspend fun screen(phone: OpenChatTunnelOfferPhone): ChatViewModel =
        phone.screen().also { PaymentHarness.setField(it, "synchronizerProvider", HeightFeed().provider) }

    /** The screen [vm] goes away while its Accept answer is in flight; waits until the claim is released. */
    private suspend fun closeWhileInFlight(
        vm: ChatViewModel,
        phone: OpenChatTunnelOfferPhone,
    ) {
        assertTrue("fixture: Accept was not in flight when the screen closed", inFlight(vm, phone.world.peer))
        vm.viewModelScope.coroutineContext.job
            .cancelAndJoin()
        assertTrue(
            "fixture: the claim was not released after the screen closed",
            PaymentHarness.eventually(SETTLE_MS) { !inFlight(vm, phone.world.peer) },
        )
    }

    private fun sentKey(phone: OpenChatTunnelOfferPhone): String? = phone.world.prefs.sentKexAck[phone.world.peer]

    private fun inFlight(
        vm: ChatViewModel,
        peer: String,
    ): Boolean = vm.acceptsInFlight.value.contains(peer)

    private fun clearProcessMemory() {
        AcceptWaitPhone.clearProcessMemory()
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        (companionField("keystoneAutomaticSetupExplained") as AtomicBoolean).set(false)
        (companionField("kexAckInFlight") as MutableSet<*>).clear()
    }

    private companion object {
        const val FUNDED = 1_000_000L
        const val SETTLE_MS = 5_000L

        fun companionField(name: String): Any? {
            val field = ChatViewModel::class.java.getDeclaredField(name)
            field.isAccessible = true
            return field.get(null)
        }
    }
}
