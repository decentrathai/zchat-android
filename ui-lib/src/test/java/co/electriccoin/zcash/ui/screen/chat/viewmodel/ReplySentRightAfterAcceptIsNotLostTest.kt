package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.nostr.NostrInboxManager
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ClaimMarkChat.Companion.relayKey
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakePassFixture.Companion.NEW
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakePassFixture.Companion.SELF
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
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
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * ZC-1274 (SPEC draft 3 section 2.4 "Replies", test 16; W-196): the contact taps Accept and writes at once over the relays.
 * Its reply comes from a relay key no contact holds yet. Today the bridge drops it as "not an INIT"
 * (NostrChatBridge.routeUnknownPubkeyAsRequest), because findPeerByHeldBootNostrPubkey reads only the claim, legacy and
 * Accept-waiting slots: the contact's ZBOOT that came before the answer is held nowhere.
 *
 * Must hold, order 1 (ZBOOT, then the reply): the reply is kept for the starter (ZC-1337's keepForHeldConnection, existing
 * limits) and, once the answer binds the key, one redelivery is asked (noteEndedHeldConnections). Order 2 (the reply before
 * the ZBOOT naming its key) is no longer a residual (ZC-2728): ReplyBeforeItsRelayKeyIsBoundIsDeliveredTest pins it.
 *
 * The starter's ViewModel is the real pass over [HandshakePassFixture] with [BundleStores] (the slot on a real store); the
 * bridge is the real process-wide [NostrChatBridge] reading a store that answers from those maps. A kept message is seen by
 * the relay line it holds (NostrChatBridge.lowestUnhandledWrapSec, as HeldConnectionNeverPinsTheRelayLineTest reads it); a
 * dropped one holds none. Everything is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReplySentRightAfterAcceptIsNotLostTest {
    private val sendScopes = SendHarnessScopes()
    private val scheduler = TestCoroutineScheduler()
    private val peer = SyntheticUnifiedAddress.mainnet(seed = 127416)
    private val delivered: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())
    private val collector = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val run = serial.incrementAndGet().toString()
    private val now = System.currentTimeMillis() / 1000

    private companion object {
        val serial = AtomicInteger(0)
        const val FAR_FUTURE_SEC = 10L * 365 * 24 * 3_600
    }

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher(scheduler))
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        NostrChatBridge.unregisterPublisher()
        collector.launch { NostrChatBridge.inboundReader.collect { delivered += it.eventId to it.peerAddress } }
        clearTheLine()
        delivered.clear()
    }

    @After
    fun tearDown() {
        clearTheLine()
        collector.cancel()
        NostrChatBridge.unregisterPublisher()
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
    }

    private fun eventually(check: () -> Boolean): Boolean {
        val until = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < until) {
            if (check()) return true
            Thread.sleep(5)
        }
        return check()
    }

    private fun clearTheLine() {
        eventually {
            NostrChatBridge.consumePendingRedelivery()
            NostrChatBridge.isRelayBacklogSettled()
        }
        NostrChatBridge.lowestUnhandledWrapSec(now + FAR_FUTURE_SEC)
    }

    /** What the bridge reads: the held slot from the real store, the bound keys from the relay maps. */
    private fun bridgeStore(s: BundleStores): ZchatPreferences =
        Proxy.newProxyInstance(ZchatPreferences::class.java.classLoader, arrayOf(ZchatPreferences::class.java)) { p, method, args ->
            when (method.name) {
                "findPeerByHeldBootNostrPubkey" -> s.slotStore.findPeerByHeldBootNostrPubkey(args!![0] as String)
                "findPeerByNostrPubkey" ->
                    s.maps.nostr.entries
                        .firstOrNull { it.value.equals(args!![0] as String, ignoreCase = true) }
                        ?.key
                "toString" -> "ReplyBridgeStore"
                "hashCode" -> System.identityHashCode(p)
                "equals" -> p === args!![0]
                else ->
                    when (method.returnType) {
                        java.lang.Boolean.TYPE -> false
                        java.lang.Integer.TYPE -> 0
                        java.lang.Long.TYPE -> 0L
                        else -> null
                    }
            }
        } as ZchatPreferences

    private fun reply(
        from: String,
        id: String,
    ) = NostrInboxManager.InboundDm(
        senderPubkeyHex = from,
        content = "synthetic reply right after Accept",
        createdAtSec = now,
        eventId = "zc1274-16-$run-$id",
        rumorId = "r-zc1274-16-$run-$id",
        wrapCreatedAtSec = wrap,
    )

    /** A kept message holds the relay line at its wrap; a dropped one holds nothing (ZC-1349). */
    private val wrap = now - 3_600

    @Test
    fun `a reply that comes after the contact's relay identity is kept and redelivered once the answer binds its key`() =
        runBlocking {
            val (f, s, own) = started()
            val contact = E2EEncryption.generateKeyPair()
            val key = relayKey(160 + run.toInt() % 20)
            f.relayBoot(BundleMemos.zboot(own, contact, key))
            val store = bridgeStore(s)
            val dm = reply(key, "after")
            NostrChatBridge.dispatch(dm, store)

            assertEquals(
                "the reply sent right after Accept was dropped as a stranger's (not kept for the starter)",
                wrap,
                NostrChatBridge.lowestUnhandledWrapSec(now),
            )
            f.received("answer", BundleMemos.answer(own, peer, contact), minedAt = NEW + 10)
            f.pass(times = 3)
            assertEquals("the answer did not bind the relay key", key, s.maps.nostr[peer])
            NostrChatBridge.dispatch(reply(key, "nudge"), store)
            assertTrue("no redelivery was asked once the key was bound", eventually { NostrChatBridge.consumePendingRedelivery() })
        }

    private suspend fun started(): Triple<HandshakePassFixture, BundleStores, String> {
        val f = HandshakePassFixture(scheduler, peer)
        val s = BundleStores(f).also { it.install() }
        val (own, _) = f.ids.store.getOrCreateConversationIdForMessage(peer)
        f.open()
        val ours = E2EEncryption.generateKeyPair()
        f.prefs.ourKeyStore[peer] = ours.publicKey to ours.privateKey
        f.sent("bundle", "unused placeholder", peer, minedAt = NEW + 5)
        f.bundleMemos(mapOf("bundle" to BundleMemos.of(own, SELF, ours, relayKey(199))))
        f.pass()
        return Triple(f, s, own)
    }
}
