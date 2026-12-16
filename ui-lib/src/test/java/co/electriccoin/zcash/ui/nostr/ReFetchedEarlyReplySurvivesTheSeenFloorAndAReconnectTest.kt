package co.electriccoin.zcash.ui.nostr

import co.electriccoin.zcash.ui.screen.chat.datasource.NostrBindResult
import co.electriccoin.zcash.ui.screen.chat.datasource.SelfAddressRegistry
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferencesImpl
import co.electriccoin.zcash.ui.screen.chat.datasource.bindPeerNostrKey
import co.electriccoin.zcash.ui.screen.chat.datasource.realPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * ZC-2746, ZC-2747 (round 4 of ZC-2728, 2.13.1; Fable review of 551cf7633 F1/F2, Grok review grok3 K1/K2/K4). The round-3
 * fix lowers one REQ per relay to now − (30 days + 49 h) once a relay key is bound (RelaySinceLine.sinceFor), so a reply
 * from that key whose back-dated wrap lies below the stored `since` line comes back. What the owner still meets:
 *  - ZC-2746 (F1): the seen list's floor. The user keeps chatting while the reply waits; once the list grew by 256
 *    handled wraps after the line passed some of them, a prune pass drops those and raises the floor to their newest time
 *    (NostrSeenLedger.record and raiseFloor). The re-fetched reply's wrap is below that floor, so dispatch takes it for an
 *    already-handled one (NostrChatBridge.dispatch, hasSeenNostrEvent(id, wrap)) and drops it. Heavy users lose it.
 *  - ZC-2747 (F2): the first REQ after the binding takes the lowering, whichever path sends it: a socket reconnect's
 *    replay (NostrRelayPool.launchConnect) or the re-subscribe after a relay CLOSED (resubscribeLost). Neither clears
 *    the pool's dedup (only redeliverBacklog and reconnectIfStale do), and the reply's id is still there from its first
 *    arrival while its key was unknown, so the copy is swallowed; its EOSE ends the lowered fetch, and the watchdog's
 *    redelivery then asks from the stored line. Variant: the lowered copy dropped (inbox buffer full) with no chat screen,
 *    and the retry spent by a reconnect before a screen opens.
 *  - Grok K1: the end of the lowered fetch is an EOSE on the relay with no subscription named; with two subscriptions on
 *    one relay, the EOSE of one ends the fetch the other never got. Latent today: the inbox holds one subscription
 *    (NostrInboxManager.startInternal), so this pins the bookkeeping, not a path a phone takes now.
 *  - Grok K2: cost. After one binding, every drop anywhere (a stranger's flood filling the inbox buffer) or a relay that
 *    never sends EOSE keeps the 30-day REQ going on each tick or reconnect, without end.
 * Guards: a key never bound is never shown or notified (payment: the round-3 guard in
 * EarlyReplyBehindTheRelayLineIsDeliveredOnceItsKeyIsBoundTest); a handled wrap is never shown again after the 30-day
 * re-fetch; one new key costs one lowered cycle (Grok K4); a reply is shown once.
 *
 * Composition as SyncForegroundService builds it, minus decryption: the real ZchatPreferencesImpl over in-memory files
 * ([realPreferences], with its NostrSeenLedger, its prune and floor, and its lowest `since` over the DEFAULT_RELAYS keys);
 * the real RelaySinceLine (bridge gates, wall clock) stored under the OWN_RELAY key; the real NostrRelayPool (its dedup,
 * reconnect, CLOSED re-subscribe, redeliverBacklog) over a local MockWebServer relay that honours `since`; the real
 * NostrChatBridge with a reader that marks each message seen as ChatViewModel.observeNostrInbound does
 * (markNostrEventSeen(eventId)). The pool's events go to dispatch by id (each test knows its synthetic messages); the
 * inbox's buffer drop is its own call, NostrChatBridge.flagRedelivery. A watchdog tick is NostrInboxManager's:
 * consumePendingRedelivery, then redeliverBacklog or resubscribeLive. All keys, ids and addresses are synthetic.
 */
class ReFetchedEarlyReplySurvivesTheSeenFloorAndAReconnectTest {
    private companion object {
        const val HOUR = 3_600L
        const val MINUTE = 60L
        const val DAY = 24 * HOUR
        const val FAR_FUTURE = Long.MAX_VALUE / 4

        /** A REQ below this many seconds before now is the lowered re-fetch (the stored lines here are at most 70 h back). */
        const val LOWERED_BELOW_SEC = 7 * DAY

        /** Grok K2: what one binding may cost a relay in lowered REQs (one, a retry after a failure, one more). */
        const val LOWERED_CAP = 3

        val serial = AtomicInteger(0)
    }

    private val run = "${serial.incrementAndGet()}-${UUID.randomUUID().toString().take(8)}"
    private val now = System.currentTimeMillis() / 1000
    private val prefs: ZchatPreferencesImpl = realPreferences().first.also(::installSelfAddresses)
    private val relay = SinceRelay()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val collector = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var reader: Job? = null
    private var pool: NostrRelayPool? = null
    private var line: RelaySinceLine? = null
    private val messages = ConcurrentHashMap<String, NostrInboxManager.InboundDm>()
    private val dropOnce: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val delivered: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())
    private val notified: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val ourA = hex("a")
    private val ourB = hex("b")

    @Before
    fun setUp() {
        drainTheBridge()
        NostrChatBridge.registerChatNotifier { notified += it.eventId }
    }

    @After
    fun tearDown() {
        runCatching { pool?.stop() }
        scope.cancel()
        reader?.cancel()
        collector.cancel()
        relay.shutdown()
        NostrChatBridge.unregisterChatNotifier()
        drainTheBridge()
    }

    /** Whatever another class (or this test) left in the singleton bridge: held messages, a redelivery flag, early keys. */
    private fun drainTheBridge() =
        runBlocking {
            val drain =
                CoroutineScope(Dispatchers.Default).launch(start = CoroutineStart.UNDISPATCHED) {
                    NostrChatBridge.inbound.collect { }
                }
            ScriptedRelay.awaitTrue(3_000) { NostrChatBridge.consumePendingRedelivery() || NostrChatBridge.isRelayBacklogSettled() }
            ScriptedRelay.awaitTrue(3_000) { !NostrChatBridge.consumePendingRedelivery() && NostrChatBridge.isRelayBacklogSettled() }
            drain.cancelAndJoin()
            NostrChatBridge.lowestUnhandledWrapSec(FAR_FUTURE)
        }

    private fun hex(tag: String): String {
        val random = UUID.randomUUID().toString().replace("-", "")
        return (tag + run.replace("-", "") + random).padEnd(64, '0').take(64)
    }

    // ---- the relay: MockWebServer, honours `since` and `#p`, can drop sockets, close subscriptions and withhold EOSE ----

    private class Stored(
        val id: String,
        val json: String,
        val wrapAt: Long,
        val p: String,
    )

    /** One REQ the relay got: its subscription, `since`, `#p`. */
    private class Req(
        val subId: String,
        val since: Long?,
        val p: String?,
    )

    private class SinceRelay {
        private val server = MockWebServer()
        private val proxy = DropProxy()
        val stored: MutableList<Stored> = CopyOnWriteArrayList()
        val reqs: MutableList<Req> = CopyOnWriteArrayList()
        private val sockets: MutableList<WebSocket> = CopyOnWriteArrayList()
        private val live = ConcurrentHashMap<WebSocket, MutableSet<String>>()
        val answered = AtomicInteger(0)

        /** What the relay's sockets went through (for a fixture message). */
        val socketEvents: MutableList<String> = CopyOnWriteArrayList()

        /** REQs for these `#p` values get nothing (no events, no EOSE): a REQ that dies before it is answered. */
        val holdP: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /** Grok K2: the relay sends the events of a REQ but never its EOSE. */
        @Volatile var withholdEose = false

        private val listener =
            object : WebSocketListener() {
                override fun onOpen(
                    webSocket: WebSocket,
                    response: Response,
                ) {
                    sockets += webSocket
                    live[webSocket] = ConcurrentHashMap.newKeySet()
                    socketEvents += "open"
                }

                override fun onClosing(
                    webSocket: WebSocket,
                    code: Int,
                    reason: String,
                ) {
                    socketEvents += "closing:$code"
                }

                override fun onClosed(
                    webSocket: WebSocket,
                    code: Int,
                    reason: String,
                ) {
                    socketEvents += "closed:$code"
                }

                override fun onFailure(
                    webSocket: WebSocket,
                    t: Throwable,
                    response: Response?,
                ) {
                    socketEvents += "failure:${t.javaClass.simpleName}"
                }

                override fun onMessage(
                    webSocket: WebSocket,
                    text: String,
                ) {
                    when {
                        text.startsWith("[\"REQ\"") -> onReq(webSocket, text)
                        text.startsWith("[\"CLOSE\"") -> live[webSocket]?.remove(secondString(text))
                    }
                }
            }

        private fun onReq(
            webSocket: WebSocket,
            frame: String,
        ) {
            val subId = secondString(frame)
            val since = SINCE.find(frame)?.let { it.groupValues[1].toLong() }
            val p = P_FILTER.find(frame)?.let { it.groupValues[1] }
            live.getOrPut(webSocket) { ConcurrentHashMap.newKeySet() }.add(subId)
            reqs += Req(subId, since, p)
            if (p != null && p in holdP) return
            stored
                .filter { (since == null || it.wrapAt >= since) && (p == null || it.p == p) }
                .forEach { webSocket.send("[\"EVENT\",\"$subId\",${it.json}]") }
            if (!withholdEose) webSocket.send("[\"EOSE\",\"$subId\"]")
            answered.incrementAndGet()
        }

        fun start(): String {
            repeat(SOCKETS) { server.enqueue(MockResponse().withWebSocketUpgrade(listener)) }
            server.start()
            return "ws://127.0.0.1:${proxy.start(server.port)}/"
        }

        /**
         * The socket drops (a network change, Doze): the TCP connection under it is cut, and the pool rebuilds its socket
         * and replays its subscriptions (MockWebServer's own socket close does not reach the client).
         */
        fun dropSockets() {
            sockets.clear()
            proxy.cut()
        }

        /** The relay CLOSEs every live subscription on the newest socket (a rate limit, not a read refusal). */
        fun closeLiveSubscriptions() {
            val ws = sockets.lastOrNull() ?: return
            live[ws].orEmpty().toList().forEach { ws.send("[\"CLOSED\",\"$it\",\"rate-limited: slow down\"]") }
        }

        fun shutdown() {
            proxy.stop()
            runCatching { server.shutdown() }
        }

        companion object {
            const val SOCKETS = 16
            val SINCE = Regex("\"since\":(\\d+)")
            val P_FILTER = Regex("\"#p\":\\[\"([0-9a-f]+)\"")

            fun secondString(frame: String): String {
                val afterFirst = frame.indexOf(',') + 1
                val start = frame.indexOf('"', afterFirst) + 1
                return frame.substring(start, frame.indexOf('"', start))
            }
        }
    }

    // ---- composition ----

    /** RelaySincePrefs of SyncForegroundService, with the test relay kept under the OWN_RELAY key. */
    private val persistence =
        object : RelaySinceLine.Persistence {
            override fun get(relayUrl: String): Long? = prefs.getNostrRelaySince(NostrRelayPool.OWN_RELAY)

            override fun advance(
                relayUrl: String,
                sinceSec: Long,
            ): Boolean = prefs.advanceNostrRelaySince(NostrRelayPool.OWN_RELAY, sinceSec)

            override fun scope(): Long = 0L
        }

    /** The stored `since` of every DEFAULT_RELAYS key rises to [sec] (the seen list's lowest since reads all of them). */
    private fun raiseLine(sec: Long) {
        NostrRelayPool.DEFAULT_RELAYS.forEach { prefs.advanceNostrRelaySince(it, sec) }
        assertEquals("fixture: the line did not rise", sec, prefs.getNostrRelaySince(NostrRelayPool.OWN_RELAY))
    }

    private fun openReader() {
        reader =
            collector.launch {
                NostrChatBridge.inboundReader.collect {
                    delivered += it.eventId to it.peerAddress
                    // ChatViewModel.observeNostrInbound: the receipt mark, by id only (the store keeps it from now).
                    prefs.markNostrEventSeen(it.eventId)
                }
            }
    }

    private fun closeReader() =
        runBlocking {
            reader?.cancelAndJoin()
            reader = null
            assertTrue(
                "fixture: a chat reader is still subscribed",
                ScriptedRelay.awaitTrue(3_000) {
                    inboundFlow().subscriptionCount.value == 0
                },
            )
        }

    private fun inboundFlow(): kotlinx.coroutines.flow.MutableSharedFlow<*> =
        NostrChatBridge::class.java
            .getDeclaredField("_inbound")
            .apply { isAccessible = true }
            .get(NostrChatBridge) as kotlinx.coroutines.flow.MutableSharedFlow<*>

    private fun onPoolEvent(json: String) {
        val dm = messages[ScriptedRelay.eventId(json)] ?: return
        // NostrInboxManager: the inbound buffer was full, the copy is dropped and a redelivery asked.
        if (dropOnce.remove(dm.eventId)) {
            NostrChatBridge.flagRedelivery()
            return
        }
        NostrChatBridge.dispatch(dm, prefs)
    }

    private fun startPool(subscribeB: Boolean = false) =
        runBlocking {
            val url = relay.start()
            line =
                RelaySinceLine(
                    persistence,
                    isBacklogSettled = { NostrChatBridge.isRelayBacklogSettled() },
                    lowestUnhandledWrapSec = { NostrChatBridge.lowestUnhandledWrapSec(it) },
                )
            pool =
                NostrRelayPool(listOf(url), scope, sinceStore = line).also { p ->
                    p.start()
                    p.subscribe(mapOf("kinds" to listOf(1059), "#p" to listOf(ourA))) { onPoolEvent(it) }
                    if (subscribeB) p.subscribe(mapOf("kinds" to listOf(1059), "#p" to listOf(ourB))) { onPoolEvent(it) }
                }
            val subs = if (subscribeB) 2 else 1
            assertTrue("fixture: the relay was never asked", ScriptedRelay.awaitTrue(8_000) { relay.answered.get() >= subs })
            delay(300)
        }

    /** A gift-wrap on the relay: from [from], wrap time [wrapAt], rumor time [createdAt], to our key [p]. */
    private fun put(
        from: String,
        name: String,
        wrapAt: Long,
        createdAt: Long,
        p: String = ourA,
        content: String = "synthetic message",
    ): NostrInboxManager.InboundDm {
        val id = "zc2747-$run-$name"
        val dm =
            NostrInboxManager.InboundDm(
                senderPubkeyHex = from,
                content = content,
                createdAtSec = createdAt,
                eventId = id,
                rumorId = "r-$id",
                wrapCreatedAtSec = wrapAt,
            )
        messages[id] = dm
        val json =
            "{\"id\":\"$id\",\"kind\":1059,\"pubkey\":\"$from\",\"created_at\":$wrapAt," +
                "\"tags\":[[\"p\",\"$p\"]],\"content\":\"x\",\"sig\":\"00\"}"
        relay.stored += Stored(id, json, wrapAt, p)
        return dm
    }

    /** NostrInboxManager's watchdog tick, then time for the answer to go through the pool, the bridge and the reader. */
    private fun tick() =
        runBlocking {
            val before = relay.reqs.size
            if (NostrChatBridge.consumePendingRedelivery()) pool!!.redeliverBacklog() else pool!!.resubscribeLive()
            awaitReqAfter(before, 1_500)
        }

    private suspend fun awaitReqAfter(
        before: Int,
        timeoutMs: Long,
    ) {
        val answeredBefore = relay.answered.get()
        if (ScriptedRelay.awaitTrue(timeoutMs) { relay.reqs.size > before }) {
            ScriptedRelay.awaitTrue(2_000) { relay.answered.get() > answeredBefore }
        }
        delay(300)
    }

    /** A socket reconnect: the pool rebuilds the socket and replays its subscriptions (NostrRelayPool.launchConnect). */
    private fun reconnect() =
        runBlocking {
            val before = relay.reqs.size
            relay.dropSockets()
            assertTrue(
                "fixture: the pool did not reconnect (relay sockets: ${relay.socketEvents})",
                ScriptedRelay.awaitTrue(10_000) { relay.reqs.size > before },
            )
            awaitReqAfter(before, 100)
        }

    /** A relay CLOSED: the pool re-subscribes after its backoff (NostrRelayPool.resubscribeLost). */
    private fun closedResubscribe() =
        runBlocking {
            val before = relay.reqs.size
            relay.closeLiveSubscriptions()
            assertTrue("fixture: the pool did not re-subscribe after CLOSED", ScriptedRelay.awaitTrue(10_000) { relay.reqs.size > before })
            awaitReqAfter(before, 100)
        }

    private fun loweredReqsFrom(index: Int): List<Req> =
        relay.reqs.drop(index).filter { req ->
            val since = req.since
            since != null && since < now - LOWERED_BELOW_SEC
        }

    private fun deliveries(m: NostrInboxManager.InboundDm): List<String> =
        synchronized(delivered) { delivered.filter { it.first == m.eventId }.map { it.second } }

    private fun notifications(m: NostrInboxManager.InboundDm): Int = synchronized(notified) { notified.count { it == m.eventId } }

    private fun eventually(
        timeoutMs: Long = 3_000,
        check: () -> Boolean,
    ): Boolean = runBlocking { ScriptedRelay.awaitTrue(timeoutMs, check) }

    private fun bind(
        peer: String,
        key: String,
    ) {
        assertEquals("fixture: the relay key was not bound", NostrBindResult.BOUND, prefs.bindPeerNostrKey(peer, key, null).result)
    }

    /**
     * Shown once to [peer], notified, and not shown again after one more dedup-clearing redelivery. The lowered REQs since
     * [fromReq] are counted against [loweredCap] before that redelivery (it is asked as a drop, which may re-fetch).
     */
    private fun assertShownOnce(
        reply: NostrInboxManager.InboundDm,
        peer: String,
        what: String,
        fromReq: Int,
        loweredCap: Int,
    ) {
        assertTrue("the early reply was lost ($what)", eventually { deliveries(reply).isNotEmpty() })
        assertLoweredAtMost(fromReq, loweredCap, what)
        NostrChatBridge.flagRedelivery()
        tick()
        tick()
        assertEquals("the early reply was shown more than once, or for another contact ($what)", listOf(peer), deliveries(reply))
        assertTrue("the early reply raised no notification ($what)", notifications(reply) > 0)
    }

    private fun assertLoweredAtMost(
        fromReq: Int,
        cap: Int,
        what: String,
    ) {
        val lowered = loweredReqsFrom(fromReq)
        assertTrue(
            "one binding cost ${lowered.size} REQs from below the line on one relay (at most $cap; $what): " +
                lowered.joinToString { "since=${it.since}" },
            lowered.size <= cap,
        )
    }

    // ---- ZC-2746: the seen list's floor ----

    private class FloorScene(
        val reply: NostrInboxManager.InboundDm,
        val peer: String,
        val handled: List<NostrInboxManager.InboundDm>,
        val fresh: NostrInboxManager.InboundDm,
        val bindReq: Int,
    )

    /**
     * The reply came 50 h ago, back-dated 39 h (wrap now − 89 h), from a key nothing names. Meanwhile the user handled 260
     * wraps from a contact: 20 in the hour after the reply, 240 later (the seen list as the phone holds it, each entry kept
     * from its receipt time, as markNostrEventSeen(id) stores it). The line climbed to now − 49 h. One more handled wrap
     * (the 261st since the last pass) runs the prune: the 20 below the line leave and the floor rises to their newest
     * time. Then the reply's key is bound and the watchdog ticks.
     */
    private fun floorScene(): FloorScene {
        val contact = "usynthetic2746contact$run"
        val contactKey = hex("c")
        bind(contact, contactKey)
        drainTheBridge()
        val key = hex("e")
        val reply = put(key, "floor-reply", wrapAt = now - 89 * HOUR, createdAt = now - 50 * HOUR, content = "synthetic reply")
        val handled =
            (0 until 260).map { i ->
                val at = if (i < 20) now - 50 * HOUR + i * MINUTE else now - 49 * HOUR + 10 * MINUTE + (i - 20) * 10 * MINUTE
                prefs.markNostrEventSeen("zc2747-$run-handled-$i", at)
                put(contactKey, "handled-$i", wrapAt = at - (i % 3) * HOUR, createdAt = at)
            }
        raiseLine(now - 49 * HOUR - MINUTE)
        val fresh = put(contactKey, "fresh", wrapAt = now - 3 * HOUR, createdAt = now - MINUTE)
        openReader()
        startPool()
        assertTrue("fixture: the contact's fresh message was not shown", eventually { deliveries(fresh).isNotEmpty() })
        val floor = prefs.nostrSeenFloorSec()
        assertTrue(
            "fixture: no prune pass raised the seen floor to the reply's wrap (floor=$floor, wrap=${reply.wrapCreatedAtSec})",
            floor >= reply.wrapCreatedAtSec,
        )
        assertEquals("fixture: the reply was shown before its key was bound", emptyList<String>(), deliveries(reply))
        val peer = "usynthetic2746peer$run"
        val bindReq = relay.reqs.size
        bind(peer, key)
        tick()
        tick()
        tick()
        return FloorScene(reply, peer, handled, fresh, bindReq)
    }

    @Test
    fun `ZC-2746 - an early reply bound 50 h later is delivered after 256 handled wraps raised the seen floor`() {
        val s = floorScene()
        assertTrue(
            "the re-fetched early reply was dropped as already handled: its wrap ${s.reply.wrapCreatedAtSec} is at or below the " +
                "seen list's floor ${prefs.nostrSeenFloorSec()} (raised by the prune pass after the user handled 261 wraps), " +
                "though it was never handled; lowered REQs after the binding: ${loweredReqsFrom(s.bindReq).size}",
            eventually { deliveries(s.reply).isNotEmpty() },
        )
        assertShownOnce(s.reply, s.peer, "seen floor", s.bindReq, 1)
    }

    @Test
    fun `control - wraps handled before the seen floor rose are not shown again by the 30-day re-fetch`() {
        val s = floorScene()
        assertTrue("fixture: no REQ from below the line after the binding", loweredReqsFrom(s.bindReq).isNotEmpty())
        NostrChatBridge.flagRedelivery()
        tick()
        val again = s.handled.filter { deliveries(it).isNotEmpty() }
        assertEquals(
            "already-handled wraps were shown again after the re-fetch: ${again.size} (first ${again.take(3).map { it.eventId }})",
            0,
            again.size,
        )
        assertEquals("the contact's fresh message was not shown exactly once", 1, deliveries(s.fresh).size)
    }

    // ---- ZC-2747: a REQ that goes out before the watchdog's dedup clear ----

    private class ReplyScene(
        val reply: NostrInboxManager.InboundDm,
        val key: String,
        val peer: String,
    )

    /**
     * The reply came 25 h ago back-dated 40 h (wrap now − 65 h) from a key nothing names, while the line stood at now −
     * 70 h: the pool passed it (its id is in the pool's dedup since), dispatch did not show it. Its early-DM memory has
     * aged out (30 minutes: the bridge's own aging, asked at now + 31 min). The line has climbed to now − 49 h.
     */
    private fun replyScene(
        withReader: Boolean,
        p: String = ourA,
        subscribeB: Boolean = false,
    ): ReplyScene {
        val key = hex("d")
        if (withReader) openReader() else closeReader()
        raiseLine(now - 70 * HOUR)
        val reply = put(key, "reply", wrapAt = now - 65 * HOUR, createdAt = now - 25 * HOUR, p = p, content = "synthetic reply")
        startPool(subscribeB)
        assertTrue("fixture: the reply never passed the pool", relay.reqs.any { it.since != null && it.since <= reply.wrapCreatedAtSec })
        NostrChatBridge.lowestUnhandledWrapSec(now + 31 * MINUTE)
        raiseLine(now - 49 * HOUR - MINUTE)
        assertEquals("fixture: the reply was shown before its key was bound", emptyList<String>(), deliveries(reply))
        return ReplyScene(reply, key, "usynthetic2747peer$run")
    }

    @Test
    fun `ZC-2747 - an early reply is delivered when a socket reconnect sends the first REQ after its key is bound`() {
        val s = replyScene(withReader = true)
        val bindReq = relay.reqs.size
        bind(s.peer, s.key)
        reconnect()
        tick()
        tick()
        assertTrue(
            "the early reply was lost: the reconnect's replay REQ after the binding took the lowered since " +
                "(${loweredReqsFrom(bindReq).map { it.since }}) without the pool's dedup clear, so the reply's copy was swallowed " +
                "as already passed, its EOSE ended the re-fetch, and the watchdog's redelivery asked from the stored line " +
                "${prefs.getNostrRelaySince(NostrRelayPool.OWN_RELAY)} (wrap ${s.reply.wrapCreatedAtSec})",
            eventually { deliveries(s.reply).isNotEmpty() },
        )
        assertShownOnce(s.reply, s.peer, "reconnect", bindReq, 1)
    }

    @Test
    fun `ZC-2747 - an early reply is delivered when the re-subscribe after a relay CLOSED sends the first REQ after its key is bound`() {
        val s = replyScene(withReader = true)
        val bindReq = relay.reqs.size
        bind(s.peer, s.key)
        closedResubscribe()
        tick()
        tick()
        assertTrue(
            "the early reply was lost: the re-subscribe after CLOSED took the lowered since " +
                "(${loweredReqsFrom(bindReq).map { it.since }}) without the pool's dedup clear, its EOSE ended the re-fetch, " +
                "and the watchdog's redelivery asked from the stored line (wrap ${s.reply.wrapCreatedAtSec})",
            eventually { deliveries(s.reply).isNotEmpty() },
        )
        assertShownOnce(s.reply, s.peer, "CLOSED re-subscribe", bindReq, 1)
    }

    @Test
    fun `ZC-2747 - with no chat screen, a reply copy dropped in the lowered fetch keeps its retry until a screen reads`() {
        val s = replyScene(withReader = false)
        val bindReq = relay.reqs.size
        bind(s.peer, s.key)
        dropOnce += s.reply.eventId
        tick()
        assertTrue("fixture: the lowered fetch never brought the reply's copy", s.reply.eventId !in dropOnce)
        reconnect()
        tick()
        openReader()
        tick()
        tick()
        assertTrue(
            "the early reply was lost: its copy was dropped in the lowered fetch with no chat screen, the retry REQ " +
                "(a reconnect, no dedup clear) swallowed it, and the redelivery once a screen opened asked from the stored line " +
                "(lowered REQs: ${loweredReqsFrom(bindReq).size})",
            eventually { deliveries(s.reply).isNotEmpty() },
        )
        assertShownOnce(s.reply, s.peer, "dropped copy, no reader", bindReq, 2)
    }

    // ---- Grok K1: an EOSE that ends a fetch it did not answer ----

    @Test
    fun `K1 - the EOSE of another subscription on the relay does not end the lowered fetch that subscription never answered`() {
        val s = replyScene(withReader = true, p = ourB, subscribeB = true)
        val bindReq = relay.reqs.size
        bind(s.peer, s.key)
        relay.holdP += ourB
        tick()
        relay.holdP.clear()
        reconnect()
        tick()
        tick()
        assertTrue(
            "the early reply was lost: the lowered REQ of the subscription it belongs to died unanswered, yet the other " +
                "subscription's EOSE ended the re-fetch, so the reconnect asked from the stored line " +
                "(lowered REQs: ${loweredReqsFrom(bindReq).map { it.p?.take(4) }})",
            eventually { deliveries(s.reply).isNotEmpty() },
        )
        assertShownOnce(s.reply, s.peer, "K1", bindReq, 2)
    }

    // ---- Grok K2: a bounded cost ----

    @Test
    fun `K2 - after one binding a flood of inbox drops does not repeat the 30-day REQ on every tick`() {
        val s = replyScene(withReader = true)
        val bindReq = relay.reqs.size
        bind(s.peer, s.key)
        repeat(6) {
            tick()
            // A key never bound floods gift-wraps: the inbox buffer drops some (NostrInboxManager calls this).
            NostrChatBridge.flagRedelivery()
        }
        assertTrue("the early reply was not delivered by the first re-fetch", eventually { deliveries(s.reply).isNotEmpty() })
        assertLoweredAtMost(bindReq, LOWERED_CAP, "a flood of drops after the binding, 6 ticks")
    }

    @Test
    fun `K2 - after one binding a relay that never sends EOSE does not get the 30-day REQ on every reconnect`() {
        val s = replyScene(withReader = true)
        val bindReq = relay.reqs.size
        bind(s.peer, s.key)
        relay.withholdEose = true
        tick()
        repeat(5) { reconnect() }
        assertTrue("the early reply was not delivered by the first re-fetch", eventually { deliveries(s.reply).isNotEmpty() })
        assertLoweredAtMost(bindReq, LOWERED_CAP, "a relay with no EOSE, 5 reconnects")
    }

    // ---- guards ----

    @Test
    fun `guard K4 - one new key still in the early-DM memory costs one lowered cycle, not two`() {
        openReader()
        raiseLine(now - 49 * HOUR - MINUTE)
        startPool()
        val key = hex("f")
        val reply = put(key, "k4-reply", wrapAt = now - 40 * HOUR, createdAt = now - 2 * MINUTE, content = "synthetic reply")
        tick()
        assertTrue("fixture: the reply never passed the pool", relay.reqs.size >= 2)
        assertEquals("fixture: the reply was shown before its key was bound", emptyList<String>(), deliveries(reply))
        val peer = "usynthetic2747k4$run"
        val bindReq = relay.reqs.size
        bind(peer, key)
        repeat(4) { tick() }
        assertShownOnce(reply, peer, "K4", bindReq, 1)
    }

    @Test
    fun `guard - a DM back-dated 40 h from a key never bound is never shown or notified across reconnects, CLOSED and a binding`() {
        val s = replyScene(withReader = true)
        val stranger = hex("9")
        val strangers =
            (0 until 3).map {
                put(stranger, "never-$it", now - 66 * HOUR, now - 26 * HOUR, content = "synthetic words from a key nobody names")
            }
        bind(s.peer, s.key)
        reconnect()
        tick()
        closedResubscribe()
        NostrChatBridge.flagRedelivery()
        tick()
        reconnect()
        tick()
        runBlocking { delay(300) }
        strangers.forEach {
            assertEquals("a DM from a key never bound was shown", emptyList<String>(), deliveries(it))
            assertEquals("a DM from a key never bound raised a notification", 0, notifications(it))
        }
    }
}

