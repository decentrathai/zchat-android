package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.model.ZMSGProtocol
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
 * ZC-1274 (SPEC draft 3 section 3 "Reading a bundle", 2.13.0 row; test 4; W-196; compat-2124 rule 1): a ZChat 2.13.0 phone
 * reads a one-transaction first contact by kind on its normal path. The split is [Frozen2130Bundle.splitMemosByKind] (copied from
 * v2.13.0, lines in its KDoc) and must give the units HEAD's split gives, in every output order; then the real pass (whose
 * reader files have no diff from v2.13.0) turns them into a request, one paid answer on Accept, an adopted relay identity
 * and one message row. GUARD (compat pin): green at 1bde12231; it holds the reader fix to what 2.13.0 already does with a
 * visible bundle. Everything is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OneTransactionFirstContactReadBy2130Test {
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

    private val peer = SyntheticUnifiedAddress.mainnet(seed = 127404)

    @Test
    fun `2_13_0 splits a bundle into the units HEAD reads, in every order`() {
        val contact = E2EEncryption.generateKeyPair()
        for (order in BundleMemos.orders(BundleMemos.of("ZFC04C01", peer, contact, relayKey(40)))) {
            assertEquals("2.13.0 splits $order otherwise", ZMSGProtocol.splitMemosByKind(order), Frozen2130Bundle.splitMemosByKind(order))
            assertEquals("2.13.0 does not read three units", 3, Frozen2130Bundle.splitMemosByKind(order).size)
        }
    }

    @Test
    fun `the real pass connects a visible bundle in every order`() =
        runBlocking {
            BundleMemos.orders(listOf(0, 1, 2)).forEachIndexed { i, order ->
                fresh()
                // A fresh key per order: one key's request is asked once per process.
                val contact = E2EEncryption.generateKeyPair()
                val memos = BundleMemos.of("ZFC04C01", peer, contact, relayKey(41))
                responderConnects("order-$i", mapOf("bundle-$i" to order.map { memos[it] }), contact.publicKey, relayKey(41))
            }
        }
}
