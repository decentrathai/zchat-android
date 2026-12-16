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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ZC-1274 (SPEC draft 3 section 2.3, test 10; W-196): the responder hides a one-transaction first contact before tapping
 * Accept. Delete message (ChatViewModel.hideMessage), Delete chat (hideChat) and the disappearing-messages timer (the
 * tombstones of the render pass) all reach the history pass as one thing, the transaction's id in `hiddenMsgIds`, so one
 * hidden set models all three here.
 *
 * Today the hidden-row skip (ChatViewModel `// Skip hidden messages`, before the split) reads nothing of a transaction mined
 * after the upgrade height: the contact's key exchange never becomes a request and its relay identity is never seen, so the
 * Tunnel never finishes on this phone. Must hold: the KEX unit is still read (the request waits for Accept), Accept pays one
 * answer, the ZBOOT unit is adopted on the next pass after Accept, and while the key waited it wrote no held slot (not the
 * Accept-waiting slot, not the claim slot, not the legacy slot), so Delete chat's forgetHeldBoots stays final. The message
 * itself never reappears.
 *
 * Limit: the "no held slot" lines watch the store calls; whether a visible bundle's ZBOOT reaches the Accept-waiting slot in
 * this harness was not traced (see DeletedRequestsBundledIdentityHoldsNoRelayLineTest).
 *
 * Real pass (convertToConversations) over [HandshakePassFixture]; the bundle is built from today's builders
 * ([BundleMemos]). Every address, key and id is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ResponderWhoHidesTheBundleBeforeAcceptPaysOnceTest {
    private val sendScopes = SendHarnessScopes()
    private val scheduler = TestCoroutineScheduler()
    private val peer = SyntheticUnifiedAddress.mainnet(seed = 127410)

    private companion object {
        const val CONV = "ZFC10C01"
        const val RELAY_SEED = 110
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

    @Test
    fun `a bundle hidden before Accept is still asked, Accept pays once, and its identity is adopted with no held slot`() =
        runBlocking {
            for ((name, order) in listOf("mkb" to listOf(0, 1, 2), "kbm" to listOf(1, 2, 0), "bmk" to listOf(2, 0, 1))) {
                AutoSpendVm.resetProcessState()
                AutoSpendVm.setHistoryRead(true)
                hiddenBeforeAccept("hidden-$name", order)
            }
        }

    @Test
    fun `control - the same bundle, not hidden, is asked, paid once on Accept and adopted`() =
        runBlocking {
            val f = HandshakePassFixture(scheduler, peer)
            val s = BundleStores(f).also { it.install() }
            f.open()
            val contact = E2EEncryption.generateKeyPair()
            f.prefs.askedKey[peer] = contact.publicKey
            f.received("visible", "unused placeholder", minedAt = NEW + 10)
            f.bundleMemos(mapOf("visible" to BundleMemos.of(CONV, peer, contact, relayKey(RELAY_SEED))))
            f.pass()
            assertEquals(contact.publicKey, f.prefs.awaitingAccept[peer])
            f.vm.acceptInboundKexRequest(peer)
            f.idle()
            f.pass()
            assertEquals(1, f.seam.proposalRequests.get())
            assertEquals(relayKey(RELAY_SEED), s.maps.nostr[peer])
        }

    private suspend fun hiddenBeforeAccept(
        label: String,
        order: List<Int>,
    ) {
        val f = HandshakePassFixture(scheduler, peer)
        val s = BundleStores(f).also { it.install() }
        f.open()
        val contact = E2EEncryption.generateKeyPair()
        // As RelayKeyOfAZbootWaitingForAcceptIsRememberedTest's fixture: the key counts as asked, so a ZBOOT read while it
        // waits reaches the Accept-waiting slot (and the "no held slot" lines below can fail).
        f.prefs.askedKey[peer] = contact.publicKey
        val memos = BundleMemos.of(CONV, peer, contact, relayKey(RELAY_SEED))
        f.received(label, "unused placeholder", minedAt = NEW + 10)
        f.bundleMemos(mapOf(label to order.map { memos[it] }))
        f.hidden += label
        f.pass()

        assertEquals(
            "$label: a first contact hidden before Accept never became a request (its key exchange was not read)",
            contact.publicKey,
            f.prefs.awaitingAccept[peer],
        )
        assertEquals("$label: something was paid before Accept", 0, f.seam.proposalRequests.get())

        f.vm.acceptInboundKexRequest(peer)
        f.idle()
        f.pass()
        assertEquals("$label: Accept did not pay exactly one answer", 1, f.seam.proposalRequests.get())
        assertEquals("$label: the hidden bundle's relay identity was not adopted after Accept", relayKey(RELAY_SEED), s.maps.nostr[peer])
        assertTrue("$label: the hidden ZBOOT wrote the Accept-waiting slot", s.called("holdAcceptWaitingBoot").isEmpty())
        assertTrue("$label: the hidden ZBOOT wrote the claim slot", s.called("holdClaimedBoot").isEmpty())
        assertTrue("$label: the hidden ZBOOT wrote the legacy slot", s.called("holdLegacyBoot").isEmpty())

        f.pass()
        assertEquals("$label: a later pass paid again", 1, f.seam.proposalRequests.get())
        val texts = f.listedTexts()
        assertTrue("$label: the hidden message reappeared among $texts", texts.none { it == BundleMemos.TEXT })
        assertTrue("$label: a raw memo is on screen", texts.none { "ZMSG|" in it || "ZBOOT|" in it })
    }
}
