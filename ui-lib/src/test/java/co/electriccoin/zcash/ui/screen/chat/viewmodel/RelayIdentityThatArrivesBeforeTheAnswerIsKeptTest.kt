package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EKeyPair
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ClaimMarkChat.Companion.relayKey
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakePassFixture.Companion.NEW
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakePassFixture.Companion.SELF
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
import org.junit.Before
import org.junit.Test

/**
 * ZC-1274 (SPEC draft 3 section 2.4, test 15; W-196): after a one-transaction first contact the contact taps Accept, pays
 * its answer and publishes its relay identity (a v3 ZBOOT signed with the key it answers with) over the relays. That ZBOOT
 * usually reaches the starter before the answer is mined. Today attributeBoot maps it to the contact by its conversation id,
 * routeIncomingBoot finds no contact key ("no verified E2E identity yet") and drops it; the answer then binds no relay key
 * (a first-contact answer carries none) and the Tunnel waits for another ZBOOT.
 *
 * Must hold (the hold slot `answerwaitboot:<peer>`): such a ZBOOT is kept when `getPeerByConversationId(boot.convId)` is the
 * contact (our own id; the contact's own id in a crossed start or a re-contact), a durable fact says our KEX is out (here:
 * our mined bundle, whose pass stores the own KEX txid), and no contact key is stored. One blob per relay key (a newer epoch
 * replaces), at most 3 keys, and a blob under another id never evicts the one under our own id. Released in the answer's
 * branch after the key is stored (routeIncomingBoot, relay only): the relay key is bound. Cleared by forgetHeldBoots (Reset,
 * Delete chat, Destroy all, wallet change).
 *
 * Seam: the slot lives in the store; [BundleStores] answers every function named `*AnswerWait*`, `forgetHeldBoots` and
 * `findPeerByHeldBootNostrPubkey` with a real ZchatPreferencesImpl. The lines that hold today (cleared, no durable fact)
 * guard the fix. Real pass over [HandshakePassFixture]. Everything is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RelayIdentityThatArrivesBeforeTheAnswerIsKeptTest {
    private val sendScopes = SendHarnessScopes()
    private val scheduler = TestCoroutineScheduler()
    private val peer = SyntheticUnifiedAddress.mainnet(seed = 127415)

    private companion object {
        const val THEIR_ID = "ZFC15THR"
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

    private class Start(
        val f: HandshakePassFixture,
        val s: BundleStores,
        val own: String,
        val contact: E2EKeyPair,
    )

    /** Our bundle, mined and read; the contact's key pair it will answer with. [sent] false: no KEX of ours is out. */
    private suspend fun started(sent: Boolean = true): Start {
        val f = HandshakePassFixture(scheduler, peer)
        val s = BundleStores(f).also { it.install() }
        val (own, _) = f.ids.store.getOrCreateConversationIdForMessage(peer)
        f.ids.store.setConversationMapping(THEIR_ID, peer)
        f.open()
        val ours = E2EEncryption.generateKeyPair()
        f.prefs.ourKeyStore[peer] = ours.publicKey to ours.privateKey
        if (sent) {
            f.sent("bundle", "unused placeholder", peer, minedAt = NEW + 5)
            f.bundleMemos(mapOf("bundle" to BundleMemos.of(own, SELF, ours, relayKey(150))))
        }
        f.pass()
        return Start(f, s, own, E2EEncryption.generateKeyPair())
    }

    private suspend fun answered(start: Start) {
        start.f.received("answer", BundleMemos.answer(start.own, peer, start.contact), minedAt = NEW + 10)
        start.f.pass(times = 3)
        assertEquals("fixture: the answer was not taken", start.contact.publicKey, start.f.prefs.e2ePeerKey[peer])
    }

    @Test
    fun `a relay identity under our own id that came before the answer is bound once the answer is stored`() =
        runBlocking {
            val start = started()
            val boot = BundleMemos.zboot(start.own, start.contact, relayKey(151))
            assertNull("fixture: it was adopted with no contact key", start.f.relayBoot(boot))
            answered(start)
            assertEquals("the relay identity that came before the answer was lost", relayKey(151), start.s.maps.nostr[peer])
            assertNull("the slot outlived its release", start.s.slotStore.findPeerByHeldBootNostrPubkey(relayKey(151)))
        }

    @Test
    fun `a relay identity under the contact's own id (crossed start, re-contact) is kept too`() =
        runBlocking {
            val start = started()
            start.f.relayBoot(BundleMemos.zboot(THEIR_ID, start.contact, relayKey(152)))
            answered(start)
            assertEquals("a relay identity under the contact's own id was lost", relayKey(152), start.s.maps.nostr[peer])
        }

    @Test
    fun `one blob per relay key, the newer epoch replaces the older`() =
        runBlocking {
            val start = started()
            start.f.relayBoot(BundleMemos.zboot(start.own, start.contact, relayKey(153), epoch = 1L))
            start.f.relayBoot(BundleMemos.zboot(start.own, start.contact, relayKey(153), epoch = 2L))
            answered(start)
            assertEquals("the held relay identity was lost", relayKey(153), start.s.maps.nostr[peer])
            assertEquals("the newer epoch did not replace the older", 2L, start.s.maps.epochs[peer])
        }

    @Test
    fun `three blobs under another id never evict the one under our own id`() =
        runBlocking {
            val start = started()
            start.f.relayBoot(BundleMemos.zboot(start.own, start.contact, relayKey(154)))
            for (seed in 155..157) start.f.relayBoot(BundleMemos.zboot(THEIR_ID, E2EEncryption.generateKeyPair(), relayKey(seed)))
            answered(start)
            assertEquals("blobs under another id evicted the one under our own id", relayKey(154), start.s.maps.nostr[peer])
        }

    @Test
    fun `forgetHeldBoots (Reset, Delete chat, Destroy all, wallet change) clears it`() =
        runBlocking {
            val start = started()
            start.f.relayBoot(BundleMemos.zboot(start.own, start.contact, relayKey(158)))
            start.s.slotStore.forgetHeldBoots(peer)
            val named = start.s.slotStore.findPeerByHeldBootNostrPubkey(relayKey(158))
            assertNull("the slot still names the relay key after forgetHeldBoots", named)
            answered(start)
            assertNull("a cleared relay identity was bound after the answer", start.s.maps.nostr[peer])
        }

    @Test
    fun `with no KEX of ours out, a relay identity is not kept`() =
        runBlocking {
            val start = started(sent = false)
            start.f.relayBoot(BundleMemos.zboot(start.own, start.contact, relayKey(159)))
            assertNull("a relay identity was kept with no KEX of ours out", start.s.slotStore.findPeerByHeldBootNostrPubkey(relayKey(159)))
        }
}
