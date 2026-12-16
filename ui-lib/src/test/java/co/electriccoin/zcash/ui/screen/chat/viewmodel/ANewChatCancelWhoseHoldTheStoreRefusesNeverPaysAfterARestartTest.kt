package co.electriccoin.zcash.ui.screen.chat.viewmodel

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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Modifier

/**
 * ZC-2588 (high, money-path rule 2; owner decision W-205: a Cancel on the first-contact question means "not now", no
 * automatic key exchange for that chat until the user sends or taps Pay). New Chat's Cancel
 * (`ZchatComposeVM.dismissPaidAction`, ZchatComposeVM.kt:1036) calls `ChatViewModel.holdFirstContactOf` and drops its
 * answer. When the store refuses `setFirstContactDeclined(peer, true)` the hold lives in this process only: nothing is
 * withdrawn on disk and nothing tells the user. After a restart the chat open and the next blocks pay the automatic key
 * exchange the user put off (the same class as ZC-2580, whose fix dee32cf25 covers only the chat screen's questions).
 *
 * Pinned: after New Chat's Cancel with a store that refuses the hold, a restart, chat opens and blocks build and pay
 * nothing, and New Chat shows the storage notice ([ChatSendCopy.STORAGE_PAUSED_PAID_STEP]) at the Cancel.
 *
 * Over [OneDecisionWorld] with the standing consent granted, as [ACancelOnNewChatsClassicFirstContactQuestionHoldsTheKexTest]
 * (its GUARD shows the same reopen in Tunnel builds our key exchange when nothing was cancelled). Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ANewChatCancelWhoseHoldTheStoreRefusesNeverPaysAfterARestartTest {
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
    fun `New Chat's Cancel whose hold the store refuses - after a restart a chat open and blocks pay nothing, and the user is told`() =
        runBlocking {
            val world = OneDecisionWorld().apply { memory.consent = true }
            world.fundsConfirmed()
            // The store refuses every write of the first-contact hold (a full disk, a failed commit).
            world.memory.answers["setFirstContactDeclined"] = false

            val form = world.newChatIn(ConversationMode.TUNNEL)
            world.tap(form)
            val asked = NewChatPriceQuestion.require(form)
            assertEquals("fixture: New Chat did not ask the Tunnel first-contact question", TUNNEL_ACTION, asked.action.name)
            NewChatPriceQuestion.cancel(form)
            world.settle(form)
            val afterCancel = form.state.value
            assertEquals("fixture: the Cancel paid", 0, world.submits())
            assertEquals("fixture: the Cancel built a payment", 0, world.chat.proposals())
            assertTrue("fixture: the store kept a hold it refused", !world.store.isFirstContactDeclined(world.peer))

            // The process ends (process-wide state and holds gone, the store kept); the chat opens in Tunnel; blocks arrive.
            AutoSpendVm.resetProcessState()
            AutoSpendVm.setHistoryRead(true)
            FirstMessagePlanChat.resetOwedKexState()
            LiveSenders.resetForTest()
            forgetProcessHolds()
            world.chat.fixture.mode = ConversationMode.TUNNEL
            val vm = world.chatScreen()
            repeat(2) {
                world.openChat(vm)
                repeat(3) { world.funds.block(vm) }
                HandshakeHarness.awaitIdle(vm)
            }
            world.funds.paymentsSettled()

            assertEquals(
                "after New Chat's Cancel on $TUNNEL_ACTION whose hold the store refused and a restart, a chat open or a block " +
                    "built ${world.chat.proposals()} automatic payment(s): ${world.funds.seam.proposalUris.map(Zip321Request::kinds)}",
                0,
                world.chat.proposals(),
            )
            assertEquals("after a refused New Chat hold and a restart something was paid", 0, world.submits())
            assertTrue(
                "the store refused New Chat's first-contact hold and New Chat did not show the storage notice " +
                    "(${ChatSendCopy.STORAGE_PAUSED_PAID_STEP}); its state after the Cancel: $afterCancel",
                afterCancel.toString().contains(ChatSendCopy.STORAGE_PAUSED_PAID_STEP),
            )
        }

    private companion object {
        const val TUNNEL_ACTION = "NEW_CHAT_FIRST_MESSAGE_TUNNEL"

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
