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
 * ZC-1274 (SPEC draft 3 section 2.3 "and for our own sends", test 18; W-196): this phone reads back its own one-transaction
 * first contact. Its message row shows once (no raw memo), its KEX unit's txid is in the root's KEX set as the contact's
 * phone folds it, and its conversation id still names the contact. Also after a restore: a fresh store (no conversation id
 * of ours, no own keys) reading the same history. Real pass over [HandshakePassFixture]; the bundle from today's builders.
 * Everything is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OwnOneTransactionFirstContactReadBackTest {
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

    private val peer = SyntheticUnifiedAddress.mainnet(seed = 127418)
    private val ownId = "ZFC18OWN"

    private suspend fun readBack(restored: Boolean) {
        val f = HandshakePassFixture(scheduler, peer)
        val s = BundleStores(f).also { it.install() }
        if (!restored) f.ids.store.setConversationMapping(ownId, peer)
        f.open()
        val ours = E2EEncryption.generateKeyPair()
        if (!restored) f.prefs.ourKeyStore[peer] = ours.publicKey to ours.privateKey
        f.sent("bundle", "unused placeholder", peer, minedAt = NEW + 5)
        f.bundleMemos(mapOf("bundle" to BundleMemos.of(ownId, SELF, ours, relayKey(180))))
        f.pass()
        val texts = f.listedTexts()
        assertEquals("our own message row, once, among $texts", 1, texts.count { it == BundleMemos.TEXT })
        assertTrue("a raw memo is on screen among $texts", texts.none { "ZMSG|" in it || "ZBOOT|" in it })
        assertEquals("our conversation id no longer names the contact", peer, f.ids.store.getPeerByConversationId(ownId))
        val kex = s.kexSets[peer].orEmpty()
        assertTrue("our bundle's txid is not in our root's KEX set $kex", kex.contains(f.txid("bundle")))
    }

    @Test
    fun `our own bundle reads back as one row and one key exchange`() = runBlocking { readBack(restored = false) }

    @Test
    fun `our own bundle reads back the same after a restore`() = runBlocking { readBack(restored = true) }
}
