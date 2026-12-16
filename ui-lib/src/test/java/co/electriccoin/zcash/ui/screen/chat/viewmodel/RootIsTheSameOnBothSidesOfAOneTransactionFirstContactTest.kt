package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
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
import org.junit.Before
import org.junit.Test

/**
 * ZC-1274 (SPEC draft 3 section 1 "Root" and 3, test 6; W-196; compat-2124 rule 1): the starter on HEAD and a responder on
 * 2.13.0 fold the same txids for a one-transaction first contact and its answer. The starter's sets come from HEAD's real
 * pass; the responder's from [Frozen2130Bundle.kexSetsOfPass] (v2.13.0, lines in its KDoc), in every output order. GUARD (compat
 * pin): green at 1bde12231 for visible transactions; the hidden case is test 11/12. Everything is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RootIsTheSameOnBothSidesOfAOneTransactionFirstContactTest {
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

    private val peer = SyntheticUnifiedAddress.mainnet(seed = 127406)

    @Test
    fun `a HEAD starter and a 2_13_0 responder fold the same KEX and KEXACK txids, in every order`() =
        runBlocking {
            val ours = E2EEncryption.generateKeyPair()
            val contact = E2EEncryption.generateKeyPair()
            BundleMemos.orders(listOf(0, 1, 2)).forEachIndexed { i, order ->
                fresh()
                val f = HandshakePassFixture(scheduler, peer)
                val s = BundleStores(f).also { it.install() }
                val (own, _) = f.ids.store.getOrCreateConversationIdForMessage(peer)
                f.open()
                f.prefs.ourKeyStore[peer] = ours.publicKey to ours.privateKey
                val mine = BundleMemos.of(own, SELF, ours, relayKey(60))
                f.sent("bundle-$i", "unused placeholder", peer, minedAt = NEW + 5)
                f.received("answer-$i", BundleMemos.answer(own, peer, contact), minedAt = NEW + 10)
                f.bundleMemos(mapOf("bundle-$i" to order.map { mine[it] }))
                f.pass(times = 3)

                val theirs = BundleMemos.of(own, peer, ours, relayKey(60))
                val (kex2130, ack2130) =
                    Frozen2130Bundle.kexSetsOfPass(
                        listOf(
                            FrozenTx(f.txid("bundle-$i"), isSend = false, minedHeight = NEW + 5, memos = order.map { theirs[it] }),
                            FrozenTx(
                                f.txid("answer-$i"),
                                isSend = true,
                                minedHeight = NEW + 10,
                                memos = listOf(BundleMemos.answer(own, SELF, contact)),
                            ),
                        ),
                        hidden = emptySet(),
                    )
                assertEquals("order $order: the KEX sets differ", kex2130[own], s.kexSets[peer])
                assertEquals("order $order: the KEXACK sets differ", ack2130[own], s.ackSets[peer])
            }
        }
}
