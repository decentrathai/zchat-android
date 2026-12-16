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
 * ZC-1274 (SPEC draft 3 section 0 OD-6 "I cannot promise it heals", test 12 part 2; W-196; compat-2124 rule 3): a 2.13.0
 * phone hid a one-transaction first contact (OD-6 gap, pinned by A2130ContactWhoHidesTheBundleDriftsTest) and then updates
 * to a reader that reads hidden handshake units. Stored state is what 2.13.0 left; the first pass after the update is HEAD's
 * real pass over [HandshakePassFixture]. Records whether it heals:
 * - hidden before Accept on 2.13.0 (no request was ever made): after the update the request appears, Accept pays once and
 *   the relay identity is adopted;
 * - accepted on 2.13.0, hidden, then the starter's Reset: the stored KEX set lacks the bundle (the drift); after the update
 *   it holds the bundle again, as the starter's does.
 * RED at 1bde12231 (the hidden bundle is still not read). Not covered here: whether messages sent while the roots differed
 * open after the heal (it needs the ratchet vectors of RatchetStateFrom2124DecryptsOnceTest; left to the implementer as a
 * register item). Everything is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class UpgradedFrom2130WithAHiddenBundleTest {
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

    private val peer = SyntheticUnifiedAddress.mainnet(seed = 127422)

    @Test
    fun `hidden before Accept on 2_13_0, the request appears after the update and connects`() =
        runBlocking {
            val f = HandshakePassFixture(scheduler, peer)
            val s = BundleStores(f).also { it.install() }
            f.open()
            val contact = E2EEncryption.generateKeyPair()
            f.received("bundle", "unused placeholder", minedAt = NEW + 10)
            f.bundleMemos(mapOf("bundle" to BundleMemos.of("ZFC12C02", peer, contact, relayKey(122))))
            f.hidden += "bundle"
            f.pass()
            assertEquals("after the update the hidden request never appeared", contact.publicKey, f.prefs.awaitingAccept[peer])
            f.vm.acceptInboundKexRequest(peer)
            f.idle()
            f.pass()
            assertEquals("after the update Accept did not pay exactly once", 1, f.seam.proposalRequests.get())
            assertEquals("after the update the relay identity was not adopted", relayKey(122), s.maps.nostr[peer])
        }

    @Test
    fun `accepted, hidden and reset on 2_13_0, the KEX set holds the bundle again after the update`() =
        runBlocking {
            val f = HandshakePassFixture(scheduler, peer)
            val s = BundleStores(f).also { it.install() }
            f.open()
            val own = "ZFC12C03"
            val starter = E2EEncryption.generateKeyPair()
            f.received("bundle", "unused placeholder", minedAt = NEW + 5)
            f.bundleMemos(mapOf("bundle" to BundleMemos.of(own, peer, starter, relayKey(123))))
            f.received("reset", BundleMemos.kex(own, peer, E2EEncryption.generateKeyPair()), minedAt = NEW + 30)
            f.hidden += "bundle"
            // What 2.13.0 stored after the Reset (the drift).
            s.kexSets[peer] = setOf(f.txid("reset"))
            f.pass()
            assertEquals(
                "after the update the drifted KEX set did not heal",
                setOf(f.txid("bundle"), f.txid("reset")),
                s.kexSets[peer],
            )
        }
}
