package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.model.Conversation
import co.electriccoin.zcash.ui.screen.chat.model.MessageAuthentication
import co.electriccoin.zcash.ui.screen.chat.model.TunnelPendingAccept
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException

/**
 * ZC-2805 (owner test 24 Nov, O2 and O3; device retest at 5fb1e11b7, 25 Nov, HONOR receiver, dumps hr_case1_request,
 * hr_case1_banner_1025, hr_case2_after_accept): a Tunnel New Chat first contact reaches a fresh receiver as ONE
 * transaction (FirstContactBundle shape "KZ": the INIT, our KEX and our ZBOOT; the sender's quote was the five-action
 * figure). Before Accept the receiver's header said "Mode: Shielded" (the key was stored: "End-to-end encrypted, contact not
 * verified"); right after Accept it still said Shielded and the first message read "Sender not verified".
 *
 * The Tunnel signal the receiver can read before Accept: the KEX itself carries none (a first-contact KEX carries the
 * address, not the relay fields: E2EEncryption.buildKEXWire), and the INIT carries no mode; the ZBOOT in the same
 * transaction is the signal (a Shielded sender's bundle is shape "K", no ZBOOT: ZchatComposeVM zbootDue needs TUNNEL).
 * HeldTunnelFirstContactShowsTunnelPendingLabelTest drives routeIncomingBoot by hand with the key already counted as
 * asked; this test reads the bundle through the real history pass (convertToConversations, [HandshakePassFixture]) with
 * the store as a stranger's KEX leaves it on the device (no asked record: adoptKeyOffer LIVE stores askedNow = false).
 *
 * Must hold:
 * - A. every memo order of a KZ bundle, read by the pass before Accept: the Accept hold stands and the header shows the
 *   Tunnel-pending label (TunnelPendingAccept: the Accept slot holds the bundle's ZBOOT, no mode stored, no claim). The
 *   K bundle (a Shielded sender) shows no Tunnel label (guard).
 * - B. right after Accept submits our answer (sentKexAckPubkey == receivedKexPubkey, nothing mined yet, the contact's
 *   relay identity not bound by an answer of theirs), the bundle's own INIT, which went out in the same transaction as the
 *   KEX and so before any session could exist, shows no "Sender not verified" chip, as ChatDetailView computes it
 *   (MessageAuthentication.unverifiedChip over the live conversation's senderChipSessionExists). Such a message is
 *   pre-session by construction (ZC-1910): it was mined at or before the KEX it carried.
 *
 * Every address, key and id is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TunnelBundleWaitingForAcceptShowsTunnelAndNoSenderChipTest {
    private val sendScopes = SendHarnessScopes()
    private val scheduler = TestCoroutineScheduler()
    private val peer = SyntheticUnifiedAddress.mainnet(seed = 280501)

    private companion object {
        const val CONV = "ZC2805A1"
        const val RELAY_SEED = 2805
        const val TEXT = "synthetic tunnel first contact 2805"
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
    )

    /** The receiver after the history pass read the bundle [memos] (indexes into message, KEX, ZBOOT) in [order]. */
    private suspend fun received(
        label: String,
        order: List<Int>,
        withZboot: Boolean = true,
    ): World {
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        val f = HandshakePassFixture(scheduler, peer)
        val s = BundleStores(f).also { it.install() }
        s.realAcceptSlot = true
        f.open()
        val contact = E2EEncryption.generateKeyPair()
        val all =
            listOf(
                BundleMemos.message(CONV, peer, TEXT),
                BundleMemos.kex(CONV, peer, contact),
                BundleMemos.zboot(CONV, contact, relayKey(RELAY_SEED)),
            )
        val memos = order.filter { withZboot || it != 2 }.map { all[it] }
        f.received(label, "unused placeholder", minedAt = NEW + 10)
        f.bundleMemos(mapOf(label to memos))
        f.pass()
        return World(f, s, contact.publicKey)
    }

    private fun World.paid(): Int = f.seam.proposalRequests.get()

    private fun World.labelShown(): Boolean =
        TunnelPendingAccept.showsTunnelPendingAccept(
            holdStands = f.prefs.awaitingAccept[peer] != null,
            acceptSlotBoot = s.slotStore.getAcceptWaitingBoot(peer),
            claimStands = s.maps.claims[peer] != null,
            legacyMarkStands = s.maps.legacy[peer] != null,
            storedMode = s.maps.modes[peer],
            ownBootSentPubkey = s.maps.sentNostrBoot[peer],
        )

    private fun World.state(): String =
        "hold=${f.prefs.awaitingAccept[peer] != null}, contactKeyStored=${f.prefs.e2ePeerKey[peer] == contactKey}, " +
            "ourKey=${f.prefs.ourKeyStore[peer] != null}, asked=${f.prefs.askedKey[peer] != null}, " +
            "acceptSlot=${s.slotStore.getAcceptWaitingBoot(peer) != null}, " +
            "slotWrites=${s.called("holdAcceptWaitingBoot").size}, claimSlotWrites=${s.called("holdClaimedBoot").size}, " +
            "mode=${s.maps.modes[peer]}, relayBound=${s.maps.nostr[peer] != null}, ownBoot=${s.maps.sentNostrBoot[peer] != null}"

    // ---- A. the header before Accept ----

    @Test
    fun `a Tunnel first contact in one transaction shows the Tunnel-pending label before Accept, in every memo order`() =
        runBlocking {
            val failures = mutableListOf<String>()
            for (order in BundleMemos.orders(listOf(0, 1, 2))) {
                val name = order.joinToString("") { "mkb"[it].toString() }
                val w = received("kz-$name", order)
                assertEquals("$name: fixture: the first contact is not waiting for Accept", w.contactKey, w.f.prefs.awaitingAccept[peer])
                val paid = w.paid()
                assertEquals("$name: something was paid before Accept", 0, paid)
                if (!w.labelShown()) failures += "$name: ${w.state()}"
            }
            assertTrue(
                "a Tunnel first contact (KZ bundle) waiting for Accept shows 'Mode: Shielded', not the Tunnel-pending label: " +
                    failures.joinToString("; "),
                failures.isEmpty(),
            )
        }

    @Test
    fun `guard - a Shielded first contact in one transaction (no ZBOOT) shows no Tunnel label`() =
        runBlocking {
            val w = received("k-only", listOf(0, 1), withZboot = false)
            assertEquals("fixture: the first contact is not waiting for Accept", w.contactKey, w.f.prefs.awaitingAccept[peer])
            assertFalse("a Shielded sender's first contact shows the Tunnel-pending label: ${w.state()}", w.labelShown())
            assertNull("a Shielded sender's first contact wrote a mode", w.s.maps.modes[peer])
        }

    // ---- B. the first message's chip right after Accept ----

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

    @Test
    fun `right after Accept submits the answer, the bundle's own first message shows no Sender not verified chip`() =
        runBlocking {
            val w = received("kz-accept", listOf(0, 1, 2))
            assertEquals("fixture: the first contact is not waiting for Accept", w.contactKey, w.f.prefs.awaitingAccept[peer])

            w.f.vm.acceptInboundKexRequest(peer)
            w.f.idle()
            val paid = w.paid()
            assertEquals("fixture: Accept did not pay exactly one answer", 1, paid)
            assertEquals(
                "fixture: Accept's answer was not stamped for the contact's key (the settlement rule reads it)",
                w.f.prefs.receivedKex[peer],
                w.f.prefs.sentKexAck[peer],
            )
            w.f.pass()

            val conversation =
                w.live(w.f.lastConversations.orEmpty()).firstOrNull { it.peerAddress == peer }
                    ?: throw AssertionError("fixture: the pass listed no chat for the contact")
            val first =
                conversation.messages.firstOrNull { !it.isOutgoing && it.text == TEXT }
                    ?: throw AssertionError("fixture: the bundle's first message is not listed: ${conversation.messages.map { it.text }}")
            val chip =
                MessageAuthentication.unverifiedChip(
                    isOutgoing = first.isOutgoing,
                    authenticated = first.authenticated,
                    isE2EReady = conversation.isE2EReady,
                    preSession = first.preSession,
                    isPaymentRequest = first.paymentRequest != null,
                    senderSessionExists = conversation.senderChipSessionExists,
                )
            assertNull(
                "the first message of a Tunnel first contact, sent with the KEX before any session, reads 'Sender not verified' " +
                    "right after Accept (isE2EReady=${conversation.isE2EReady}, ackSettled=${conversation.e2eAckSettled}, " +
                    "preSession=${first.preSession}, authenticated=${first.authenticated}, relayBound=${w.s.maps.nostr[peer] != null})",
                chip,
            )
        }
}
