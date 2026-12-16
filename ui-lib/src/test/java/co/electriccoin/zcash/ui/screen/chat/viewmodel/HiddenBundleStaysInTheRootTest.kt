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
import org.junit.Before
import org.junit.Test

/**
 * ZC-1274 (SPEC draft 3 sections 1 "Root" and 2.3, test 11; W-196): both phones derive the ratchet root from the same sets
 * of mined KEX and KEXACK txids (ChatViewModel, "B1/B2: REPLACE the stored convergent txid sets"). In a one-transaction first
 * contact the KEX's txid is the message's. When the responder hides that message, its pass reads nothing of the
 * transaction; the stored set survives only because an empty scan replaces nothing. The next key exchange (a Reset of the
 * starter) then replaces it with a set that lacks the bundle, and the two roots differ: the chat stops decrypting both ways.
 *
 * Two [HandshakePassFixture]s, one per phone. In the harness every phone is [SELF] and the other one is `peer`, so each
 * memo's sender address is the one that phone sees; the txids (from the labels) and the conversation id are the same on both.
 * Must hold: after hide and Reset, both phones' KEX and KEXACK sets are equal. Everything is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HiddenBundleStaysInTheRootTest {
    private val sendScopes = SendHarnessScopes()
    private val scheduler = TestCoroutineScheduler()
    private val peer = SyntheticUnifiedAddress.mainnet(seed = 127411)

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

    private class Phones(
        val starter: HandshakePassFixture,
        val starterStores: BundleStores,
        val responder: HandshakePassFixture,
        val responderStores: BundleStores,
        val own: String,
        val starterKeys: E2EKeyPair,
    )

    /** A bundle from the starter, accepted and answered by the responder, read by both phones. */
    private suspend fun connected(): Phones {
        val starter = HandshakePassFixture(scheduler, peer)
        val starterStores = BundleStores(starter).also { it.install() }
        val (own, _) = starter.ids.store.getOrCreateConversationIdForMessage(peer)
        starter.open()
        val starterKeys = E2EEncryption.generateKeyPair()
        starter.prefs.ourKeyStore[peer] = starterKeys.publicKey to starterKeys.privateKey
        starter.sent("bundle", "unused placeholder", peer, minedAt = NEW + 5)
        starter.bundleMemos(mapOf("bundle" to BundleMemos.of(own, SELF, starterKeys, relayKey(111))))

        val responder = HandshakePassFixture(scheduler, peer)
        val responderStores = BundleStores(responder).also { it.install() }
        responder.open()
        responder.received("bundle", "unused placeholder", minedAt = NEW + 5)
        responder.bundleMemos(mapOf("bundle" to BundleMemos.of(own, peer, starterKeys, relayKey(111))))
        responder.pass()
        assertEquals("fixture: the responder holds no request", starterKeys.publicKey, responder.prefs.awaitingAccept[peer])
        responder.vm.acceptInboundKexRequest(peer)
        responder.idle()
        val responderKeys =
            responder.prefs.ourKeyStore[peer]?.let { E2EKeyPair(it.first, it.second) }
                ?: E2EEncryption.generateKeyPair().also { responder.prefs.ourKeyStore[peer] = it.publicKey to it.privateKey }
        responder.sent("answer", BundleMemos.answer(own, SELF, responderKeys), peer, minedAt = NEW + 10)
        responder.pass()

        starter.received("answer", BundleMemos.answer(own, peer, responderKeys), minedAt = NEW + 10)
        starter.pass(times = 3)
        assertEquals("fixture: the starter did not take the answer", responderKeys.publicKey, starter.prefs.e2ePeerKey[peer])
        return Phones(starter, starterStores, responder, responderStores, own, starterKeys)
    }

    private fun assertSameRoot(
        phones: Phones,
        what: String,
    ) {
        assertEquals("$what: the two phones' KEX sets differ", phones.starterStores.kexSets[peer], phones.responderStores.kexSets[peer])
        assertEquals("$what: the two phones' KEXACK sets differ", phones.starterStores.ackSets[peer], phones.responderStores.ackSets[peer])
    }

    @Test
    fun `control - with nothing hidden, a Reset leaves both roots equal`() =
        runBlocking {
            val phones = connected()
            assertSameRoot(phones, "connected")
            reset(phones)
            assertSameRoot(phones, "after the Reset")
        }

    @Test
    fun `a responder who hides the bundle keeps it in the root through the starter's Reset`() =
        runBlocking {
            val phones = connected()
            assertSameRoot(phones, "fixture: connected")
            phones.responder.hidden += "bundle"
            phones.responder.pass()
            reset(phones)
            assertSameRoot(phones, "hidden, then a Reset")
        }

    @Test
    fun `a starter who hides its own bundle keeps it in the root through its own Reset`() =
        runBlocking {
            val phones = connected()
            phones.starter.hidden += "bundle"
            phones.starter.pass()
            reset(phones)
            assertSameRoot(phones, "own bundle hidden, then a Reset")
        }

    /** The starter's Reset: a new key exchange under the same id, mined, read by both phones. */
    private suspend fun reset(phones: Phones) {
        val fresh = E2EEncryption.generateKeyPair()
        phones.starter.prefs.ourKeyStore[peer] = fresh.publicKey to fresh.privateKey
        phones.starter.sent("reset", BundleMemos.kex(phones.own, SELF, fresh), peer, minedAt = NEW + 30)
        phones.responder.received("reset", BundleMemos.kex(phones.own, peer, fresh), minedAt = NEW + 30)
        phones.starter.pass()
        phones.responder.pass()
    }
}
