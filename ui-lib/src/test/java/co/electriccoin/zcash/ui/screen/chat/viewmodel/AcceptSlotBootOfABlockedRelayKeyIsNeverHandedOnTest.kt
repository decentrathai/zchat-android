package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EKeyPair
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ClaimMarkChat.Companion.relayKey
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakePassFixture.Companion.NEW
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ZC-2895 (Fable's review of the ZC-2890 fix 55b39fc00): this process's copy of a contact's Accept slot
 * (ChatViewModel.acceptSlotBootsInProcess) must not be handed on at Accept once the stored slot no longer holds it.
 *
 * - The user declines the Open message request from relay key N (rejectMessageRequest -> blockNostrPubkey, which forgets
 *   the held ZBOOT naming N via forgetHeldBoots); the hold stays. Accepting the on-chain request must then bind no relay
 *   key from that ZBOOT and must not move the chat to Tunnel because of it.
 * - The hold moves to another key (the store drops the slot with it) and back to the first key: the old copy is not handed
 *   on unless the stored slot holds that ZBOOT again.
 *
 * Fixtures as [AcceptSlotBootForgottenByDeleteChatIsNeverHandedOnTest]; the fixture store's block and stored-slot reads are
 * answered by the real store ([BundleStores.slotStore]), so a block forgets the slot as in the app. Asserts are boolean and
 * print no key. Every address, key and id is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AcceptSlotBootOfABlockedRelayKeyIsNeverHandedOnTest {
    private val sendScopes = SendHarnessScopes()
    private val scheduler = TestCoroutineScheduler()
    private val peer = SyntheticUnifiedAddress.mainnet(seed = 289501)

    private companion object {
        const val CONV = "ZC2895A1"
        const val RELAY_SEED = 2895
        const val TEXT = "synthetic first contact 2895"
        const val BUNDLE = "kz-2895"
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
        val contact: E2EKeyPair,
    ) {
        val contactKey: String get() = contact.publicKey
    }

    private fun World.state(): String =
        "hold=${f.prefs.awaitingAccept[peer] != null}, holdIsContactKey=${f.prefs.awaitingAccept[peer] == contactKey}, " +
            "contactKeyStored=${f.prefs.e2ePeerKey[peer] == contactKey}, " +
            "acceptSlot=${s.slotStore.getAcceptWaitingBoot(peer) != null}, slotWrites=${s.called("holdAcceptWaitingBoot").size}, " +
            "relayKeyBlocked=${s.slotStore.isNostrPubkeyBlocked(relayKey(RELAY_SEED))}, " +
            "mode=${s.maps.modes[peer]}, relayBound=${s.maps.nostr[peer] != null}, " +
            "proposals=${f.seam.proposalRequests.get()}, submits=${f.seam.submits.get()}"

    /** The store the ViewModel writes through (the fixture's routed proxy). */
    private fun World.store(): ZchatPreferences =
        ChatViewModel::class.java
            .getDeclaredField("zchatPreferences")
            .apply { isAccessible = true }
            .get(f.vm) as ZchatPreferences

    /** Accept's tap, run to its end, for the held key; the fixture checks that it paid exactly its one answer. */
    private suspend fun World.accept() {
        assertTrue("fixture: the contact's key is not waiting for Accept (${state()})", f.prefs.awaitingAccept[peer] == contactKey)
        val before = f.seam.proposalRequests.get()
        f.vm.acceptInboundKexRequest(peer)
        f.idle()
        assertEquals("fixture: Accept did not propose exactly one transaction (${state()})", before + 1, f.seam.proposalRequests.get())
    }

    /**
     * The first contact (message and KEX, no ZBOOT in the transaction) read, its ZBOOT naming relay key N delivered over the
     * relays and held in the Accept slot. The fixture store's block and stored-slot calls go to the real store.
     */
    private suspend fun relayHeld(): Pair<World, String> {
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        val f = HandshakePassFixture(scheduler, peer)
        val s = BundleStores(f).also { it.install() }
        s.realAcceptSlot = true
        s.answers["blockNostrPubkey"] = { a -> s.slotStore.blockNostrPubkey(a[0] as String) }
        s.answers["isNostrPubkeyBlocked"] = { a -> s.slotStore.isNostrPubkeyBlocked(a[0] as String) }
        s.answers["getAcceptWaitingBoot"] = { a -> s.slotStore.getAcceptWaitingBoot(a[0] as String) }
        f.open()
        val contact = E2EEncryption.generateKeyPair()
        f.received(BUNDLE, "unused placeholder", minedAt = NEW + 10)
        f.bundleMemos(mapOf(BUNDLE to listOf(BundleMemos.message(CONV, peer, TEXT), BundleMemos.kex(CONV, peer, contact))))
        val w = World(f, s, contact)
        w.f.pass()
        assertTrue("fixture: the contact's key was not stored (${w.state()})", w.f.prefs.e2ePeerKey[peer] == w.contactKey)
        assertTrue("fixture: the contact's key does not wait for Accept (${w.state()})", w.f.prefs.awaitingAccept[peer] == w.contactKey)
        val boot = BundleMemos.zboot(CONV, w.contact, relayKey(RELAY_SEED))
        assertTrue("fixture: the relay ZBOOT was adopted while its key waits for Accept (${w.state()})", w.f.relayBoot(boot) == null)
        assertTrue("fixture: the relay ZBOOT bound a relay key before Accept (${w.state()})", w.s.maps.nostr[peer] == null)
        assertTrue(
            "fixture: the relay ZBOOT is not held in the Accept slot (${w.state()})",
            w.s.slotStore.getAcceptWaitingBoot(peer) != null,
        )
        return w to boot
    }

    @Test
    fun `ZC-2895 a ZBOOT whose relay key the user blocked by declining its Open request is not handed on at Accept`() =
        runBlocking {
            val (w, _) = relayHeld()
            val request =
                ZchatPreferences.MessageRequest(
                    senderNostrPubkeyHex = relayKey(RELAY_SEED),
                    senderAddress = peer,
                    relayUrl = "wss://relay.invalid",
                    firstMessage = "synthetic open request 2895",
                    timestampMillis = 1_000L,
                    eventId = "synthetic-event-2895",
                )
            // The fixture's ViewModel has no requests inbox flow; the decline writes it.
            PaymentHarness.setField(w.f.vm, "_messageRequests", MutableStateFlow<List<ZchatPreferences.MessageRequest>>(emptyList()))
            w.f.vm.rejectMessageRequest(request)
            w.f.idle()
            assertTrue(
                "fixture: the decline did not block the relay key (${w.state()})",
                w.s.slotStore.isNostrPubkeyBlocked(relayKey(RELAY_SEED)),
            )
            // The real store's blockNostrPubkey forgets the held ZBOOT itself (findPeerByHeldBootNostrPubkey, forgetHeldBoots).
            assertTrue("fixture: the block left the stored Accept slot (${w.state()})", w.s.slotStore.getAcceptWaitingBoot(peer) == null)
            assertTrue("fixture: the block dropped the hold (${w.state()})", w.f.prefs.awaitingAccept[peer] == w.contactKey)
            w.accept()
            assertTrue(
                "a ZBOOT naming a relay key the user blocked (declined Open request; stored slot forgotten by blockNostrPubkey) " +
                    "bound that relay key at Accept from the process-wide Accept-slot copy: ${w.state()}",
                w.s.maps.nostr[peer] == null,
            )
            assertTrue(
                "a ZBOOT naming a relay key the user blocked moved the chat to Tunnel at Accept: ${w.state()}",
                w.s.maps.modes[peer] != ConversationMode.TUNNEL,
            )
        }

    @Test
    fun `ZC-2895 a hold moved to another key and back does not hand on the old copy the stored slot no longer holds`() =
        runBlocking {
            val (w, _) = relayHeld()
            val other = E2EEncryption.generateKeyPair()
            // The hold names another key (the store drops the slot with the key) and then the first key again.
            w.store().setInboundKexAwaitingAccept(peer, other.publicKey)
            assertTrue("fixture: the hold did not move to the other key (${w.state()})", w.f.prefs.awaitingAccept[peer] == other.publicKey)
            w.store().setInboundKexAwaitingAccept(peer, w.contactKey)
            assertTrue(
                "fixture: the hold of another key left the stored Accept slot (${w.state()})",
                w.s.slotStore.getAcceptWaitingBoot(peer) == null,
            )
            w.accept()
            assertTrue(
                "a ZBOOT the stored Accept slot dropped when the hold moved to another key was handed on at Accept after the hold " +
                    "came back to the first key, and bound its relay key: ${w.state()}",
                w.s.maps.nostr[peer] == null,
            )
            assertTrue(
                "a ZBOOT the stored slot dropped (hold moved away and back) moved the chat to Tunnel at Accept: ${w.state()}",
                w.s.maps.modes[peer] != ConversationMode.TUNNEL,
            )
        }

    @Test
    fun `ZC-2895 a hold moved to another key and back still hands on a ZBOOT the stored slot holds again`() =
        runBlocking {
            val (w, boot) = relayHeld()
            val other = E2EEncryption.generateKeyPair()
            w.store().setInboundKexAwaitingAccept(peer, other.publicKey)
            w.store().setInboundKexAwaitingAccept(peer, w.contactKey)
            // The contact's ZBOOT comes over the relays again and is held again for the first key.
            assertTrue(
                "fixture: the re-sent relay ZBOOT was adopted while its key waits for Accept (${w.state()})",
                w.f.relayBoot(boot) == null,
            )
            assertTrue(
                "fixture: the re-sent relay ZBOOT is not held in the stored slot (${w.state()})",
                w.s.slotStore.getAcceptWaitingBoot(peer) != null,
            )
            w.accept()
            assertTrue(
                "Accept did not hand on the ZBOOT the stored Accept slot holds (ZC-2876 hand-on lost): ${w.state()}",
                w.s.maps.nostr[peer] == relayKey(RELAY_SEED),
            )
        }
}
