package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ClaimMarkChat.Companion.kexFrom
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ClaimMarkChat.Companion.relayKey
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ClaimMarkChat.Companion.v3Boot
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.awaitIdle
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.handleKexMemo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ZC-2814 (money-path rule 1; Fable plan critique v1, change 7) — owner session 24 Nov, HONOR: the receiver of a Tunnel
 * first contact tapped Accept on a banner that counted one transaction, paid the quoted answer (KEXACK, 19:57) and three
 * minutes later a second, unquoted 17,000 zat to the same contact (20:00).
 *
 * The path: while the key waits for Accept the contact's ZBOOT binds nothing (held, mode unset). The Accept banner counts
 * one transaction ([ChatViewModel.chatRequestAcceptTransactions]: the mode reads Shielded, so `zbootMayPayOnChain` is
 * false). After the answer the contact's ZBOOT is read again (every pass re-reads an on-chain one; a relay copy is handed
 * on) through `routeIncomingBoot(..., ZbootOnChainRule.QUOTED_IN_SHIELDED)`: it adopts Tunnel for the unset mode, then
 * replies `sendNostrBootHandshake(peer, replyRule)`. In a Tunnel chat QUOTED_IN_SHIELDED is the standing consent, so a
 * reply no relay takes falls back on-chain and pays a second handshake no question quoted.
 *
 * Wanted: Accept pays exactly the handshake its banner quoted. With the relays unreachable or taking nothing, our reply
 * ZBOOT, a block's ZBOOT retry and a chat open pay nothing more; with a relay that takes it the reply goes free.
 * Every address, key and id is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AFirstContactAcceptPaysOnlyItsQuotedHandshakeTest {
    private val sendScopes = SendHarnessScopes()
    private val scheduler = TestCoroutineScheduler()

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher(scheduler))
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        NostrChatBridge.unregisterPublisher()
        ClaimMarkChat.clearTunnelQueue()
    }

    @After
    fun tearDown() {
        NostrChatBridge.unregisterPublisher()
        ClaimMarkChat.clearTunnelQueue()
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
    }

    @Test
    fun `relays unreachable - Accept pays its one quoted handshake and the reply ZBOOT pays nothing`() =
        runBlocking {
            val accepted = acceptedTunnelFirstContact(seed = 28140, acks = null)
            assertEquals(
                "Accept quoted 1 transaction (the KEXACK) and paid ${accepted.chat.proposals()}: " +
                    "the reply ZBOOT of the Tunnel adoption went on-chain unquoted (ZC-2814)",
                1,
                accepted.chat.proposals(),
            )
        }

    @Test
    fun `no relay takes the reply ZBOOT - Accept pays its one quoted handshake and nothing else`() =
        runBlocking {
            val accepted = acceptedTunnelFirstContact(seed = 28142, acks = 0)
            assertEquals(
                "Accept quoted 1 transaction (the KEXACK) and paid ${accepted.chat.proposals()}: " +
                    "a 0-ack relay reply ZBOOT fell back on-chain unquoted (ZC-2814)",
                1,
                accepted.chat.proposals(),
            )
        }

    @Test
    fun `control - a relay takes the reply ZBOOT - it goes free and Accept pays its one quoted handshake`() =
        runBlocking {
            val accepted = acceptedTunnelFirstContact(seed = 28144, acks = 1)
            assertEquals("a relay took the reply ZBOOT and something more was paid", 1, accepted.chat.proposals())
            assertTrue(
                "the reply ZBOOT was not published to the contact's relay key: ${accepted.chat.publishes.size} publishes",
                accepted.chat.publishes.any { it.startsWith(accepted.contactRelayKey) },
            )
        }

    @Test
    fun `relays unreachable - a later block retry and a chat open pay nothing no question asked`() =
        runBlocking {
            val accepted = acceptedTunnelFirstContact(seed = 28146, acks = null)
            val afterReply = accepted.chat.proposals()
            // The block-tick ZBOOT flush (retryPendingTunnelZboots: every Tunnel chat with no delivered identity) and the
            // chat-open bootstrap (ensureNostrBootstrapSent), as a later Tunnel message's screen runs them.
            for (height in HandshakeHarness.START_HEIGHT + 1..HandshakeHarness.START_HEIGHT + 3) {
                retryPendingTunnelZboots(accepted.vm, height)
                awaitIdle(accepted.vm)
            }
            accepted.vm.ensureNostrBootstrapSent(accepted.chat.peer)
            awaitIdle(accepted.vm)
            assertEquals(
                "with no relay a block retry or a chat open paid ${accepted.chat.proposals() - afterReply} " +
                    "unquoted transaction(s) after the Accept (ZC-2814)",
                afterReply,
                accepted.chat.proposals(),
            )
            assertEquals("Accept quoted 1 transaction and the chat paid ${accepted.chat.proposals()}", 1, accepted.chat.proposals())
        }

    private class Accepted(
        val chat: ClaimMarkChat,
        val vm: ChatViewModel,
        val contactRelayKey: String,
    )

    /**
     * A Tunnel first contact received ([acks] null: no relay publisher, unreachable; else relays acknowledging [acks]),
     * its ZBOOT held while the key waits, Accept tapped, the answer paid, then the ZBOOT read again and Tunnel adopted.
     */
    private suspend fun acceptedTunnelFirstContact(
        seed: Int,
        acks: Int?,
    ): Accepted {
        val chat = ClaimMarkChat(SyntheticUnifiedAddress.mainnet(seed = seed), firstContact = true)
        if (acks != null) chat.relays(acks)
        val vm = chat.viewModel()
        val contact = E2EEncryption.generateKeyPair()
        val contactRelayKey = relayKey(seed % 97)

        handleKexMemo(vm, kexFrom(chat.peer, contact, "ZC2814K${seed % 10}"), "synthetic-zc2814-kex-$seed")
        awaitIdle(vm)
        assertEquals("fixture: the key waits for Accept", contact.publicKey, chat.prefs.awaitingAccept[chat.peer])
        assertNull("fixture: a plain first contact, no claim mark", chat.maps.claims[chat.peer])
        assertEquals("fixture: nothing paid before Accept", 0, chat.proposals())

        // The contact's ZBOOT (its relay identity) comes while the key waits: held, binds nothing, mode stays unset.
        val boot = v3Boot(contact, contactRelayKey)
        chat.route(vm, boot)
        awaitIdle(vm)
        assertTrue("fixture: the ZBOOT bound a relay key before Accept: ${chat.maps.binds}", chat.maps.binds.isEmpty())
        assertNull("fixture: the mode was set before Accept", chat.maps.modes[chat.peer])

        assertEquals("the Accept banner's count", 1, vm.chatRequestAcceptTransactions(chat.peer))
        vm.acceptInboundKexRequest(chat.peer)
        awaitIdle(vm)
        assertEquals("fixture: Accept paid its quoted answer (KEXACK)", 1, chat.proposals())

        // After the answer the ZBOOT is read again (the next pass re-reads the on-chain copy; a relay copy is handed on).
        chat.route(vm, boot)
        awaitIdle(vm)
        assertEquals("fixture: the contact's relay key is bound after Accept", contactRelayKey, chat.maps.nostr[chat.peer])
        assertEquals("fixture: the chat adopted Tunnel", ConversationMode.TUNNEL, chat.maps.modes[chat.peer])
        return Accepted(chat, vm, contactRelayKey)
    }

    private fun retryPendingTunnelZboots(
        vm: ChatViewModel,
        height: Long,
    ) {
        val method =
            ChatViewModel::class.java.declaredMethods.first { it.name == "retryPendingTunnelZboots" && it.parameterCount == 1 }
        method.isAccessible = true
        try {
            method.invoke(vm, height)
        } catch (e: java.lang.reflect.InvocationTargetException) {
            throw e.targetException
        }
    }
}
