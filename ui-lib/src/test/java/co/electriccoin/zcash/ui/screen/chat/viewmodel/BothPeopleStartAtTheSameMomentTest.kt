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
 * ZC-1274 (SPEC draft 3 sections 2.3 and 5 "Both start at once", test 17; W-196): both people send a one-transaction first
 * contact at the same moment, each under their own conversation id. Each phone reads its own bundle and the other's: it
 * holds the other's request (nothing is paid before Accept) and Accept pays one answer (SPEC section 5); both message rows
 * show once. Adoption of the other's relay identity is not asserted: at 1bde12231 it does not happen after a visible crossed
 * start either (reported to the orchestrator as a separate finding; SPEC 5 does not promise it). The same must hold when this phone hid the other's bundle before Accept
 * (the hidden-row case of SPEC 2.3): RED at 1bde12231, where nothing of it is read. Real pass over [HandshakePassFixture].
 * Everything is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BothPeopleStartAtTheSameMomentTest {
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

    private val peer = SyntheticUnifiedAddress.mainnet(seed = 127417)

    @Test
    fun `control - a crossed start is held for Accept and paid once`() = runBlocking { crossed(hideTheirs = false) }

    @Test
    fun `a crossed start whose other bundle this phone hid before Accept is still held and paid once`() =
        runBlocking { crossed(hideTheirs = true) }

    private suspend fun crossed(hideTheirs: Boolean) {
        val f = HandshakePassFixture(scheduler, peer)
        val s = BundleStores(f).also { it.install() }
        val (own, _) = f.ids.store.getOrCreateConversationIdForMessage(peer)
        f.open()
        val ours = E2EEncryption.generateKeyPair()
        f.prefs.ourKeyStore[peer] = ours.publicKey to ours.privateKey
        val contact = E2EEncryption.generateKeyPair()
        f.sent("ours", "unused placeholder", peer, minedAt = NEW + 5)
        f.received("theirs", "unused placeholder", minedAt = NEW + 6)
        f.bundleMemos(
            mapOf(
                "ours" to BundleMemos.of(own, SELF, ours, relayKey(170), text = "ours"),
                "theirs" to BundleMemos.of("ZFC17THR", peer, contact, relayKey(171), text = "theirs"),
            ),
        )
        if (hideTheirs) f.hidden += "theirs"
        f.pass()
        assertEquals("the other's request is not held for Accept", contact.publicKey, f.prefs.awaitingAccept[peer])
        assertEquals("something was paid before Accept", 0, f.seam.proposalRequests.get())

        f.vm.acceptInboundKexRequest(peer)
        f.idle()
        f.pass()
        assertEquals("Accept did not pay exactly one answer", 1, f.seam.proposalRequests.get())
        val texts = f.listedTexts()
        assertEquals("our own row, once, among $texts", 1, texts.count { it == "ours" })
        assertEquals("their row among $texts", if (hideTheirs) 0 else 1, texts.count { it == "theirs" })
    }
}
