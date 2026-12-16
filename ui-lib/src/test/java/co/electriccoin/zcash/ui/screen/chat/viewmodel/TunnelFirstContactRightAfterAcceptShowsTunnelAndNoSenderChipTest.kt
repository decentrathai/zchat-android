package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.model.Conversation
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.MessageAuthentication
import co.electriccoin.zcash.ui.screen.chat.model.TunnelPendingAccept
import co.electriccoin.zcash.ui.screen.chat.model.UnverifiedChip
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ClaimMarkChat.Companion.relayKey
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakePassFixture.Companion.NEW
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
import java.lang.reflect.InvocationTargetException

/**
 * ZC-2876, ZC-2877 (Fable's review of the ZC-2805 fix 57fa8e839): a Tunnel New Chat first contact that reached the receiver
 * as ONE transaction (FirstContactBundle shape "KZ": the INIT, the KEX and the ZBOOT), read by the real history pass
 * ([HandshakePassFixture]), with the stores of [TunnelBundleWaitingForAcceptShowsTunnelAndNoSenderChipTest].
 *
 * - ZC-2876: Accept submits its one answer and settleChatRequest clears the hold, which clears the Accept slot with it
 *   (ZchatPreferences.setInboundKexAwaitingAccept); the held ZBOOT is adopted only by a later pass. Until then the header
 *   (AndroidChat: the Tunnel-pending label, else the stored mode word) must not fall back to "Mode: Shielded": it shows the
 *   Tunnel-pending label or the Tunnel mode. Accept still pays exactly one transaction and nothing else.
 * - ZC-2877: in the pass that first acts on the mined KEX, markRowsBeforeContactKex reads the stored contact key before that
 *   pass's KEX handler stores it, so the rows that pass lists are not marked pre-session. Accept right after it, with no
 *   further pass: the bundle's own INIT (sent in the KEX's own transaction, before any session) must show no
 *   "Sender not verified" chip.
 * - Guards (true before and after the fix): a KEXACK of the chat mined below the KEX keeps the chip on the bundle's INIT; a
 *   KEX in a later transaction that carries another key exempts nothing of its transaction; a row mined above the KEX in
 *   another transaction keeps the chip; a bundle ZBOOT signed by another key fills no Accept slot and binds no relay key.
 *
 * Every address, key and id is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TunnelFirstContactRightAfterAcceptShowsTunnelAndNoSenderChipTest {
    private val sendScopes = SendHarnessScopes()
    private val scheduler = TestCoroutineScheduler()
    private val peer = SyntheticUnifiedAddress.mainnet(seed = 287601)
    private val stranger = SyntheticUnifiedAddress.mainnet(seed = 287602)

    private companion object {
        const val CONV = "ZC2876A1"
        const val RELAY_SEED = 2876
        const val TEXT = "synthetic tunnel first contact 2876"
        const val LATER = "synthetic later row 2876"
    }

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher(scheduler))
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        NostrChatBridge.unregisterPublisher()
    }

    @After
    fun tearDown() {
        NostrChatBridge.unregisterPublisher()
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
    }

    private class World(
        val f: HandshakePassFixture,
        val s: BundleStores,
        val contactKey: String,
        /** The history pass run (1-based) after which the contact's key was first stored. */
        val keyStoredAtRun: Int,
    )

    /**
     * The receiver after reading the bundle (message, KEX, ZBOOT) mined at NEW + 10, plus [extra] transactions. With
     * [stopWhenKeyStored] the pass runs one run at a time and stops after the run whose KEX handler first stored the
     * contact's key (ZC-2877); otherwise it runs as a complete scan (two runs).
     */
    private suspend fun received(
        stopWhenKeyStored: Boolean = false,
        bootSigner: (contact: co.electriccoin.zcash.ui.screen.chat.crypto.E2EKeyPair) ->
        co.electriccoin.zcash.ui.screen.chat.crypto.E2EKeyPair = { it },
        extra: HandshakePassFixture.(contact: co.electriccoin.zcash.ui.screen.chat.crypto.E2EKeyPair) -> Map<String, List<String>> =
            { emptyMap() },
    ): World {
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        val f = HandshakePassFixture(scheduler, peer)
        val s = BundleStores(f).also { it.install() }
        s.realAcceptSlot = true
        f.open()
        val contact = E2EEncryption.generateKeyPair()
        val memos =
            listOf(
                BundleMemos.message(CONV, peer, TEXT),
                BundleMemos.kex(CONV, peer, contact),
                BundleMemos.zboot(CONV, bootSigner(contact), relayKey(RELAY_SEED)),
            )
        f.received("kz-2876", "unused placeholder", minedAt = NEW + 10)
        f.bundleMemos(mapOf("kz-2876" to memos) + f.extra(contact))
        var storedAt = 0
        if (stopWhenKeyStored) {
            for (run in 1..4) {
                f.pass(times = 1)
                if (f.prefs.e2ePeerKey[peer] == contact.publicKey) {
                    storedAt = run
                    break
                }
            }
        } else {
            f.pass()
            if (f.prefs.e2ePeerKey[peer] == contact.publicKey) storedAt = 2
        }
        return World(f, s, contact.publicKey, storedAt)
    }

    private fun World.labelShown(): Boolean =
        TunnelPendingAccept.showsTunnelPendingAccept(
            holdStands = f.prefs.awaitingAccept[peer] != null,
            acceptSlotBoot = s.slotStore.getAcceptWaitingBoot(peer),
            claimStands = s.maps.claims[peer] != null,
            legacyMarkStands = s.maps.legacy[peer] != null,
            storedMode = s.maps.modes[peer],
            ownBootSentPubkey = s.maps.sentNostrBoot[peer],
        )

    /** The header as AndroidChat draws it: the Tunnel-pending label, else the stored mode word (unset reads Shielded). */
    private fun World.headerSaysTunnel(): Boolean {
        val modeWord = s.maps.modes[peer] ?: ConversationMode.VAULT
        return labelShown() || modeWord == ConversationMode.TUNNEL
    }

    private fun World.state(): String =
        "hold=${f.prefs.awaitingAccept[peer] != null}, contactKeyStored=${f.prefs.e2ePeerKey[peer] == contactKey}, " +
            "acceptSlot=${s.slotStore.getAcceptWaitingBoot(peer) != null}, slotWrites=${s.called("holdAcceptWaitingBoot").size}, " +
            "mode=${s.maps.modes[peer]}, keyChanged=${peer in s.maps.keyChanged}, relayBound=${s.maps.nostr[peer] != null}, " +
            "ownBoot=${s.maps.sentNostrBoot[peer] != null}, " +
            "proposals=${f.seam.proposalRequests.get()}, submits=${f.seam.submits.get()}"

    /** Accept's tap, run to its end; the fixture checks that it paid its one answer for the contact's key. */
    private suspend fun World.accept() {
        assertEquals("fixture: the first contact is not waiting for Accept (${state()})", contactKey, f.prefs.awaitingAccept[peer])
        assertEquals("fixture: something was paid before Accept (${state()})", 0, f.seam.proposalRequests.get())
        f.vm.acceptInboundKexRequest(peer)
        f.idle()
        assertEquals("fixture: Accept did not propose exactly one transaction (${state()})", 1, f.seam.proposalRequests.get())
        assertEquals("fixture: Accept did not submit exactly one transaction (${state()})", 1, f.seam.submits.get())
        assertEquals(
            "fixture: Accept's answer was not stamped for the contact's key (the settlement rule reads it)",
            f.prefs.receivedKex[peer],
            f.prefs.sentKexAck[peer],
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun World.live(conversations: List<Conversation>): List<Conversation> {
        val method =
            ChatViewModel::class.java.declaredMethods
                .single { it.name == "conversationsWithLiveStatus" && it.parameterCount == 4 }
                .apply { isAccessible = true }
        return try {
            method.invoke(f.vm, conversations, emptyMap<String, String>(), emptyMap<String, Long>(), System.currentTimeMillis())
                as List<Conversation>
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    /** The chip ChatDetailView shows on the received row [text], over the newest pass's list with the live status. */
    private fun World.chipOn(text: String): Pair<UnverifiedChip?, String> {
        val conversation =
            live(f.lastConversations.orEmpty()).firstOrNull { it.peerAddress == peer }
                ?: throw AssertionError("fixture: the pass listed no chat for the contact")
        val row =
            conversation.messages.firstOrNull { !it.isOutgoing && it.text == text }
                ?: throw AssertionError("fixture: the row '$text' is not listed: ${conversation.messages.map { it.text }}")
        val chip =
            MessageAuthentication.unverifiedChip(
                isOutgoing = row.isOutgoing,
                authenticated = row.authenticated,
                isE2EReady = conversation.isE2EReady,
                preSession = row.preSession,
                isPaymentRequest = row.paymentRequest != null,
                senderSessionExists = conversation.senderChipSessionExists,
            )
        return chip to
            "isE2EReady=${conversation.isE2EReady}, ackSettled=${conversation.e2eAckSettled}, preSession=${row.preSession}, " +
            "authenticated=${row.authenticated}, relayBound=${s.maps.nostr[peer] != null}"
    }

    // ---- ZC-2876: the header right after Accept ----

    @Test
    fun `ZC-2876 right after Accept submits its one answer, with no further pass, the header says Tunnel, not Shielded`() =
        runBlocking {
            val w = received()
            assertTrue("fixture: the Tunnel-pending label is not shown before Accept (${w.state()})", w.labelShown())
            w.accept()
            assertTrue(
                "right after Accept of a Tunnel first contact (KZ bundle), with no further pass, the header says 'Mode: Shielded' " +
                    "(the hold and its Accept slot went with the answer, the held ZBOOT is not adopted yet): ${w.state()}",
                w.headerSaysTunnel(),
            )
            val seam = w.f.seam
            val proposed = seam.proposalRequests.get()
            val submitted = seam.submits.get()
            assertEquals("Accept paid more than its one answer (${w.state()})", 1, proposed)
            assertEquals("Accept submitted more than its one answer (${w.state()})", 1, submitted)
        }

    // ---- ZC-2877: the first message's chip right after Accept, in the pass that stored the key ----

    @Test
    fun `ZC-2877 the bundle read in the pass that first stores its key, then Accept with no further pass - no Sender not verified chip`() =
        runBlocking {
            val w = received(stopWhenKeyStored = true)
            assertTrue("fixture: no single pass run stored the contact's key (${w.state()})", w.keyStoredAtRun > 0)
            w.accept()
            val (chip, why) = w.chipOn(TEXT)
            assertNull(
                "the first message of a Tunnel first contact, read in the pass that first stored the key " +
                    "(run ${w.keyStoredAtRun}), reads 'Sender not verified' right after Accept with no further pass ($why)",
                chip,
            )
        }

    // ---- Guards: these keep the chip, or bind nothing, before and after the fix ----

    private suspend fun World.chipAfterAcceptNowAndAfterAPass(
        text: String,
        what: String,
    ) {
        accept()
        val (now, whyNow) = chipOn(text)
        assertEquals("$what: no 'Sender not verified' chip right after Accept ($whyNow)", UnverifiedChip.SENDER, now)
        f.pass()
        val (later, whyLater) = chipOn(text)
        assertEquals("$what: no 'Sender not verified' chip after Accept and a pass ($whyLater)", UnverifiedChip.SENDER, later)
    }

    @Test
    fun `guard - a KEXACK of the chat mined below the KEX keeps the chip on the bundle's first message`() =
        runBlocking {
            val w =
                received { _ ->
                    this.received("ack-below", "unused placeholder", minedAt = NEW + 5)
                    mapOf("ack-below" to listOf(BundleMemos.answer(CONV, peer, E2EEncryption.generateKeyPair())))
                }
            w.chipAfterAcceptNowAndAfterAPass(TEXT, "a row of a chat whose KEXACK was mined below the KEX")
        }

    @Test
    fun `guard - a KEX in a later transaction that carries another key exempts nothing of its transaction`() =
        runBlocking {
            // The later transaction is mined after Accept, so its KEX of another key cannot hold the Accept back.
            val w = received()
            w.accept()
            w.f.received("other-key", "unused placeholder", minedAt = NEW + 20)
            w.f.bundleMemos(
                mapOf(
                    "other-key" to
                        listOf(
                            BundleMemos.message(CONV, peer, LATER),
                            BundleMemos.kex(CONV, stranger, E2EEncryption.generateKeyPair()),
                        ),
                ),
            )
            w.f.pass()
            assertEquals("fixture: the contact's held key changed (${w.state()})", w.contactKey, w.f.prefs.e2ePeerKey[peer])
            val (chip, why) = w.chipOn(LATER)
            assertEquals(
                "a row mined above the KEX, beside a KEX of another key, has no 'Sender not verified' chip ($why)",
                UnverifiedChip.SENDER,
                chip,
            )
        }

    @Test
    fun `guard - a row mined above the KEX in another transaction keeps the chip`() =
        runBlocking {
            val w =
                received { _ ->
                    this.received("later-row", "unused placeholder", minedAt = NEW + 20)
                    mapOf("later-row" to listOf(BundleMemos.message(CONV, peer, LATER)))
                }
            w.chipAfterAcceptNowAndAfterAPass(LATER, "a row mined above the KEX in another transaction")
        }

    @Test
    fun `guard - a bundle ZBOOT signed by another key leaves the Accept slot empty and binds no relay key`() =
        runBlocking {
            val forger = E2EEncryption.generateKeyPair()
            val w = received(bootSigner = { forger })
            assertEquals(
                "fixture: the first contact is not waiting for Accept (${w.state()})",
                w.contactKey,
                w.f.prefs.awaitingAccept[peer],
            )
            assertNull("a ZBOOT signed by another key filled the Accept slot (${w.state()})", w.s.slotStore.getAcceptWaitingBoot(peer))
            assertNull("a ZBOOT signed by another key bound a relay key before Accept (${w.state()})", w.s.maps.nostr[peer])
            w.accept()
            w.f.pass()
            assertNull("a ZBOOT signed by another key bound a relay key after Accept (${w.state()})", w.s.maps.nostr[peer])
            val mode = w.s.maps.modes[peer]
            assertTrue("a ZBOOT signed by another key moved the chat to Tunnel (${w.state()})", mode != ConversationMode.TUNNEL)
        }
}
