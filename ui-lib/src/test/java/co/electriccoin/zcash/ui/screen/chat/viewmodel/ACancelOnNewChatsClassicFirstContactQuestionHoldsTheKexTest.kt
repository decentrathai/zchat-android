package co.electriccoin.zcash.ui.screen.chat.viewmodel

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
 * ZC-2360 (high, money-path rule 2; GPT cross-family pass verified by Fable at 95ccbd82d). Owner decision W-205
 * (2026-11-19, "Stop it after Cancel"): a Cancel on the first-contact question means "not now", no automatic key
 * exchange for that chat until the user sends or taps Pay. At 95ccbd82d New Chat's Cancel holds the contact only for the
 * one-transaction question (`ZchatComposeVM.dismissPaidAction`: `if (dismissed?.bundleShape != null)`); its classic
 * first-contact questions hold nothing:
 * - NEW_CHAT_FIRST_MESSAGE_TUNNEL (a Tunnel first message whose one transaction cannot be built; the question quotes our
 *   key exchange and relay identity as setup legs);
 * - FIRST_MESSAGE (a Shielded first message while the funds still confirm, ZC-1306);
 * - NEW_CHAT_FIRST_MESSAGE (a Shielded first message with the funds ready; this New Chat has no ledger, so no bundle).
 * The user then opens the chat (after a restart; the chat opens in Tunnel, New Chat's default, since the Cancel stored no
 * mode), and the chat open or the next block pays our KEX (17,000 zat) under the standing automatic-setup consent.
 *
 * Over [OneDecisionWorld] (New Chat and the chat over one store and wallet; its New Chat has no send-attempt ledger, so it
 * always asks the classic question). GUARD: with no New Chat Cancel, the same chat open in the same world builds a key
 * exchange, so the triggers reach the KEX sender. Synthetic only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ACancelOnNewChatsClassicFirstContactQuestionHoldsTheKexTest {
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
    fun `GUARD - with no Cancel, the chat open in Tunnel under the standing consent builds our key exchange`() =
        runBlocking {
            val world = OneDecisionWorld().apply { memory.consent = true }
            world.fundsConfirmed()

            reopenInTunnel(world)

            assertTrue(
                "fixture: a chat open and blocks under the standing consent built no key exchange, so the test reaches nothing",
                world.chat.proposals() >= 1,
            )
        }

    @Test
    fun `a Cancel on New Chat's Tunnel first-contact question, a restart and a chat open in Tunnel build no key exchange`() =
        runBlocking {
            val world = OneDecisionWorld().apply { memory.consent = true }
            world.fundsConfirmed()
            cancelInNewChat(world, ConversationMode.TUNNEL, TUNNEL_ACTION)

            reopenInTunnel(world)

            assertNothingBuilt(world, "after a Cancel on New Chat's $TUNNEL_ACTION question")
        }

    @Test
    fun `a Cancel on New Chat's funds-waiting first-message question, a restart and a chat open in Tunnel build no key exchange`() =
        runBlocking {
            val world = OneDecisionWorld().apply { memory.consent = true }
            world.fundsStillConfirming()
            cancelInNewChat(world, ConversationMode.VAULT, WAITING_ACTION)
            world.fundsConfirmed()

            reopenInTunnel(world)

            assertNothingBuilt(world, "after a Cancel on New Chat's funds-waiting $WAITING_ACTION question")
        }

    @Test
    fun `GUARD - with no Cancel, the chat open in Shielded under the standing consent builds our key exchange`() =
        runBlocking {
            val world = OneDecisionWorld().apply { memory.consent = true }
            world.fundsConfirmed()

            reopenIn(world, ConversationMode.VAULT)

            assertTrue(
                "fixture: a Shielded chat open and blocks under the standing consent built no key exchange",
                world.chat.proposals() >= 1,
            )
        }

    @Test
    fun `a Cancel on New Chat's Shielded question with funds ready holds the contact and a chat open builds no key exchange`() =
        runBlocking {
            val world = OneDecisionWorld().apply { memory.consent = true }
            world.fundsConfirmed()
            cancelInNewChat(world, ConversationMode.VAULT, SHIELDED_ACTION)

            assertTrue(
                "the Cancel on New Chat's $SHIELDED_ACTION question wrote no W-205 hold for the contact",
                world.store.isFirstContactDeclined(world.peer),
            )

            reopenIn(world, ConversationMode.VAULT)

            assertNothingBuilt(world, "after a Cancel on New Chat's Shielded $SHIELDED_ACTION question (chat open in Shielded)")
            assertTrue("the W-205 hold ended without a send or Pay", world.store.isFirstContactDeclined(world.peer))
        }

    /** New Chat in [mode] with the first message typed: Send, check the question is [action], Cancel. */
    private suspend fun cancelInNewChat(
        world: OneDecisionWorld,
        mode: ConversationMode,
        action: String,
    ) {
        val form = world.newChatIn(mode)
        world.tap(form)
        val asked = NewChatPriceQuestion.require(form)
        assertEquals("fixture: New Chat did not ask the expected first-contact question", action, asked.action.name)
        NewChatPriceQuestion.cancel(form)
        world.settle(form)
        assertEquals("fixture: the Cancel paid", 0, world.submits())
        assertEquals("fixture: the Cancel built a payment", 0, world.chat.proposals())
    }

    /** The process ends (process-wide state and holds gone, the store kept); the chat opens in Tunnel; blocks arrive. */
    private suspend fun reopenInTunnel(world: OneDecisionWorld) = reopenIn(world, ConversationMode.TUNNEL)

    /** The process ends (process-wide state and holds gone, the store kept); the chat opens in [mode]; blocks arrive. */
    private suspend fun reopenIn(
        world: OneDecisionWorld,
        mode: ConversationMode,
    ) {
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        FirstMessagePlanChat.resetOwedKexState()
        LiveSenders.resetForTest()
        forgetProcessHolds()
        world.chat.fixture.mode = mode
        val vm = world.chatScreen()
        repeat(2) {
            world.openChat(vm)
            repeat(3) { world.funds.block(vm) }
            HandshakeHarness.awaitIdle(vm)
        }
        world.funds.paymentsSettled()
    }

    private fun assertNothingBuilt(
        world: OneDecisionWorld,
        whenText: String,
    ) {
        assertEquals(
            "a key exchange was built $whenText: ${world.funds.seam.proposalUris.map(Zip321Request::kinds)}",
            0,
            world.chat.proposals(),
        )
        assertEquals("something was paid $whenText", 0, world.submits())
    }

    private companion object {
        const val TUNNEL_ACTION = "NEW_CHAT_FIRST_MESSAGE_TUNNEL"
        const val WAITING_ACTION = "FIRST_MESSAGE"
        const val SHIELDED_ACTION = "NEW_CHAT_FIRST_MESSAGE"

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
