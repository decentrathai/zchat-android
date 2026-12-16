package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ChatMessage
import co.electriccoin.zcash.ui.screen.chat.model.ChatSendCopy
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ParkedFirstMessageChat.Companion.MESSAGE_COST
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
import java.lang.reflect.Proxy

/**
 * ZC-2824 (Fable review of bdcaacf66, lane 3-lite follow-ups; money-path rule 4, app-texts rule 2):
 *
 * 1. (P1) "Not sent — nothing was paid" is false after a restart. `rowsWithKexPaid` lives only in memory, and a first message
 *    whose run paid its key exchange and was parked to wait for the KEX's confirming change stores `failureReason = null`.
 *    A new process, the chat moved to Tunnel with the relay key bound, and a block stop the row with the nothing-paid text
 *    although 17,000 zat of its run went out. Wanted: the decision reads a durable fact that our key exchange is out (as
 *    `ownKexIsOut`, ChatViewModel ~1558: a stored KEX txid, a LIVE/MINED KEX ledger entry, a paid record), and the row
 *    says the setup was paid (or today's mode text), never that nothing was paid.
 * 2. (P2) The stopped row's text is chosen once, in Tunnel. When the chat goes back to Shielded the row still says "send it
 *    again as a new message (free over the relays)", which is false there: a new message costs, and Retry works. Wanted:
 *    what the row shows follows the chat's mode now, live and after a restart.
 * 3. (P2 wording) The Tunnel-pending dialog says "nothing is sent from this chat"; payments still go. Wanted: "no message
 *    is sent" (ES "no se envía ningún mensaje").
 *
 * What the row shows is `ChatSendCopy.failureReasonFor` applied to the row the view model emits (a two-argument overload
 * taking the chat's mode is used when the fix adds one). Real ChatViewModel over [ParkedFirstMessageChat] and
 * [FundsConfirmingChat]; every address, key and txid is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ModeStoppedRowStaysTrueAfterRestartAndModeReturnTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() {
        LiveSenders.resetForTest()
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        FirstMessagePlanChat.resetOwedKexState()
        NostrChatBridge.unregisterPublisher()
        kexPaidRows().clear()
    }

    @After
    fun tearDown() {
        kexPaidRows().clear()
        NostrChatBridge.unregisterPublisher()
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
        FirstMessagePlanChat.resetOwedKexState()
        LiveSenders.resetForTest()
    }

    // ---- helpers ----

    /** The contact's relay key and relay are bound for [peer] in [vm]'s store, as after a relay ZBOOT. */
    private fun bindRelayKey(
        vm: ChatViewModel,
        peer: String,
        seed: Int,
    ) {
        val inner =
            ChatViewModel::class.java
                .getDeclaredField("zchatPreferences")
                .apply { isAccessible = true }
                .get(vm) as ZchatPreferences
        val store =
            Proxy.newProxyInstance(ZchatPreferences::class.java.classLoader, arrayOf(ZchatPreferences::class.java)) { _, method, args ->
                when {
                    method.name == "getPeerNostrPubkey" && args?.get(0) == peer -> ClaimMarkChat.relayKey(seed)
                    method.name == "getPeerNostrRelay" && args?.get(0) == peer -> RELAY_URL
                    else ->
                        try {
                            method.invoke(inner, *(args ?: emptyArray()))
                        } catch (e: InvocationTargetException) {
                            throw e.targetException
                        }
                }
            } as ZchatPreferences
        PaymentHarness.setField(vm, "zchatPreferences", store)
        AutoSpendVm.setField(vm, "replyRefSentinel", '\u0001')
        AutoSpendVm.setField(vm, "replyRefPrefix", "\u0001RPL:")
        AutoSpendVm.setField(vm, "replyPreviewSep", '\u001f')
    }

    private fun stopText(vm: ChatViewModel): String? = (HandshakeHarness.sendMessageState(vm) as? SendMessageState.Error)?.message

    /** The reason line the row shows: failureReasonFor over the emitted row, with the chat's mode when the fix takes it. */
    private fun shownReason(
        world: FundsConfirmingChat,
        vm: ChatViewModel,
        rowId: String,
        mode: ConversationMode,
    ): String? {
        val message = world.shown(vm, rowId) ?: throw AssertionError("the stopped row is not shown on the chat screen")
        val withMode =
            ChatSendCopy::class.java.methods.firstOrNull { m ->
                m.name == "failureReasonFor" &&
                    m.parameterCount == 2 &&
                    m.parameterTypes.toSet() == setOf(ChatMessage::class.java, ConversationMode::class.java)
            }
        if (withMode == null) return ChatSendCopy.failureReasonFor(message)
        val args = withMode.parameterTypes.map { if (it == ChatMessage::class.java) message else mode }.toTypedArray()
        return try {
            withMode.invoke(ChatSendCopy, *args) as String?
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    private fun assertNotNothingPaid(
        why: String,
        text: String?,
    ) {
        assertFalse(
            "$why, yet the row says nothing was paid: $text",
            text.orEmpty().contains("nothing was paid", ignoreCase = true) || text == ChatSendCopy.MODE_STOPPED_NOTHING_PAID,
        )
    }

    /** A Shielded chat: a new message costs, so no "free over the relays", in English or in the shown text's Spanish. */
    private fun assertNoFreeRelayPromise(
        where: String,
        text: String?,
    ) {
        val en = text.orEmpty()
        for (claim in listOf("free over the relays", "send it again as a new message")) {
            assertFalse("$where, the chat is Shielded again, yet the row still says '$claim': $en", claim in en)
        }
        val id = ChatSendCopy.localizedResource(en) ?: return
        val name = ChatResourceText.stringName(id) ?: return
        val es = ChatResourceText.strings("values-es")[name].orEmpty()
        assertFalse(
            "$where, the chat is Shielded again, yet the Spanish row still promises the free relays: $es",
            "gratis por los relays" in es
        )
    }

    // ---- 1. P1: a restart forgets rowsWithKexPaid; the durable KEX fact still forbids "nothing was paid" ----

    @Test
    fun `a parked first message whose run paid its KEX does not say nothing was paid after a restart and a move to Tunnel`() =
        runBlocking {
            val c = ParkedFirstMessageChat.open(sendScopes, PEER_P1)
            c.wallet.select(available = 0, pending = 0) // the send's classifier: not enough now (the park path)
            c.vmWallet.select(available = 0, pending = MESSAGE_COST + 7_000) // the KEX's change confirms
            c.payKexAndAttemptMessage()
            assertEquals("fixture: the key exchange was not paid", KEX_ONLY, c.submits())
            val parked = c.world.row()
            assertTrue("fixture: the row was not parked as waiting for its funds: $parked", parked?.waitsForFunds() == true)
            assertEquals("fixture: the parked row holds a stored reason", null, parked?.failureReason)
            c.world.consent = false

            // The process ends: only the store is left (rowsWithKexPaid is gone with it).
            kexPaidRows().clear()
            val vm = c.world.restart(c.vm)
            assertTrue("fixture: the restart kept rowsWithKexPaid", kexPaidRows().isEmpty())
            bindRelayKey(vm, PEER_P1, 2824)

            // The chat moved to Tunnel (the relay key is bound); a block resumes the waiting row, which the move stops.
            c.world.chat.fixture.mode = ConversationMode.TUNNEL
            c.world.plan = "Fundable"
            c.world.block(vm)
            assertTrue(
                "fixture: the row was not stopped: ${c.world.row()}",
                PaymentHarness.eventually(ParkedFirstMessageChat.SETTLE_MS) { c.world.row()?.status == MessageStatus.FAILED.name },
            )
            assertTrue("the stop paid more than the KEX: ${c.submits()} submits", c.world.staysAt(KEX_ONLY))

            val row = c.world.row()!!
            val why = "the run of this row paid its key exchange (17,000 zat) before the restart"
            assertNotNothingPaid("$why (stored reason)", row.failureReason)
            assertNotNothingPaid("$why (the stop's message)", stopText(vm))
            val shown = shownReason(c.world, vm, row.id, ConversationMode.TUNNEL)
            assertNotNothingPaid("$why (the row's reason line)", shown)
            val allowed =
                setOf(
                    ChatSendCopy.FAILED_FUNDS_CONFIRMING_SETUP_PAID,
                    ChatSendCopy.FAILED_BUILD_TOO_LONG_KEX_PAID,
                    ChatSendCopy.ACCEPT_FIRST_NOT_SENT_SETUP_PAID,
                    ChatSendCopy.FAILED_SHORT_SETUP_PAID,
                    ChatSendCopy.RETRY_MODE_CHANGED,
                )
            assertTrue(
                "the row shows neither a setup-paid text, a may-have-been-sent text nor the mode text: $shown",
                shown in allowed ||
                    shown.orEmpty().contains("may have been sent", ignoreCase = true) ||
                    shown.orEmpty().contains("setup", ignoreCase = true) &&
                    shown.orEmpty().contains("went out"),
            )
        }

    // ---- 2. P2: the chat returns to Shielded; the row's text follows ----

    @Test
    fun `a nothing-paid row no longer promises a free new message once the chat is Shielded again`() =
        runBlocking {
            val world = FundsConfirmingChat(PEER_P2)
            val vm = world.screen()
            val accepted = world.acceptWhileConfirming(vm, TYPED)
            assertTrue("fixture: the reply does not wait for its funds", world.isWaiting(accepted.id))
            world.consent = false
            bindRelayKey(vm, PEER_P2, 2825)

            world.chat.fixture.mode = ConversationMode.TUNNEL
            world.plan = "Fundable"
            world.block(vm)
            assertEquals("fixture: the reply was not stopped", MessageStatus.FAILED.name, world.row()?.status)
            assertEquals(
                "fixture: the Tunnel stop did not write the nothing-paid text",
                ChatSendCopy.MODE_STOPPED_NOTHING_PAID,
                world.row()?.failureReason,
            )

            // The chat goes back to Shielded (the mode its price was accepted in): Retry works there, a new message costs.
            world.chat.fixture.mode = ConversationMode.VAULT
            world.block(vm)
            assertNoFreeRelayPromise("on the open screen", shownReason(world, vm, accepted.id, ConversationMode.VAULT))

            val after = world.restart(vm)
            bindRelayKey(after, PEER_P2, 2825)
            assertNoFreeRelayPromise("after a restart", shownReason(world, after, accepted.id, ConversationMode.VAULT))
            assertTrue("fixture: something was paid", world.staysAt(0))
        }

    // ---- 3. P2 wording: the Tunnel-pending dialog names messages ----

    @Test
    fun `the Tunnel-pending dialog says no message is sent, not that nothing is sent`() {
        val en = ChatResourceText.strings("values")[DIALOG] ?: throw AssertionError("no English $DIALOG")
        assertTrue("the English dialog does not say 'no message is sent': $en", "no message is sent" in en)
        assertFalse("the English dialog still says 'nothing is sent' (payments still go): $en", "nothing is sent" in en)
        val es = ChatResourceText.strings("values-es")[DIALOG] ?: throw AssertionError("no Spanish $DIALOG")
        assertTrue("the Spanish dialog does not say 'no se envía ningún mensaje': $es", "no se envía ningún mensaje" in es)
        assertFalse("the Spanish dialog still says 'no se envía nada' (payments still go): $es", "no se envía nada" in es)
    }

    @Suppress("UNCHECKED_CAST")
    private fun kexPaidRows(): MutableSet<String> =
        ChatViewModel::class.java
            .getDeclaredField("rowsWithKexPaid")
            .apply { isAccessible = true }
            .get(null) as MutableSet<String>

    private companion object {
        const val PEER_P1 = "usyntheticzc2824restartkex001"
        const val PEER_P2 = "usyntheticzc2824backshield001"
        const val TYPED = "synthetic zc2824 reply before the answer"
        const val KEX_ONLY = 1
        const val DIALOG = "chat_mode_dialog_tunnel_pending"
        const val RELAY_URL = "wss://relay.zsend.xyz"
    }
}