/** A local TCP relay in front of MockWebServer whose connections the test can cut, as a network drop does. */
private class DropProxy {
    private val listen = java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
    private val open: MutableList<java.net.Socket> = CopyOnWriteArrayList()

    fun start(upstreamPort: Int): Int {
        Thread {
            while (!listen.isClosed) {
                val down = runCatching { listen.accept() }.getOrNull() ?: break
                val up = runCatching { java.net.Socket("127.0.0.1", upstreamPort) }.getOrNull() ?: continue
                open += down
                open += up
                pump(down, up)
                pump(up, down)
            }
        }.apply { isDaemon = true }.start()
        return listen.localPort
    }

    private fun pump(
        from: java.net.Socket,
        to: java.net.Socket,
    ) {
        Thread {
            runCatching { from.getInputStream().copyTo(to.getOutputStream()) }
            runCatching { from.close() }
            runCatching { to.close() }
        }.apply { isDaemon = true }.start()
    }

    /** Cuts every connection now open; new ones are accepted. */
    fun cut() {
        val now = open.toList()
        open.removeAll(now)
        now.forEach { runCatching { it.close() } }
    }

    fun stop() {
        runCatching { listen.close() }
        cut()
    }
}

/** [realPreferences] leaves the self-address registry unset; bindPeerNostrKey asks it (isSelfAddress), as on a phone. */
private fun installSelfAddresses(prefs: ZchatPreferencesImpl) {
    val file =
        ZchatPreferencesImpl::class.java
            .getDeclaredField("prefs")
            .apply { isAccessible = true }
            .get(prefs) as android.content.SharedPreferences
    ZchatPreferencesImpl::class.java
        .getDeclaredField("selfAddresses\$delegate")
        .apply { isAccessible = true }
        .set(prefs, lazyOf(SelfAddressRegistry(file)))
}
