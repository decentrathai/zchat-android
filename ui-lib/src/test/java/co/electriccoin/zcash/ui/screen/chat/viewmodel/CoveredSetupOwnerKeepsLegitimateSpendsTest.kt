package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ChatSendCopy
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
import co.electriccoin.zcash.ui.screen.chat.model.QuotedChatSetup
import co.electriccoin.zcash.ui.screen.chat.model.ZBootMessage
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Modifier
import java.net.URLDecoder
import java.util.Base64

/**
 * ZC-2216 Rev 2 (design ZC2216_DESIGN.md, R4) — guards: the owner check refuses only a deleted row's covered legs and
 * allowance; every legitimate spend goes on as today.
 * - 3: sent then deleted. A New Chat first message whose submit started is deleted by the user; once the contact answers,
 *   our ZBOOT is still delivered (a row that started its submit is not a deleted owner, R2).
 * - 3b (Rev 1 form; 332fed35f's over-broad guard): a contact with an old deleted FAILED first message (hidden, still on
 *   disk) gets a new first message that is sent and mined; once the contact answers, our ZBOOT is delivered.
 * - 6: New Chat Pay over a stale owner. Covered legs written by a retried row (the real writer) whose Delete did not save
 *   their withdraw; the user then starts New Chat to the same contact and pays: its own message and at most one KEX are
 *   paid, within its accepted total.
 * - 8: 2.13.0-format legs (three legs and an account, no owner) for a contact with no row: the chat open pays the covered
 *   KEX once, as today.
 *
 * Real ChatViewModel and ZchatComposeVM over [OneDecisionWorld]; every address, key and txid is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CoveredSetupOwnerKeepsLegitimateSpendsTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() {
        LiveSenders.resetForTest()
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        FirstMessagePlanChat.resetOwedKexState()
        forgetProcessZbootMemory()
    }

    @After
    fun tearDown() {
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
        FirstMessagePlanChat.resetOwedKexState()
        forgetProcessZbootMemory()
        LiveSenders.resetForTest()
    }

    @Test
    fun `3 - a first message deleted after its submit started still gets its ZBOOT once the contact answers`() =
        runBlocking {
            val world = OneDecisionWorld(peer = SyntheticUnifiedAddress.mainnet(seed = PEER_SEED))
            world.memory.answers["getQuotedChatSetupPeers"] = setOf(world.peer)
            val vm = world.chatScreen()
            val row = world.funds.acceptWhileConfirming(vm, OneDecisionWorld.FIRST_WORDS)
            world.fundsConfirmed()
            repeat(2) {
                world.funds.block(vm)
                world.funds.paymentsSettled()
            }
            assertTrue("fixture: the first message was not paid (${kinds(world)})", kinds(world).contains(MESSAGE))
            val onDisk = rows(world).firstOrNull { it.id == row.id }
            vm.hideMessage(row.id)
            world.contactAnswered()
            repeat(BLOCKS) {
                world.funds.block(vm)
                world.funds.paymentsSettled()
            }
            world.openChat(vm)
            world.funds.paymentsSettled()
            val paid = kinds(world)
            val atDelete =
                onDisk?.let { "on disk, submit started ${it.submitStartedAtMillis != null}, txids ${it.submittedTxIds.size}" }
                    ?: "gone"
            val state = "paid: $paid; the row at the delete: $atDelete"
            assertEquals("the ZBOOT of a sent and then deleted first message was not delivered ($state)", 1, paid.count { it == ZBOOT })
            assertTrue("a KEX was paid more than once ($state)", paid.count { it == KEX } <= 1)
        }

    @Test
    fun `3b - an old deleted FAILED first message does not stop the ZBOOT of a new first message that went out`() =
        runBlocking {
            val world = OneDecisionWorld(peer = SyntheticUnifiedAddress.mainnet(seed = PEER_SEED))
            world.memory.answers["getQuotedChatSetupPeers"] = setOf(world.peer)
            world.memory.consent = false
            val oldRow = oldDeletedFailedRow(world.peer)
            world.chat.prefs.addPendingMessage(oldRow)
            world.store.hideMessage(oldRow.id)
            val vm = world.chatScreen()
            world.fundsConfirmed()
            val form = world.newChatIn(ConversationMode.TUNNEL, NEW_WORDS)
            world.tap(form)
            world.pay(form)
            world.funds.paymentsSettled()
            repeat(2) {
                world.funds.block(vm)
                world.funds.paymentsSettled()
            }
            assertTrue("fixture: the new first message was not paid (${kinds(world)})", kinds(world).contains(MESSAGE))
            // Mined: the history pass shows it, and its in-flight row goes.
            rows(world).filter { it.id != oldRow.id }.forEach { world.chat.prefs.removePendingMessage(it.id) }
            world.contactAnswered()
            repeat(BLOCKS) {
                world.funds.block(vm)
                world.funds.paymentsSettled()
            }
            world.openChat(vm)
            world.funds.paymentsSettled()
            val paid = kinds(world)
            assertEquals(
                "the new first message's ZBOOT was not delivered once the contact answered, because of an older deleted " +
                    "row (paid: $paid)",
                1,
                paid.count { it == ZBOOT },
            )
            assertTrue("a KEX was paid more than once (paid: $paid)", paid.count { it == KEX } <= 1)
        }

    @Test
    fun `6 - New Chat Pay over legs a deleted row still owns pays its own message and at most one KEX, within its price`() =
        runBlocking {
            val (world, vm, rowId) = retriedRowOwningLegs()
            world.memory.answers["setQuotedChatSetup"] = false
            world.memory.answers["setZbootQuoted"] = false
            vm.hideMessage(rowId)
            world.memory.answers.remove("setQuotedChatSetup")
            world.memory.answers.remove("setZbootQuoted")
            assertNotNull("fixture: the deleted row's legs left the disk", world.store.getQuotedChatSetup(world.peer))
            world.fee(FundsConfirmingChat.NORMAL_FEE)
            world.fundsConfirmed()
            world.navigation.commands.clear()
            val form = world.newChatIn(ConversationMode.TUNNEL, NEW_WORDS)
            world.tap(form)
            val asked = world.pay(form)
            world.funds.paymentsSettled()
            repeat(BLOCKS) {
                world.funds.block(vm)
                world.funds.paymentsSettled()
            }
            val paid = kinds(world)
            val spent =
                world.wallet.paid
                    .toList()
                    .sumOf { it.second }
            val state = "paid: $paid, spent $spent of ${asked.totalCost.value} asked"
            assertEquals("the new first message was not paid exactly once ($state)", 1, paid.count { it == MESSAGE })
            assertTrue("more than one KEX was paid ($state)", paid.count { it == KEX } <= 1)
            assertTrue("the spend went beyond the new question ($state)", spent <= asked.totalCost.value)
        }

    @Test
    fun `8 - ownerless legs as 2-13-0 left them pay the covered KEX on a chat open, once`() =
        runBlocking {
            val world = OneDecisionWorld(peer = SyntheticUnifiedAddress.mainnet(seed = PEER_SEED))
            world.memory.answers["getQuotedChatSetupPeers"] = setOf(world.peer)
            val vm = world.chatScreen()
            world.chat.fixture.mode = ConversationMode.TUNNEL
            world.fundsConfirmed()
            world.store.setQuotedChatSetup(world.peer, QuotedChatSetup(kex = LEG, zboot = LEG).encode())
            val stored = world.store.getQuotedChatSetup(world.peer).orEmpty()
            assertEquals("fixture: not the 2.13.0 format", 3, stored.split("|").size)
            world.openChat(vm)
            world.funds.paymentsSettled()
            repeat(BLOCKS) {
                world.funds.block(vm)
                world.funds.paymentsSettled()
            }
            val paid = kinds(world)
            assertEquals("ownerless covered legs did not pay their KEX as today (paid: $paid)", 1, paid.count { it == KEX })
        }

    /** A first message stopped above its price, retried; Pay on the new figure stores the legs; the send is refused again. */
    private suspend fun retriedRowOwningLegs(): Triple<OneDecisionWorld, ChatViewModel, String> {
        val world = OneDecisionWorld(peer = SyntheticUnifiedAddress.mainnet(seed = PEER_SEED))
        world.memory.answers["getQuotedChatSetupPeers"] = setOf(world.peer)
        val vm = world.chatScreen()
        val row = world.funds.acceptWhileConfirming(vm, OneDecisionWorld.FIRST_WORDS)
        world.fee(FEE_ABOVE_THE_TOTAL)
        world.funds.plan = "Fundable"
        world.funds.block(vm)
        assertTrue(
            "fixture: the row did not stop above its price",
            PaymentHarness.eventually(FundsConfirmingChat.SETTLE_MS) {
                world.funds.row()?.failureReason == ChatSendCopy.FAILED_ABOVE_ACCEPTED_PRICE
            },
        )
        world.fee(HIGHER_FEE)
        assertTrue("fixture: Retry was refused", vm.retryMessage(world.peer, row.id))
        HandshakeHarness.awaitIdle(vm)
        assertNotNull("fixture: Retry asked no new figure", world.paidQuestion(vm))
        world.fee(FEE_ABOVE_THE_TOTAL)
        vm.confirmPaidAction()
        assertTrue(
            "fixture: the retried send was not refused above its new figure",
            PaymentHarness.eventually(FundsConfirmingChat.SETTLE_MS) {
                world.funds.row()?.let { it.failureReason == ChatSendCopy.FAILED_ABOVE_ACCEPTED_PRICE && !it.isPending } == true &&
                    world.store.getQuotedChatSetup(world.peer) != null
            },
        )
        world.funds.paymentsSettled()
        assertEquals("fixture: something was paid before the delete", 0, world.submits())
        return Triple(world, vm, row.id)
    }

    private fun oldDeletedFailedRow(peer: String) =
        ZchatPreferences.PendingMessageData(
            id = "pending_synthetic_zc2216r2_old",
            text = "synthetic old first words the user deleted",
            timestampMillis = System.currentTimeMillis() - OLD_MS,
            peerAddress = peer,
            isPending = false,
            status = MessageStatus.FAILED.name,
            sendAmountZatoshi = 1_000L,
            submitTracked = true,
        )

    private fun rows(world: OneDecisionWorld): List<ZchatPreferences.PendingMessageData> =
        world.chat.prefs
            .getPendingMessages()
            .filter { it.peerAddress == world.peer && it.isOutgoing }

    private fun kinds(world: OneDecisionWorld): List<String> =
        world.wallet.paid.toList().map { (uri, _) ->
            val memos = memosOf(uri)
            when {
                memos.any { ZMSGProtocol.isKEXAckMessage(it) } -> KEXACK
                memos.any { ZMSGProtocol.isKEXMessage(it) } -> KEX
                memos.any { ZBootMessage.isBootMessage(it) } -> ZBOOT
                else -> MESSAGE
            }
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

    private companion object {
        const val FEE_ABOVE_THE_TOTAL = 100_000L
        const val HIGHER_FEE = 30_000L
        const val LEG = 17_000L
        const val BLOCKS = 3
        const val PEER_SEED = 22_163
        const val NEW_WORDS = "synthetic new first words"
        const val OLD_MS = 86_400_000L
        const val KEX = "KEX"
        const val KEXACK = "KEXACK"
        const val ZBOOT = "ZBOOT"
        const val MESSAGE = "message"

        fun forgetProcessZbootMemory() {
            for (name in listOf("unsavedZbootWithdrawals", "unsentZbootQuotes")) {
                val field =
                    ChatViewModel::class.java.declaredFields.firstOrNull { it.name == name && Modifier.isStatic(it.modifiers) }
                        ?: continue
                field.isAccessible = true
                (field.get(null) as? MutableCollection<*>)?.clear()
                (field.get(null) as? MutableMap<*, *>)?.clear()
            }
        }
    }
}
