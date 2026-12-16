package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.model.ChatSendCopy
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Modifier

/**
 * ZC-2653 (high, money-path rule 2; W-205: a Cancel on the first-contact question means "not now", no automatic key
 * exchange for that chat until the user sends or taps Pay). New Chat's Cancel (`ZchatComposeVM.dismissPaidAction`)
 * holds the contact through `ChatViewModel.holdFirstContactOf` and, when the store refuses that hold, withdraws the
 * automatic setup instead (`withdrawAutomaticSetupOf`, ZC-2588). When the store refuses BOTH writes nothing on disk
 * would keep a Cancel's "not now" past the process, so the question must not be asked at all: the chat screen's
 * contract (ZC-2580, [AFirstContactQuestionWhoseHoldAndWithdrawTheStoreRefusesIsNotAskedTest]). New Chat asks before
 * either write is tried.
 *
 * Pinned: with a store that refuses `setFirstContactDeclined(peer, true)` and `setAutomaticSetupWithdrawn(peer, true)`,
 * New Chat's Tunnel first message asks no question, builds and pays nothing, keeps the typed text in the form, and
 * shows the storage notice ([ChatSendCopy.STORAGE_PAUSED_PAID_STEP]); after a restart over the same store, chat opens,
 * blocks and the contact's key exchange build and pay nothing more than they do for a Tunnel chat New Chat never touched
 * (with the standing consent that chat pays its own KEX, [[KEX]]: nothing on disk can tell the two apart).
 *
 * Over [OneDecisionWorld] with the standing consent granted, as [ANewChatCancelWhoseHoldTheStoreRefusesNeverPaysAfterARestartTest]
 * (whose store keeps the withdraw). Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ANewChatCancelWhoseHoldAndWithdrawTheStoreRefusesNeverPaysAfterARestartTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() {
        LiveSenders.resetForTest()
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        FirstMessagePlanChat.resetOwedKexState()
        forgetProcessHolds()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
        FirstMessagePlanChat.resetOwedKexState()
        LiveSenders.resetForTest()
        forgetProcessHolds()
    }

    @Test
    fun `New Chat with hold and withdraw both refused - not asked, nothing paid, text kept, notice shown, nothing more after a restart`() =
        runBlocking {
            // The baseline: a Tunnel chat New Chat never touched, standing consent granted, over a store that refuses the
            // same writes, after the same restart path (another contact, so no per-contact process state is shared). Its own
            // automatic setup is the consent at work, not this test's case.
            val untouched = refusingWorld(OneDecisionWorld.OTHER_PEER)
            restartOver(untouched)
            val baseline = afterARestart(untouched)

            restartOver(untouched)
            val world = refusingWorld()
            val form = world.newChatIn(ConversationMode.TUNNEL)
            world.tap(form)
            val asked = NewChatPriceQuestion.open(form)
            val afterTap = form.state.value

            assertNull(
                "the store refused both the first-contact hold and the withdrawn setup, and New Chat asked " +
                    "${asked?.action?.name} anyway (a Cancel on it could keep nothing past the process)",
                asked,
            )
            assertEquals("with the hold and the withdraw refused New Chat paid", 0, world.submits())
            assertEquals("with the hold and the withdraw refused New Chat built a payment", 0, world.chat.proposals())
            assertEquals("New Chat did not keep the typed text", OneDecisionWorld.FIRST_WORDS, typedText(form))
            assertTrue(
                "the storage notice (${ChatSendCopy.STORAGE_PAUSED_PAID_STEP}) is not on New Chat: $afterTap",
                afterTap.toString().contains(ChatSendCopy.STORAGE_PAUSED_PAID_STEP),
            )

            // The process ends (process-wide state and holds gone, the store kept); chat opens, blocks, the contact's KEX.
            restartOver(world)
            val after = afterARestart(world)
            assertTrue(
                "after New Chat's refused hold and withdraw and a restart, a chat open, a block or the contact's key exchange " +
                    "built ${after.kinds} (${after.submits} paid); a chat New Chat never touched builds ${baseline.kinds} " +
                    "(${baseline.submits} paid)",
                after.kinds.size <= baseline.kinds.size &&
                    after.kinds.flatten().all { it in baseline.kinds.flatten() } &&
                    after.submits <= baseline.submits,
            )
        }

    /** What chat opens, blocks and the contact's key exchange built and paid after a restart. */
    private data class Automatic(
        val kinds: List<List<String>>,
        val submits: Int,
    )

    private fun refusingWorld(peer: String = OneDecisionWorld.PEER): OneDecisionWorld =
        OneDecisionWorld(peer).apply {
            memory.consent = true
            fundsConfirmed()
            // The store refuses every write of the first-contact hold and of the withdrawn setup (a full disk, a failed commit).
            memory.answers["setFirstContactDeclined"] = false
            memory.answers["setAutomaticSetupWithdrawn"] = false
        }

    private suspend fun afterARestart(world: OneDecisionWorld): Automatic {
        val vm = world.chatScreen()
        repeat(2) {
            world.openChat(vm)
            repeat(3) { world.funds.block(vm) }
            HandshakeHarness.awaitIdle(vm)
        }
        HandshakeHarness.handleKexMemo(vm, HandshakeHarness.kexMemoFrom(world.peer, E2EEncryption.generateKeyPair()), KEX_TX)
        HandshakeHarness.awaitIdle(vm)
        repeat(2) { world.funds.block(vm) }
        HandshakeHarness.awaitIdle(vm)
        world.funds.paymentsSettled()
        val built = world.funds.seam.proposalUris
        return Automatic(built.map(Zip321Request::kinds), world.submits())
    }

    private companion object {
        const val KEX_TX = "synthetic-zc2653-contact-kex"

        /** What the form shows (and keeps across its notice): ZchatComposeVM's typed text. */
        fun typedText(form: ZchatComposeVM): Any? =
            ZchatComposeVM::class.java
                .getDeclaredField("message")
                .apply { isAccessible = true }
                .get(form)

        /** The end of the process: process-wide state and holds gone, the store kept; the chat is a Tunnel chat. */
        fun restartOver(world: OneDecisionWorld) {
            AutoSpendVm.resetProcessState()
            AutoSpendVm.setHistoryRead(true)
            FirstMessagePlanChat.resetOwedKexState()
            LiveSenders.resetForTest()
            forgetProcessHolds()
            world.chat.fixture.mode = ConversationMode.TUNNEL
        }

        /** The end of the process for a declined first contact (as TheHoldAfterAFirstContactCancelOutlivesTheProcessTest). */
        fun forgetProcessHolds() {
            ChatViewModel::class.java.declaredFields
                .filter { Modifier.isStatic(it.modifiers) && it.name.contains("declin", ignoreCase = true) }
                .forEach { field ->
                    field.isAccessible = true
                    (field.get(null) as? MutableCollection<*>)?.clear()
                    (field.get(null) as? MutableMap<*, *>)?.clear()
                }
        }
    }
}
