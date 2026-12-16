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
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * ZC-2728 (high, 2.13.1): the contact taps Accept and writes at once over the relays (Tunnel, NIP-17). Its reply comes from
 * relay key K before anything names K: no relay ZBOOT is held for it yet and the answer (KEXACK) has not bound it. Today
 * NostrChatBridge.dispatch hands it to routeUnknownPubkeyAsRequest, which drops a non-INIT DM from an unknown key; once K is
 * bound nothing brings it back (the pool's dedup hides the relay copies until a restart). SPEC draft 3 section 2.4 called this
 * an accepted residual (ReplySentRightAfterAcceptIsNotLostTest pins the drop); the owner's decision now: it must not be lost.
 *
 * Must hold: once K is bound to the contact (relay ZBOOT then the answer, or the answer's own on-chain ZBOOT with no relay
 * ZBOOT), the early reply reaches the chat reader ([NostrChatBridge.inboundReader]) with the contact's address, without a
 * restart, exactly once. Guards: a DM from a key that is never bound is never shown and pays nothing; DMs from many unknown
 * keys are not kept without bound (oldest go first). No wire or stored format changes (compat-2124); nothing is paid
 * (money-path).
 *
 * The relays are modelled as the pool behaves: every DM sent is a relay copy; the watchdog tick
 * (NostrInboxManager.startLivenessWatchdog) calls [NostrChatBridge.consumePendingRedelivery] and, when it returns true, the
 * pool clears its dedup and replays every copy through [NostrChatBridge.dispatch] (NostrRelayPool.redeliverBacklog; within
 * a session the `since` line, at most now - 49 h, never passes these one-hour-old wraps). Otherwise a copy is never seen
 * twice. The chat reader marks an event seen once it handled it, as ChatViewModel.observeNostrInbound does. Harness as in
 * ReplySentRightAfterAcceptIsNotLostTest: the real pass over [HandshakePassFixture] with [BundleStores], and the real
 * process-wide bridge over a store that answers from those maps. Everything is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReplyBeforeItsRelayKeyIsBoundIsDeliveredTest {
    private val sendScopes = SendHarnessScopes()
    private val scheduler = TestCoroutineScheduler()
    private val peer = SyntheticUnifiedAddress.mainnet(seed = 127428)
    private val delivered: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())
    private val seen: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val relayCopies: MutableList<NostrInboxManager.InboundDm> = Collections.synchronizedList(mutableListOf())
    private val collector = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val run = serial.incrementAndGet()
    private val now = System.currentTimeMillis() / 1000

    /** A relay wrap one hour old (NIP-59 back-dates wraps; well inside every window). */
    private val wrap = now - 3_600

    private companion object {
        val serial = AtomicInteger(0)
        const val FAR_FUTURE_SEC = 10L * 365 * 24 * 3_600

        /** Four times the bridge's held-list cap (HELD_CAP 512): a flood no bounded buffer may keep in full. */
        const val FLOOD = 2_048

        /** The most flood DMs any part of the bridge may still reach after [FLOOD] arrived (the held-list cap). */
        const val KEPT_AT_MOST = 512
    }

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher(scheduler))
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        NostrChatBridge.unregisterPublisher()
        collector.launch {
            NostrChatBridge.inboundReader.collect {
                delivered += it.eventId to it.peerAddress
                seen += it.eventId
            }
        }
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
                "toString" -> "EarlyReplyBridgeStore"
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

    private fun dm(
        from: String,
        id: String,
        content: String = "synthetic reply right after Accept",
    ) = NostrInboxManager.InboundDm(
        senderPubkeyHex = from,
        content = content,
        createdAtSec = now,
        eventId = "zc2728-$run-$id",
        rumorId = "r-zc2728-$run-$id",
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

    /** Watchdog ticks (every two minutes in the app): the line checks, then a dedup-clearing replay if one is asked. */
    private fun ticks(
        store: ZchatPreferences,
        times: Int = 3,
    ) {
        repeat(times) {
            NostrChatBridge.isRelayBacklogSettled()
            NostrChatBridge.lowestUnhandledWrapSec(now)
            if (NostrChatBridge.consumePendingRedelivery()) {
                synchronized(relayCopies) { relayCopies.toList() }.forEach { NostrChatBridge.dispatch(it, store) }
            }
            Thread.sleep(20)
        }
    }

    private fun deliveries(m: NostrInboxManager.InboundDm): List<String> =
        synchronized(delivered) { delivered.filter { it.first == m.eventId }.map { it.second } }

    private class Started(
        val f: HandshakePassFixture,
        val s: BundleStores,
        val own: String,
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
        return Started(f, s, own)
    }

    /** Order 2 of SPEC 2.4: the reply, then the relay ZBOOT naming its key, then the answer binding it. */
    private suspend fun replyThenBootThenAnswer(key: String): Pair<NostrInboxManager.InboundDm, ZchatPreferences> {
        val st = started()
        val contact = E2EEncryption.generateKeyPair()
        val store = bridgeStore(st.s)
        val reply = dm(key, "early")
        send(reply, store)
        st.f.relayBoot(BundleMemos.zboot(st.own, contact, key))
        st.f.received("answer", BundleMemos.answer(st.own, peer, contact), minedAt = NEW + 10)
        st.f.pass(times = 3)
        assertEquals("fixture: the answer did not bind the relay key", key, st.s.maps.nostr[peer])
        return reply to store
    }

    @Test
    fun `control - a reply after the relay identity naming its key reaches the chat once the key is bound`() =
        runBlocking {
            val st = started()
            val contact = E2EEncryption.generateKeyPair()
            val key = relayKey(200 + run % 20)
            val store = bridgeStore(st.s)
            st.f.relayBoot(BundleMemos.zboot(st.own, contact, key))
            val reply = dm(key, "after")
            send(reply, store)
            st.f.received("answer", BundleMemos.answer(st.own, peer, contact), minedAt = NEW + 10)
            st.f.pass(times = 3)
            assertEquals("fixture: the answer did not bind the relay key", key, st.s.maps.nostr[peer])
            ticks(store)
            assertTrue("control: the kept reply never reached the chat", eventually { deliveries(reply).isNotEmpty() })
            assertEquals("control: the kept reply reached the chat for another contact or twice", listOf(peer), deliveries(reply))
        }

    @Test
    fun `a reply before the relay identity naming its key reaches the chat once the answer binds the key`() =
        runBlocking {
            val (reply, store) = replyThenBootThenAnswer(relayKey(220 + run % 20))
            ticks(store)
            assertTrue(
                "the reply that came before the relay identity naming its key was lost (dropped as a stranger's)",
                eventually { deliveries(reply).isNotEmpty() },
            )
            assertEquals("the early reply reached the chat for another contact", listOf(peer), deliveries(reply))
        }

    @Test
    fun `a reply before the answer reaches the chat when only the answer binds its key, with no relay identity`() =
        runBlocking {
            val st = started()
            val contact = E2EEncryption.generateKeyPair()
            val key = relayKey(240 + run % 20)
            val store = bridgeStore(st.s)
            val reply = dm(key, "early-onchain")
            send(reply, store)
            // The contact's answer transaction carries its relay identity: the KEXACK and a ZBOOT naming the key, no relay ZBOOT.
            val answerMemos = listOf(BundleMemos.answer(st.own, peer, contact), BundleMemos.zboot(st.own, contact, key))
            st.f.received("answer", answerMemos.first(), minedAt = NEW + 10)
            st.f.bundleMemos(mapOf("answer" to answerMemos))
            st.f.pass(times = 3)
            assertEquals("fixture: the answer did not bind the relay key", key, st.s.maps.nostr[peer])
            ticks(store)
            assertTrue(
                "the reply that came before the answer binding its key (no relay identity) was lost",
                eventually { deliveries(reply).isNotEmpty() },
            )
            assertEquals("the early reply reached the chat for another contact", listOf(peer), deliveries(reply))
        }

    @Test
    fun `an early reply is delivered at most once, also when its relay copy is replayed again`() =
        runBlocking {
            val (reply, store) = replyThenBootThenAnswer(relayKey(260 + run % 20))
            ticks(store)
            assertTrue("the early reply was never delivered", eventually { deliveries(reply).isNotEmpty() })
            // A later dedup clear (foreground reconnect, another redelivery) brings the relay copy once more.
            NostrChatBridge.flagRedelivery()
            ticks(store)
            NostrChatBridge.dispatch(reply, store)
            ticks(store)
            Thread.sleep(100)
            assertEquals("the early reply was shown more than once", listOf(peer), deliveries(reply))
        }

    @Test
    fun `guard - a DM from a key that is never bound is never shown and pays nothing`() =
        runBlocking {
            val st = started()
            val paidBefore =
                st.f.seam.proposalRequests
                    .get()
            val contact = E2EEncryption.generateKeyPair()
            val key = relayKey(280 + run % 10)
            val stranger = relayKey(290 + run % 10)
            val store = bridgeStore(st.s)
            val strangers = (0 until 3).map { dm(stranger, "stranger-$it", "synthetic words from a key nobody names") }
            strangers.forEach { send(it, store) }
            st.f.relayBoot(BundleMemos.zboot(st.own, contact, key))
            st.f.received("answer", BundleMemos.answer(st.own, peer, contact), minedAt = NEW + 10)
            st.f.pass(times = 3)
            assertEquals("fixture: the answer did not bind the relay key", key, st.s.maps.nostr[peer])
            NostrChatBridge.flagRedelivery()
            ticks(store)
            Thread.sleep(100)
            strangers.forEach { assertEquals("a DM from a key never bound was shown", emptyList<String>(), deliveries(it)) }
            assertEquals(
                "a DM from a key never bound led to a payment",
                paidBefore,
                st.f.seam.proposalRequests
                    .get()
            )
        }

    @Test
    fun `guard - DMs from many unknown keys are not kept without bound, the oldest go first`() =
        runBlocking {
            val st = started()
            val store = bridgeStore(st.s)
            val keyMark = "2728f10d" + "%08x".format(run)
            val idMark = "zc2728-$run-flood-"
            val textMark = "zc2728 flood $run "
            for (i in 0 until FLOOD) {
                val key = keyMark + "%048x".format(i)
                // Not kept as relay copies here: the test itself holds no reference to a flood DM.
                NostrChatBridge.dispatch(dm(key, "flood-$i", textMark + i).copy(eventId = idMark + i), store)
            }
            ticks(store, times = 1)
            val kept = floodIndicesReachableFromTheBridge(keyMark, idMark, textMark)
            assertTrue(
                "${kept.size} of $FLOOD DMs from unknown keys are still kept (more than $KEPT_AT_MOST: unbounded)",
                kept.size <= KEPT_AT_MOST,
            )
            if (kept.isNotEmpty()) {
                assertTrue("the oldest DMs from unknown keys were kept and newer ones dropped", 0 !in kept && (FLOOD - 1) in kept)
            }
        }

    /**
     * The flood indices whose sender key, event id or text any part of [NostrChatBridge] still reaches: a walk over its
     * fields, the app's and Kotlin's objects by their fields, Java collections, maps, arrays and atomics by their contents.
     */
    private fun floodIndicesReachableFromTheBridge(
        keyMark: String,
        idMark: String,
        textMark: String,
    ): Set<Int> {
        val found = HashSet<Int>()
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        val queue = ArrayDeque<Any>()
        queue += NostrChatBridge
        var budget = 2_000_000

        fun push(o: Any?) {
            if (o != null && visited.add(o)) queue += o
        }
        while (queue.isNotEmpty() && budget-- > 0) {
            val o = queue.removeFirst()
            when (o) {
                is String -> {
                    when {
                        o.startsWith(idMark) -> o.removePrefix(idMark).toIntOrNull()?.let { found += it }
                        o.startsWith(textMark) -> o.removePrefix(textMark).toIntOrNull()?.let { found += it }
                        o.startsWith(keyMark) -> o.removePrefix(keyMark).toIntOrNull(16)?.let { found += it }
                    }
                    continue
                }
                is Class<*>, is ClassLoader, is Thread, is java.lang.ref.Reference<*> -> continue
                is Map<*, *> ->
                    runCatching { synchronized(o) { o.entries.toList() } }.getOrNull()?.forEach {
                        push(it.key)
                        push(it.value)
                    }
                is Iterable<*> -> runCatching { synchronized(o) { o.toList() } }.getOrNull()?.forEach { push(it) }
                is Array<*> -> o.forEach { push(it) }
                is java.util.concurrent.atomic.AtomicReference<*> -> push(o.get())
            }
            val cls = o.javaClass
            if (cls.isArray) continue
            val name = cls.name
            if (!(name.startsWith("co.electriccoin.") || name.startsWith("kotlin.") || name.startsWith("kotlinx."))) continue
            var c: Class<*>? = cls
            while (c != null && c != Any::class.java) {
                for (field in c.declaredFields) {
                    if (field.type.isPrimitive) continue
                    if (Modifier.isStatic(field.modifiers) && c != NostrChatBridge.javaClass) continue
                    val value =
                        runCatching {
                            field.isAccessible = true
                            field.get(o)
                        }.getOrNull()
                    push(value)
                }
                c = c.superclass
            }
        }
        return found
    }
}
