package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.ZMSGProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.URLDecoder
import java.util.Base64

/**
 * ZC-2193 (register, low; Fable's re-review of ee5a60d3d..73552a5d3) — the user deletes a waiting New Chat first message, and
 * the completed Delete withdraws the contact's automatic setup (setAutomaticSetupWithdrawn). While the funds still confirm,
 * the user starts New Chat to the same contact again and taps Pay on its price question. That Pay waits for the funds
 * (ZchatComposeVM.saveWaitingFirstMessage), which lifts no withdrawn mark, and the block resume (resumeFundsWaitRows) skips
 * every waiting row of a contact whose setup is withdrawn (ZC-2157). The new message, which the user did pay for, is
 * therefore never sent. No money moves; the user's message is lost.
 *
 * Wanted: once the funds confirm, a block sends the new message, exactly once. Control: the same New Chat with no earlier
 * delete goes out the same way.
 *
 * Real ZchatComposeVM and ChatViewModel over [OneDecisionWorld]. Every address, key and txid is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NewChatAfterADeletedFirstMessageIsSentOnceFundedTest {
    private val sendScopes = SendHarnessScopes()

    private companion object {
        const val BLOCKS = 2
        const val SECOND_WORDS = "synthetic second first words"
        const val KEX = "KEX"
        const val MESSAGE = "message"
    }

    @Before
    fun setUp() {
        LiveSenders.resetForTest()
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        FirstMessagePlanChat.resetOwedKexState()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
        FirstMessagePlanChat.resetOwedKexState()
        LiveSenders.resetForTest()
    }

    @Test
    fun `a new chat paid while the funds confirm, after the user deleted an earlier first message, is sent once funded`() =
        runBlocking {
            val world = tunnelWorld()
            val vm = world.chatScreen()
            payWhileConfirming(world, OneDecisionWorld.FIRST_WORDS)
            vm.hideMessage(world.funds.row()!!.id)
            assertNull("fixture: the deleted row is still on disk", world.funds.row())
            assertTrue("fixture: the delete did not withdraw the setup", world.store.isAutomaticSetupWithdrawn(world.peer))
            assertSentOnceFunded(world, vm, "after a deleted first message")
        }

    @Test
    fun `control - the same new chat with no earlier delete is sent once funded`() =
        runBlocking {
            val world = tunnelWorld()
            val vm = world.chatScreen()
            assertSentOnceFunded(world, vm, "control: no earlier delete")
        }

    private fun tunnelWorld(): OneDecisionWorld =
        OneDecisionWorld().apply {
            memory.answers["getQuotedChatSetupPeers"] = setOf(peer)
            fundsStillConfirming()
        }

    private suspend fun payWhileConfirming(
        world: OneDecisionWorld,
        text: String,
    ) {
        // A New Chat form of its own: the earlier Pay's move to the chat is not this form's.
        world.navigation.commands.clear()
        val form = world.newChatIn(ConversationMode.TUNNEL, text)
        world.tap(form)
        world.pay(form)
        assertNotNull("fixture: Pay saved no waiting row", world.funds.row())
        assertEquals("fixture: Pay paid while the funds confirm", 0, world.submits())
    }

    private suspend fun assertSentOnceFunded(
        world: OneDecisionWorld,
        vm: ChatViewModel,
        why: String,
    ) {
        world.fundsStillConfirming()
        payWhileConfirming(world, SECOND_WORDS)
        val row = world.funds.row()!!
        assertTrue("fixture: the new row is not waiting", world.funds.isWaiting(row.id))
        world.fundsConfirmed()
        repeat(BLOCKS) {
            world.funds.block(vm)
            world.funds.paymentsSettled()
        }
        val paid = kinds(world)
        assertEquals(
            "the new first message the user paid for was not sent exactly once after a block with funds ($why; paid: " +
                "$paid; row on disk: ${world.funds.row()?.let { "${it.status}, pending ${it.isPending}" }}; setup " +
                "withdrawn: ${world.store.isAutomaticSetupWithdrawn(world.peer)})",
            1,
            paid.count { it == MESSAGE },
        )
        assertTrue("a key exchange was paid more than once ($why; paid: $paid)", paid.count { it == KEX } <= 1)
    }

    /** What each submit paid for, in order: a KEX, or a message (any submit whose memos carry no KEX). */
    private fun kinds(world: OneDecisionWorld): List<String> =
        world.wallet.paid.toList().map { (uri, _) ->
            if (memosOf(uri).any { ZMSGProtocol.isKEXMessage(it) }) KEX else MESSAGE
        }

    private fun memosOf(uri: String): List<String> =
        Regex("""[?&]memo(?:\.\d+)?=([A-Za-z0-9_%=-]+)""")
            .findAll(uri)
            .mapNotNull { m ->
                runCatching {
                    val raw = URLDecoder.decode(m.groupValues[1], "UTF-8").trimEnd('=')
                    String(Base64.getUrlDecoder().decode(raw), Charsets.UTF_8)
                }.getOrNull()
            }.toList()
}
