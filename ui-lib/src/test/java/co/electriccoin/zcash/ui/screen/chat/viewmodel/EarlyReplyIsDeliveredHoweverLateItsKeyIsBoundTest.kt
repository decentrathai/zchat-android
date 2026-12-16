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
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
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
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * ZC-2734, ZC-2735, ZC-2736 (round 2 of ZC-2728, 2.13.1). The fix for ZC-2728 remembers, in memory, the relay keys of DMs
 * that came before anything named them (at most 512 keys, for 30 minutes) and asks one redelivery on the watchdog tick once
 * such a key is bound. What the owner meets:
 *  - ZC-2734: the contact's early reply is lost when the answer binding its key comes more than 30 minutes later (a slow
 *    block, a phone that was off), or when more than 512 other unknown keys wrote meanwhile (spam).
 *  - ZC-2735: with no chat screen open the reply raises no notification after the key is bound: the watchdog defers the
 *    redelivery until a chat screen subscribes, so the user is never told it arrived.
 *  - ZC-2736: how a remembered early DM holds the relay `since` line (held at or below its wrap; let go after the memory
 *    time, once the key is bound and the copy handled, and for a key never bound); a blocked key's DM holds nothing.
 *
 * Must hold: once the key is bound the early reply reaches the notifier and the chat, exactly once, however late the
 * binding and however many strangers wrote. Guards: a DM from a key never bound is never shown, never notified and pays
 * nothing. No wire or stored format changes (compat-2124); nothing is paid (money-path).
 *
 * Harness as in ReplyBeforeItsRelayKeyIsBoundIsDeliveredTest: the real pass over [HandshakePassFixture] with [BundleStores]
 * and the real process-wide bridge; the relays as the pool behaves (every DM sent stays as a relay copy; a watchdog tick
 * replays all copies through [NostrChatBridge.dispatch] only when [NostrChatBridge.consumePendingRedelivery] says so). The
 * passage of time is the `nowSec` the relay line passes to [NostrChatBridge.lowestUnhandledWrapSec], as RelaySinceLine does
 * on each tick. Everything is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EarlyReplyIsDeliveredHoweverLateItsKeyIsBoundTest {
    private val sendScopes = SendHarnessScopes()
    private val scheduler = TestCoroutineScheduler()
    private val peer = SyntheticUnifiedAddress.mainnet(seed = 127434)
    private val delivered: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())
    private val notified: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val seen: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val relayCopies: MutableList<NostrInboxManager.InboundDm> = Collections.synchronizedList(mutableListOf())
    private val collector = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private var reader: Job? = null
    private val run = serial.incrementAndGet()
    private val now = System.currentTimeMillis() / 1000

    /** A relay wrap one hour old (NIP-59 back-dates wraps; well inside every window). */
    private val wrap = now - 3_600

    private companion object {
        val serial = AtomicInteger(0)
        const val FAR_FUTURE_SEC = 10L * 365 * 24 * 3_600
        const val MINUTE = 60L

        /** The bridge's memory of early keys today (EARLY_TTL_SEC 30 min, EARLY_CAP 512). */
        const val MEMORY_MINUTES = 30L
        const val MEMORY_KEYS = 512

        /** A contact's answer mined 35 minutes after the reply (beyond the memory time). */
        const val LATE_MINUTES = 35L

        /** Unknown keys that write between the reply and the binding (beyond the memory's key count). */
        const val STRANGERS = 600
    }

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher(scheduler))
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        NostrChatBridge.unregisterPublisher()
        NostrChatBridge.registerChatNotifier { notified += it.eventId }
        openReader()
        clearTheLine()
        delivered.clear()
        notified.clear()
    }

    @After
    fun tearDown() {
        if (reader == null) openReader()
        clearTheLine()
        NostrChatBridge.unregisterChatNotifier()
        collector.cancel()
        NostrChatBridge.unregisterPublisher()
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
    }

    /** A chat screen's reader (as ChatViewModel.observeNostrInbound): it shows the message and marks it seen. */
    private fun openReader() {
        reader =
            collector.launch {
                NostrChatBridge.inboundReader.collect {
                    delivered += it.eventId to it.peerAddress
                    seen += it.eventId
                }
            }
    }

    /** Every chat screen closed: the bridge has no reader. */
    private fun closeReader() {
        reader?.cancel()
        reader = null
        assertTrue("fixture: a chat reader is still subscribed", eventually { readerCount() == 0 })
    }

    private fun readerCount(): Int {
        val field = NostrChatBridge::class.java.getDeclaredField("_inbound").apply { isAccessible = true }
        return (field.get(NostrChatBridge) as MutableSharedFlow<*>).subscriptionCount.value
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

    /** What the bridge reads: the held slot from the real store, the bound keys from the relay maps, the reader's seen list. */
    private fun bridgeStore(s: BundleStores): ZchatPreferences =
        Proxy.newProxyInstance(ZchatPreferences::class.java.classLoader, arrayOf(ZchatPreferences::class.java)) { p, method, args ->
            when (method.name) {
                "findPeerByHeldBootNostrPubkey" -> s.slotStore.findPeerByHeldBootNostrPubkey(args!![0] as String)
                "findPeerByNostrPubkey" ->
                    s.maps.nostr.entries
                        .firstOrNull { it.value.equals(args!![0] as String, ignoreCase = true) }
                        ?.key
                "hasSeenNostrEvent" -> (args!![0] as String) in seen
                "markNostrEventSeen" -> seen.add(args!![0] as String).let { Unit }
                "toString" -> "EarlyReplyLateBindStore"
                "hashCode" -> System.identityHashCode(p)
                "equals" -> p === args!![0]
                else -> emptyValue(method.returnType)
            }
        } as ZchatPreferences

    /** A bare store for the relay-line cases: [boundKeys] map to [peer], [blockedKeys] are blocked, nothing else is known. */
    private class LineStore(
        val peer: String,
        val seen: Set<String>,
    ) {
        val boundKeys: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val blockedKeys: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val proxy: ZchatPreferences =
            Proxy.newProxyInstance(ZchatPreferences::class.java.classLoader, arrayOf(ZchatPreferences::class.java)) { p, method, args ->
                when (method.name) {
                    "findPeerByNostrPubkey" -> if ((args!![0] as String) in boundKeys) peer else null
                    "isNostrPubkeyBlocked" -> (args!![0] as String) in blockedKeys
                    "hasSeenNostrEvent" -> (args!![0] as String) in seen
                    "toString" -> "EarlyReplyLineStore"
                    "hashCode" -> System.identityHashCode(p)
                    "equals" -> p === args!![0]
                    else -> emptyValue(method.returnType)
                }
            } as ZchatPreferences
    }

    private fun dm(
        from: String,
        id: String,
        content: String = "synthetic reply right after Accept",
    ) = NostrInboxManager.InboundDm(
        senderPubkeyHex = from,
        content = content,
        createdAtSec = now,
        eventId = "zc2734-$run-$id",
        rumorId = "r-zc2734-$run-$id",
        wrapCreatedAtSec = wrap,
    )

    /** A DM over the relays: it reaches the bridge once, and stays on the relays as a copy a redelivery replays. */
    private fun send(
        m: NostrInboxManager.InboundDm,
        store: ZchatPreferences,
    ) {
        relayCopies += m
        NostrChatBridge.dispatch(m, store)
    }

    /** Watchdog ticks at [atSec]: the line checks, then a dedup-clearing replay of every relay copy if one is asked. */
    private fun ticks(
        store: ZchatPreferences,
        times: Int = 3,
        atSec: Long = now,
    ) {
        repeat(times) {
            NostrChatBridge.isRelayBacklogSettled()
            NostrChatBridge.lowestUnhandledWrapSec(atSec)
            if (NostrChatBridge.consumePendingRedelivery()) {
                synchronized(relayCopies) { relayCopies.toList() }.forEach { NostrChatBridge.dispatch(it, store) }
            }
            Thread.sleep(20)
        }
    }

    private fun deliveries(m: NostrInboxManager.InboundDm): List<String> =
        synchronized(delivered) { delivered.filter { it.first == m.eventId }.map { it.second } }

    private fun notifications(m: NostrInboxManager.InboundDm): Int = synchronized(notified) { notified.count { it == m.eventId } }

    private class Started(
        val f: HandshakePassFixture,
        val s: BundleStores,
        val own: String,
        val store: ZchatPreferences,
    )

    private suspend fun started(): Started {
        val f = HandshakePassFixture(scheduler, peer)
        val s = BundleStores(f).also { it.install() }
        val (own, _) = f.ids.store.getOrCreateConversationIdForMessage(peer)
        f.open()
        val ours = E2EEncryption.generateKeyPair()
        f.prefs.ourKeyStore[peer] = ours.publicKey to ours.privateKey
        f.sent("bundle", "unused placeholder", peer, minedAt = NEW + 5)
        f.bundleMemos(mapOf("bundle" to BundleMemos.of(own, SELF, ours, relayKey(199))))
        f.pass()
        return Started(f, s, own, bridgeStore(s))
    }

    /** The relay ZBOOT naming [key], then the contact's answer binding it (SPEC 2.4 order 2, after the early reply). */
    private suspend fun bind(
        st: Started,
        key: String,
    ) {
        val contact = E2EEncryption.generateKeyPair()
        st.f.relayBoot(BundleMemos.zboot(st.own, contact, key))
        st.f.received("answer", BundleMemos.answer(st.own, peer, contact), minedAt = NEW + 10)
        st.f.pass(times = 3)
        assertEquals("fixture: the answer did not bind the relay key", key, st.s.maps.nostr[peer])
    }

    /** A later dedup clear (foreground reconnect, another redelivery) brings the relay copy again: still one delivery. */
    private fun assertDeliveredOnce(
        reply: NostrInboxManager.InboundDm,
        store: ZchatPreferences,
    ) {
        NostrChatBridge.flagRedelivery()
        ticks(store)
        NostrChatBridge.dispatch(reply, store)
        ticks(store)
        Thread.sleep(100)
        assertEquals("the early reply was shown more than once, or for another contact", listOf(peer), deliveries(reply))
    }

    // ---- ZC-2734: however late, however many strangers ----

    @Test
    fun `an early reply reaches the chat when the answer binding its key comes 35 minutes later`() =
        runBlocking {
            val st = started()
            val key = relayKey(300 + run % 20)
            val reply = dm(key, "late")
            send(reply, st.store)
            // The watchdog keeps ticking while the answer is not yet mined; the relay line reads the clock each time.
            for (minute in listOf(10L, 20L, MEMORY_MINUTES, LATE_MINUTES)) ticks(st.store, times = 1, atSec = now + minute * MINUTE)
            bind(st, key)
            ticks(st.store, atSec = now + LATE_MINUTES * MINUTE)
            assertTrue(
                "the early reply was lost: its key was bound $LATE_MINUTES minutes after it came (memory: $MEMORY_MINUTES min)",
                eventually { deliveries(reply).isNotEmpty() },
            )
            assertDeliveredOnce(reply, st.store)
        }

    @Test
    fun `an early reply reaches the chat when more than 512 other unknown keys wrote before its key was bound`() =
        runBlocking {
            val st = started()
            val key = relayKey(320 + run % 20)
            val reply = dm(key, "crowded")
            send(reply, st.store)
            val strangers =
                (0 until STRANGERS).map { i ->
                    dm("2734abcd" + "%08x".format(run) + "%048x".format(i), "stranger-$i", "synthetic words from a key nobody names")
                }
            strangers.forEach { send(it, st.store) }
            bind(st, key)
            ticks(st.store)
            assertTrue(
                "the early reply was lost: $STRANGERS other unknown keys wrote before its key was bound (memory: $MEMORY_KEYS keys)",
                eventually { deliveries(reply).isNotEmpty() },
            )
            assertDeliveredOnce(reply, st.store)
            strangers.forEach { assertEquals("a DM from a key never bound was shown", emptyList<String>(), deliveries(it)) }
        }

    // ---- ZC-2735: no chat screen open ----

    @Test
    fun `with no chat screen open an early reply is notified once its key is bound, and shown once a chat screen opens`() =
        runBlocking {
            closeReader()
            val st = started()
            val key = relayKey(340 + run % 20)
            val reply = dm(key, "unread")
            send(reply, st.store)
            bind(st, key)
            ticks(st.store)
            assertTrue(
                "with no chat screen open the early reply raised no notification after its key was bound (it waits for a screen)",
                eventually { notifications(reply) > 0 },
            )
            assertEquals("fixture: the reply was shown with no chat screen open", emptyList<String>(), deliveries(reply))
            openReader()
            ticks(st.store)
            assertTrue("the early reply never reached the chat screen that opened", eventually { deliveries(reply).isNotEmpty() })
            assertDeliveredOnce(reply, st.store)
        }

    @Test
    fun `guard - with no chat screen open a DM from a key never bound is never notified, shown or paid for`() =
        runBlocking {
            closeReader()
            val st = started()
            val paidBefore =
                st.f.seam.proposalRequests
                    .get()
            val key = relayKey(360 + run % 10)
            val stranger = relayKey(370 + run % 10)
            val strangers = (0 until 3).map { dm(stranger, "never-$it", "synthetic words from a key nobody names") }
            strangers.forEach { send(it, st.store) }
            bind(st, key)
            NostrChatBridge.flagRedelivery()
            ticks(st.store)
            openReader()
            ticks(st.store)
            Thread.sleep(100)
            strangers.forEach {
                assertEquals("a DM from a key never bound raised a notification", 0, notifications(it))
                assertEquals("a DM from a key never bound was shown", emptyList<String>(), deliveries(it))
            }
            assertEquals(
                "a DM from a key never bound led to a payment",
                paidBefore,
                st.f.seam.proposalRequests
                    .get(),
            )
        }

    // ---- ZC-2736: the relay since line ----

    private fun lineKey(tag: Int) = "2736" + "%04x".format(tag) + "%08x".format(run) + "0".repeat(48)

    @Test
    fun `control - a remembered early DM holds the relay line at or below its wrap`() {
        val line = LineStore(peer, seen)
        NostrChatBridge.dispatch(dm(lineKey(1), "line-held"), line.proxy)
        val lowest = NostrChatBridge.lowestUnhandledWrapSec(now)
        val held = lowest != null && lowest <= wrap
        assertTrue("the relay line passed an early DM whose key may still be bound (lowest=$lowest, wrap=$wrap)", held)
    }

    @Test
    fun `control - an early DM from a key never bound stops holding the relay line after the memory time`() {
        val line = LineStore(peer, seen)
        NostrChatBridge.dispatch(dm(lineKey(2), "line-never"), line.proxy)
        assertEquals("fixture: the early DM does not hold the line", wrap, NostrChatBridge.lowestUnhandledWrapSec(now))
        assertNull(
            "an early DM from a key never bound still holds the relay line after $MEMORY_MINUTES minutes",
            NostrChatBridge.lowestUnhandledWrapSec(now + (MEMORY_MINUTES + 1) * MINUTE),
        )
    }

    @Test
    fun `control - an early DM lets the relay line go once its key is bound and the redelivered copy is handled`() {
        val line = LineStore(peer, seen)
        val key = lineKey(3)
        val early = dm(key, "line-bound")
        relayCopies += early
        NostrChatBridge.dispatch(early, line.proxy)
        assertEquals("fixture: the early DM does not hold the line", wrap, NostrChatBridge.lowestUnhandledWrapSec(now))
        line.boundKeys += key
        ticks(line.proxy)
        assertTrue("fixture: the redelivered copy never reached the reader", eventually { deliveries(early).isNotEmpty() })
        assertTrue(
            "fixture: the line still waits for the redelivery",
            eventually {
                NostrChatBridge.isRelayBacklogSettled()
            },
        )
        assertNull("the relay line is still held after the early DM's copy was handled", NostrChatBridge.lowestUnhandledWrapSec(now))
    }

    @Test
    fun `a blocked key's DM does not hold the relay line at all`() {
        val line = LineStore(peer, seen)
        val key = lineKey(4)
        line.blockedKeys += key
        NostrChatBridge.dispatch(dm(key, "line-blocked"), line.proxy)
        assertNull(
            "a DM from a blocked key holds the relay line (it was remembered as an early reply)",
            NostrChatBridge.lowestUnhandledWrapSec(now),
        )
    }
}

private fun emptyValue(type: Class<*>): Any? =
    when (type) {
        java.lang.Boolean.TYPE -> false
        java.lang.Integer.TYPE -> 0
        java.lang.Long.TYPE -> 0L
        else -> null
    }
