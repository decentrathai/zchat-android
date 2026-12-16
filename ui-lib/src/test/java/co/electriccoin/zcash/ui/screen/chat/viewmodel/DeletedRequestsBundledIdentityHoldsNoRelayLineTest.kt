package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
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

/**
 * ZC-1274 (SPEC draft 3 section 2.3, test 14; W-196), the bundle twin of ZC-1349 (HeldConnectionNeverPinsTheRelayLineTest,
 * "a deleted contact, whose held ZBOOT is gone, frees the line at once"): a one-transaction first contact waits for Accept,
 * so its ZBOOT fills the ZC-1346 Accept-waiting slot, which names its relay key (findPeerByHeldBootNostrPubkey) and keeps
 * that key's relay messages under the relay `since` line. The user deletes the chat: the bundle is hidden and
 * forgetHeldBoots empties the slot (ChatViewModel.hideChat).
 *
 * Must hold: a hidden transaction's ZBOOT unit never writes or refreshes a held slot (SPEC 2.3), so after the delete no pass
 * makes the slot name that relay key again and the line stays free. GUARD: green at 1bde12231 (nothing of a hidden
 * transaction is read there); it stops the reader fix from re-filling the slot when it starts reading hidden units.
 * The Accept-waiting slot is the real store's here ([BundleStores.realAcceptSlot]). Limit: at 1bde12231 the visible bundle's
 * ZBOOT does not reach that slot in this harness (not traced; ZC-1346's own test drives routeIncomingBoot directly), so the
 * guard watches every held-slot write after the delete, which a fix that routes hidden ZBOOT units would make. Everything
 * is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DeletedRequestsBundledIdentityHoldsNoRelayLineTest {
    private val sendScopes = SendHarnessScopes()
    private val scheduler = TestCoroutineScheduler()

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

    private val peer = SyntheticUnifiedAddress.mainnet(seed = 127414)

    @Test
    fun `after Delete chat the hidden bundle's ZBOOT never names its relay key again`() =
        runBlocking {
            val f = HandshakePassFixture(scheduler, peer)
            val s = BundleStores(f).also { it.install() }
            s.realAcceptSlot = true
            f.open()
            val contact = E2EEncryption.generateKeyPair()
            val key = relayKey(140)
            // As RelayKeyOfAZbootWaitingForAcceptIsRememberedTest's fixture: the key counts as asked, so the visible ZBOOT
            // fills the Accept-waiting slot.
            f.prefs.askedKey[peer] = contact.publicKey
            f.received("bundle", "unused placeholder", minedAt = NEW + 10)
            f.bundleMemos(mapOf("bundle" to BundleMemos.of("ZFC14C01", peer, contact, key)))
            f.pass()
            assertEquals("fixture: the request is not waiting for Accept", contact.publicKey, f.prefs.awaitingAccept[peer])

            f.hidden += "bundle"
            s.slotStore.forgetHeldBoots(peer)
            val before = s.called("holdAcceptWaitingBoot").size
            f.pass(times = 3)

            assertNull("the deleted request's relay key holds the relay line again", s.slotStore.findPeerByHeldBootNostrPubkey(key))
            assertEquals("a hidden ZBOOT refreshed the Accept-waiting slot", before, s.called("holdAcceptWaitingBoot").size)
            assertTrue("a hidden ZBOOT wrote the claim slot", s.called("holdClaimedBoot").isEmpty())
        }
}
