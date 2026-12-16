package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.model.AddressCache
import co.electriccoin.zcash.ui.screen.chat.model.ZMSGConstants
import co.electriccoin.zcash.ui.screen.chat.model.ZMSGProtocol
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
 * ZC-1274 (SPEC draft 3 section 2.3, test 13; W-196): for a hidden transaction mined after the upgrade height the pass splits
 * the memos, gives the KEX, KEXACK and ZBOOT units to their handlers, and drops the message unit right after the split,
 * before `checkForRemoteKill` and the status and reaction handlers. `AnswerNobodyAskedForChangesNothingTest` must pass
 * unchanged beside this one.
 *
 * Each case is a hidden transaction of one non-handshake memo (a remote-kill signal, a status, a reaction) beside a key
 * exchange. Today nothing of it is read, so the key exchange never becomes a request (the RED line of each case); the
 * "reached no handler" lines hold today and guard the fix. The controls show each handler is observable: the same
 * transaction, visible, reaches it. Group messages have no seam in [HandshakePassFixture] and are not covered here.
 *
 * Remote kill is armed in the store with a floor below the transaction and an amount that matches, and `verifyRemoteKillPhrase`
 * answers false (nothing is ever wiped); the handler is reached when it is asked. Everything is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HiddenBundleMessageUnitReachesNoHandlerTest {
    private val sendScopes = SendHarnessScopes()
    private val scheduler = TestCoroutineScheduler()
    private val peer = SyntheticUnifiedAddress.mainnet(seed = 127413)

    private companion object {
        const val CONV = "ZFC13C01"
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

    private val kill = "${ZMSGConstants.REMOTE_KILL_PREFIX}synthetic phrase"
    private val status get() = ZMSGProtocol.createStatusMessage("synthetic status", peer)
    private val reaction get() = ZMSGProtocol.createReaction("a".repeat(64), "+", peer)

    /** One pass over [memo] beside a key exchange; [reached] says whether its handler ran. */
    private suspend fun readOne(
        label: String,
        memo: String,
        hide: Boolean,
        reached: (BundleStores, HandshakePassFixture) -> Boolean,
    ) {
        val f = HandshakePassFixture(scheduler, peer)
        val s = BundleStores(f).also { it.install() }
        s.answers["isRemoteKillEnabled"] = { true }
        s.answers["hasRemoteKillPhrase"] = { true }
        s.answers["getRemoteKillArmedHeight"] = { 1L }
        s.answers["getRemoteKillAmount"] = { 1_000L }
        s.answers["verifyRemoteKillPhrase"] = { false }
        f.open()
        val cache = ChatViewModel::class.java.getDeclaredField("addressCache")
        cache.isAccessible = true
        (cache.get(f.vm) as AddressCache).cacheAddress(ZMSGProtocol.generateAddressHash(peer), peer)
        val contact = E2EEncryption.generateKeyPair()
        f.received(label, "unused placeholder", minedAt = NEW + 10)
        f.bundleMemos(mapOf(label to listOf(memo, BundleMemos.kex(CONV, peer, contact))))
        if (hide) f.hidden += label
        f.pass()
        if (hide) {
            assertTrue("$label: the hidden message unit reached its handler", !reached(s, f))
            assertEquals(
                "$label: the hidden transaction's key exchange was not read (no request)",
                contact.publicKey,
                f.prefs.awaitingAccept[peer],
            )
        } else {
            assertTrue("$label: fixture - the visible unit did not reach its handler, so the check sees nothing", reached(s, f))
        }
    }

    private val killReached: (BundleStores, HandshakePassFixture) -> Boolean = { s, _ -> s.called("verifyRemoteKillPhrase").isNotEmpty() }
    private val statusReached: (BundleStores, HandshakePassFixture) -> Boolean = { s, _ -> s.called("setPeerStatus").isNotEmpty() }
    private val reactionReached: (BundleStores, HandshakePassFixture) -> Boolean = { s, f ->
        s.called("clearPendingTxFirstSeen").any { it.firstOrNull() == f.txid("reaction") } ||
            s.called("getOrPutPendingTxFirstSeenMillis").any { it.firstOrNull() == f.txid("reaction") }
    }

    @Test
    fun `control - visible, the remote-kill check reads the signal`() = runBlocking { readOne("kill", kill, hide = false, killReached) }

    @Test
    fun `a hidden remote-kill memo beside a key exchange reaches no remote-kill check`() =
        runBlocking { readOne("kill", kill, hide = true, killReached) }

    @Test
    fun `control - visible, the status is stored`() = runBlocking { readOne("status", status, hide = false, statusReached) }

    @Test
    fun `a hidden status beside a key exchange is not stored`() = runBlocking { readOne("status", status, hide = true, statusReached) }

    @Test
    fun `control - visible, the reaction is collected`() = runBlocking { readOne("reaction", reaction, hide = false, reactionReached) }

    @Test
    fun `a hidden reaction beside a key exchange is not collected`() =
        runBlocking { readOne("reaction", reaction, hide = true, reactionReached) }
}
