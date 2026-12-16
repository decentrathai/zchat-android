package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.model.ChatSendCopy
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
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
 * ZC-2580 follow-up (high, money; W-205). The fix dee32cf25 opens the chat's first-contact question only when its hold
 * reached the disk, or, when the store refused the hold, when the withdrawn automatic setup did
 * (`firstContactHoldRefused`). When the store refuses BOTH writes the question must not be asked: nothing on disk would
 * keep a Cancel's "not now" past the process.
 *
 * Pinned: with a store that refuses `setFirstContactDeclined(peer, true)` and `setAutomaticSetupWithdrawn(peer, true)`,
 * a first message to a new contact (an older classic owed-KEX mark beside it) asks no question, builds and pays nothing,
 * hands the typed text back once (the input ends with the typed text, never twice, and the draft is
 * the typed text), and shows the storage notice ([ChatSendCopy.STORAGE_PAUSED_PAID_STEP]).
 *
 * Over [BundleChat], as [AFirstContactHoldTheStoreRefusesNeverPaysAfterARestartTest]. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AFirstContactQuestionWhoseHoldAndWithdrawTheStoreRefusesIsNotAskedTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        BundleChat.resetProcess()
        forgetProcessHolds()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
        BundleChat.resetProcess()
        forgetProcessHolds()
    }

    @Test
    fun `hold and withdraw both refused - the question is not asked, nothing paid, text back once, notice shown`() =
        runBlocking {
            val world = BundleChat(PEER)
            world.chat.kexOwed += PEER
            world.store.answers["setFirstContactDeclined"] = { false }
            world.store.answers["setAutomaticSetupWithdrawn"] = { false }
            val vm = world.screen()

            // What the chat screen does on Send: the text is the draft, an accepted send clears the input and the draft.
            vm.saveDraft(PEER, BundleChat.TEXT)
            val accepted = vm.sendMessage(PEER, BundleChat.TEXT)
            if (accepted) vm.clearDraft(PEER)
            HandshakeHarness.awaitIdle(vm)
            val state = HandshakeHarness.sendMessageState(vm)
            world.settled()

            // The input as the user sees it: kept when the send was refused, then any handed-back text merged in (ChatDetailView).
            val restored =
                vm.restoredTypedText.value
                    ?.takeIf { it.peerAddress == PEER }
                    ?.text
            // (A refusal before sendMessage returns both answers false and hands the text back, as the M2 plan refusal does;
            // the view's merge keeps it once. What counts is what the input and the draft end with.)
            val kept = if (accepted) "" else BundleChat.TEXT
            val input = if (restored == null) kept else mergedHandOffDraft(kept, restored)

            assertTrue(
                "the store refused both the first-contact hold and the withdrawn setup, and the question was asked anyway: $state",
                state !is SendMessageState.NeedsPaidActionConfirmation,
            )
            assertEquals(
                "with the hold and the withdraw refused something was built or paid: ${world.funds.proposed.map(Zip321Request::kinds)}",
                0 to 0,
                world.funds.proposed.size to world.funds.submits.get(),
            )
            assertEquals(
                "the input does not hold the typed text exactly once (send accepted: $accepted, handed back: $restored)",
                BundleChat.TEXT,
                input,
            )
            assertEquals("the draft is not the typed text", BundleChat.TEXT, world.chat.prefs.getDraft(PEER))
            assertEquals(
                "the storage notice is not on screen",
                ChatSendCopy.STORAGE_PAUSED_PAID_STEP,
                (state as? SendMessageState.Error)?.message,
            )
            assertNull("a question opened after the notice", world.question(vm))
        }

    private companion object {
        val PEER = SyntheticUnifiedAddress.mainnet(seed = 258002)

        /** Empties every process-wide set of declined first contacts (as TheHoldAfterAFirstContactCancelOutlivesTheProcessTest). */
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
