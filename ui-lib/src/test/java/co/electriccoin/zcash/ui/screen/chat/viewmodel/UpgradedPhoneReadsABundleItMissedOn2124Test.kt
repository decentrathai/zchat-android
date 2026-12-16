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
import org.junit.Before
import org.junit.Test

/**
 * ZC-1274 (SPEC draft 3 section 3, 2.12.4 row "after its update it reads by kind"; test 7; W-196; compat-2124 rules 3 and
 * 9): a phone on 2.12.4 cannot scan Ironwood, so it misses a one-transaction first contact; after its update the rescan
 * reads it. Stored data as 2.12.4 left it for a contact it never met: nothing for this contact (the key store's W-72
 * complete-history mark is taken as written; with it unwritten the relay identity was not adopted at 1bde12231, a separate
 * finding reported to the orchestrator, not part of ZC-1274). Must hold: the request, one paid answer on
 * Accept, the adopted relay identity and one message row, in every order. GUARD (compat pin): green at 1bde12231; hidden
 * rows after the update are tests 9-12. Everything is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class UpgradedPhoneReadsABundleItMissedOn2124Test {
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

    private fun fresh() {
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
    }

    /** The responder's real pass over [memos] in one received transaction: request, Accept once, relay identity adopted. */
    private suspend fun responderConnects(
        label: String,
        memos: Map<String, List<String>>,
        contactKey: String,
        relay: String,
        configure: (BundleStores) -> Unit = {},
    ): BundleStores {
        val f = HandshakePassFixture(scheduler, peer)
        val s = BundleStores(f).also { it.install() }
        configure(s)
        f.open()
        memos.keys.forEachIndexed { i, tx -> f.received(tx, "unused placeholder", minedAt = NEW + 10 + i) }
        f.bundleMemos(memos)
        f.pass()
        assertEquals("$label: no request waits for Accept", contactKey, f.prefs.awaitingAccept[peer])
        assertEquals("$label: something was paid before Accept", 0, f.seam.proposalRequests.get())
        f.vm.acceptInboundKexRequest(peer)
        f.idle()
        f.pass()
        assertEquals("$label: Accept did not pay exactly one answer", 1, f.seam.proposalRequests.get())
        assertEquals("$label: the relay identity was not adopted", relay, s.maps.nostr[peer])
        val texts = f.listedTexts()
        assertEquals("$label: the message row, once, among $texts", 1, texts.count { it == BundleMemos.TEXT })
        return s
    }

    private val peer = SyntheticUnifiedAddress.mainnet(seed = 127407)

    @Test
    fun `the first rescan after the update connects the bundle 2_12_4 never saw`() =
        runBlocking {
            BundleMemos.orders(listOf(0, 1, 2)).forEachIndexed { i, order ->
                fresh()
                val contact = E2EEncryption.generateKeyPair()
                val memos = BundleMemos.of("ZFC07C01", peer, contact, relayKey(70))
                responderConnects("order-$i", mapOf("missed-$i" to order.map { memos[it] }), contact.publicKey, relayKey(70))
            }
        }
}
