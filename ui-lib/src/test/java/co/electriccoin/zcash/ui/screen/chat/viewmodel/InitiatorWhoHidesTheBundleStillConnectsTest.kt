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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ZC-1274 (SPEC draft 3 section 2.3, test 9; W-196): the starter hides its own one-transaction first contact before the
 * answer comes: Delete message, Delete chat, or the disappearing-messages timer. All three reach the history pass as the
 * transaction's id in `hiddenMsgIds` (ChatViewModel.hideMessage, hideChat, the render pass's tombstones); Delete chat also
 * forgets the held ZBOOTs, which is called here too.
 *
 * Today the hidden-row skip reads nothing of our own hidden send, so our key exchange in it is not collected: the answer is
 * judged against a key exchange this pass never saw, and the bundle's txid leaves the root's KEX set that the contact still
 * folds (SPEC 1, "Root"). Must hold: the answer is still taken as asked (the contact key is stored: "still asked, connects")
 * and the bundle's txid stays in our KEX set, as when it is visible (the control). The message stays hidden.
 *
 * Real pass over [HandshakePassFixture]; the bundle from today's builders ([BundleMemos]). Everything is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class InitiatorWhoHidesTheBundleStillConnectsTest {
    private val sendScopes = SendHarnessScopes()
    private val scheduler = TestCoroutineScheduler()
    private val peer = SyntheticUnifiedAddress.mainnet(seed = 127409)

    private companion object {
        const val RELAY_SEED = 109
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
    fun `control - a visible own bundle is answered, connects and stays in the root`() =
        runBlocking { startAndAnswer("visible", hide = false, deleteChat = false) }

    @Test
    fun `an own bundle hidden by Delete message or the timer before the answer still connects and stays in the root`() =
        runBlocking { startAndAnswer("hidden-message", hide = true, deleteChat = false) }

    @Test
    fun `an own bundle hidden by Delete chat before the answer still connects and stays in the root`() =
        runBlocking { startAndAnswer("hidden-chat", hide = true, deleteChat = true) }

    private suspend fun startAndAnswer(
        label: String,
        hide: Boolean,
        deleteChat: Boolean,
    ) {
        val f = HandshakePassFixture(scheduler, peer)
        val s = BundleStores(f).also { it.install() }
        val (own, _) = f.ids.store.getOrCreateConversationIdForMessage(peer)
        f.open()
        val ours = E2EEncryption.generateKeyPair()
        f.prefs.ourKeyStore[peer] = ours.publicKey to ours.privateKey
        val bundle = "$label-bundle"
        f.sent(bundle, "unused placeholder", peer, minedAt = NEW + 5)
        f.bundleMemos(mapOf(bundle to BundleMemos.of(own, SELF, ours, relayKey(RELAY_SEED))))
        if (hide) f.hidden += bundle
        if (deleteChat) s.slotStore.forgetHeldBoots(peer)
        f.pass()

        val contact = E2EEncryption.generateKeyPair()
        f.received("$label-answer", BundleMemos.answer(own, peer, contact), minedAt = NEW + 10)
        f.pass(times = 3)

        assertEquals(
            "$label: the answer to our hidden first contact was not taken (never connects)",
            contact.publicKey,
            f.prefs.e2ePeerKey[peer],
        )
        assertTrue(
            "$label: the bundle's txid left our root's KEX set ${s.kexSets[peer]} (the contact folds it)",
            s.kexSets[peer].orEmpty().contains(f.txid(bundle)),
        )
        if (hide) {
            val texts = f.listedTexts()
            assertTrue("$label: the hidden message reappeared among $texts", texts.none { it == BundleMemos.TEXT })
        }
    }
}
