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
 * ZC-1274 (SPEC draft 3 sections 2.1 and 3 "absent means today's behaviour", test 8; W-196; compat-2124 rule 3): what a
 * 2.13.0 starter put on the chain the classic way (New Chat Tunnel: the message, then the KEX, then the ZBOOT, three
 * transactions) still finishes the old way on a reader that knows bundles: the request, one paid answer on Accept, the
 * adopted relay identity and one row; and a 2.13.0 New Chat Shielded first message alone stays a message with no request.
 * GUARD (compat pin): green at 1bde12231. The stored half of this test (2.13.0 pending rows, QuotedChatSetup and ZBOOT
 * allowance legs read with no `firstContactBundle` field) needs the sender's new fields and is written with the sender set.
 * Everything is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RowsAndLegsWrittenBy2130FinishTheOldWayTest {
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

    private val peer = SyntheticUnifiedAddress.mainnet(seed = 127408)

    @Test
    fun `a classic three-transaction first contact from 2_13_0 finishes the old way`() =
        runBlocking {
            val contact = E2EEncryption.generateKeyPair()
            val (m, k, b) = BundleMemos.of("ZFC08C01", peer, contact, relayKey(80))
            responderConnects("classic", linkedMapOf("m" to listOf(m), "k" to listOf(k), "b" to listOf(b)), contact.publicKey, relayKey(80))
            Unit
        }

    @Test
    fun `a Shielded first message alone stays a message with no request`() =
        runBlocking {
            val f = HandshakePassFixture(scheduler, peer)
            BundleStores(f).install()
            f.open()
            f.received("alone", BundleMemos.message("ZFC08C02", peer), minedAt = NEW + 10)
            f.pass()
            assertNull("a message alone made a request", f.prefs.awaitingAccept[peer])
            assertEquals(0, f.seam.proposalRequests.get())
            assertTrue(f.listedTexts().count { it == BundleMemos.TEXT } == 1)
        }
}
