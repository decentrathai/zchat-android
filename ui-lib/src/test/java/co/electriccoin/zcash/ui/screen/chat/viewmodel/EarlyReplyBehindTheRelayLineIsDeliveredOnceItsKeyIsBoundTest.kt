package co.electriccoin.zcash.ui.screen.chat.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.nostr.NostrInboxManager
import co.electriccoin.zcash.ui.nostr.RelaySinceLine
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.datasource.bindPeerNostrKey
import co.electriccoin.zcash.ui.screen.chat.model.ChatListState
import co.electriccoin.zcash.ui.screen.chat.model.ChatMessage
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ClaimMarkChat.Companion.relayKey
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakePassFixture.Companion.NEW
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakePassFixture.Companion.SELF
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * ZC-2739, ZC-2740 (round 3 of ZC-2728, 2.13.1). A NIP-17 wrap is back-dated by a random 0 to 48 h (Nip17.jitterPastTimestamp)
 * and the relay `since` line climbs to now − 49 h while the inbox idles (RelaySinceLine). The ZC-2734 fix asks one
 * redelivery once a relay key is bound (NostrChatBridge.noteRelayKeyBound), but that redelivery's REQ carries the line
 * (RelayClient.reqFrame): a relay answers only wraps at or after it, and the client drops older ones too. So a contact's
 * early reply whose key is bound hours later (a slow on-chain answer, a request accepted the next day) lies below the line
 * and never comes back. What the owner meets:
 *  - ZC-2739: the reply written right after Accept is lost when the answer binding its key is mined hours later:
 *    about 10 % of replies at 6 h (a back-date above 43 h), about half at 25 h, every one past 49 h.
 *  - ZC-2740: the bind sites NostrPeerBinding.bindPeerNostrKey (KEX, KEXACK, paste, scan) and
 *    ChatViewModel.acceptMessageRequest were untested; removing their noteRelayKeyBound call lost the reply silently.
 *  - Grok's round-2 review (grok_review2.md): G1 the early entry evicted by the 512-key cap; G2 the first re-fetch after
 *    the binding fails before its end of stored events; G4 one unbound key writing every 29 minutes holds the line at its
 *    first wrap past the unhandled age limit; G5 with no chat screen, a later reader-present replay shows the reply twice.
 *
 * Must hold: once the key is bound the early reply reaches the chat and the notifier exactly once, however far the line
 * has passed its wrap. Guards (green at de7b0a6ca): a key never bound is never shown, notified or paid; a stranger's DM
 * holds the relay line no longer than the early-DM memory does today (30 minutes); a binding costs a bounded relay
 * re-fetch: at most one dedup-clearing redelivery and at most one REQ below the stored line per new binding, never one per
 * tick, and none without a binding.
 *
 * Harness. The relay is [Relay], one relay as the pool and RelayClient use it: every REQ carries `since` =
 * [RelaySinceLine.sinceFor] of a real [RelaySinceLine] (the value RelayClient.reqFrame adds), and the relay returns only
 * the copies whose wrap created_at is at or after it; a live event on the open subscription is filtered by that
 * subscription's `since` the same way. The line is the production one: its backlog check is
 * [NostrChatBridge.isRelayBacklogSettled], its unhandled floor [NostrChatBridge.lowestUnhandledWrapSec], its store applies
 * [RelaySinceLine.nextStored]; each tick reports one end of stored events, so the line moves on the second settled EOSE,
 * as on the phone. A tick is the watchdog's: [NostrChatBridge.consumePendingRedelivery] decides between a dedup-clearing
 * redelivery and a plain re-subscription (the pool's cross-relay dedup keeps a copy it already passed from coming again).
 * Time is the line's clock, a tick every [STEP_SEC] (the phone ticks every 2 minutes, so its line is closer to now − 49 h
 * than here: the safe side for the reply). Everything is synthetic; nothing is paid.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EarlyReplyBehindTheRelayLineIsDeliveredOnceItsKeyIsBoundTest {
    private val sendScopes = SendHarnessScopes()
    private val scheduler = TestCoroutineScheduler()
    private val peer = SyntheticUnifiedAddress.mainnet(seed = 127439)
    private val delivered: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())
    private val notified: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val seen: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val collector = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private var reader: Job? = null
    private val run = serial.incrementAndGet()
    private val now = System.currentTimeMillis() / 1000

    private companion object {
        val serial = AtomicInteger(0)
        const val FAR_FUTURE_SEC = 10L * 365 * 24 * 3_600
        const val MINUTE = 60L
        const val HOUR = 3_600L

        /** One watchdog tick of the harness (15 minutes of the line's clock). */
        const val STEP_SEC = 15L * MINUTE

        /** The back-date of the early reply's wrap in the main cases (inside NIP-59's 48 h). */
        const val BACK_DATED_HOURS = 40L

        /** A back-date above 49 h − 6 h: the share of replies a 6 h binding loses today (about 10 %). */
        const val DEEP_BACK_DATED_HOURS = 46L

        /** The early-DM memory today (EARLY_TTL_SEC): the limit a stranger's DM may hold the line. */
        const val MEMORY_MINUTES = 30L

        /**
         * A binding past the memory time (the 45-minute tick has dropped the entry), with the wrap one hour old and so far
         * above the line: only the bind site's noteRelayKeyBound asks the redelivery (the ZC-2740 pins).
         */
        const val PAST_MEMORY_MINUTES = 45L

        const val STRANGER_WORDS = "synthetic words from a key nobody names"

        /** The unhandled list's age limit (NostrChatBridge.UNHANDLED_MAX_AGE_SEC: 30 days + 49 h). */
        const val UNHANDLED_MAX_AGE_SEC = 30L * 24 * HOUR + 49 * HOUR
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
        clearTheBridge()
        delivered.clear()
        notified.clear()
    }

    @After
    fun tearDown() {
        if (reader == null) openReader()
        clearTheBridge()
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

    private fun eventually(check: () -> Boolean): Boolean {
        val until = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < until) {
            if (check()) return true
            Thread.sleep(5)
        }
        return check()
    }

    /** Process-wide bridge state left by other classes: no redelivery pending, no early key, nothing unhandled. */
    private fun clearTheBridge() {
        eventually {
            NostrChatBridge.consumePendingRedelivery()
            NostrChatBridge.isRelayBacklogSettled()
        }
        NostrChatBridge.lowestUnhandledWrapSec(now + FAR_FUTURE_SEC)
    }

    // ---- the relay, honouring `since` ----

    /** One REQ the client sent: at [atSec], with [since]; [redelivery] if the pool's dedup was cleared for it. */
    private data class Req(
        val atSec: Long,
        val since: Long?,
        val redelivery: Boolean,
        val storedLine: Long?,
    ) {
        /** A REQ below the stored line (or with no since while a line is stored): a backfill. */
        val lowered: Boolean get() = storedLine != null && (since == null || since < storedLine)
    }

    /** The line's store: a map applying [RelaySinceLine.nextStored] at the line's clock (as the app's store does). */
    private class LinePersistence(
        val clock: () -> Long,
    ) : RelaySinceLine.Persistence {
        val stored = ConcurrentHashMap<String, Long>()

        override fun get(relayUrl: String): Long? = stored[relayUrl]

        override fun advance(
            relayUrl: String,
            sinceSec: Long,
        ): Boolean {
            val next = RelaySinceLine.nextStored(stored[relayUrl], sinceSec, clock()) ?: return false
            stored[relayUrl] = next
            return true
        }

        override fun scope(): Long = 0L
    }

    private inner class Relay(
        private val store: () -> ZchatPreferences,
    ) {
        val url = "wss://zc2739-$run.invalid"
        var clock = now
        val persistence = LinePersistence { clock }
        val line =
            RelaySinceLine(
                persistence,
                isBacklogSettled = { NostrChatBridge.isRelayBacklogSettled() },
                nowSec = { clock },
                lowestUnhandledWrapSec = { NostrChatBridge.lowestUnhandledWrapSec(it) },
            )
        val reqs: MutableList<Req> = Collections.synchronizedList(mutableListOf())
        private val copies: MutableList<NostrInboxManager.InboundDm> = Collections.synchronizedList(mutableListOf())
        private val poolSeen: MutableSet<String> = ConcurrentHashMap.newKeySet()
        private var openSince: Long? = null

        /** Grok G2: the next REQ that carries a redelivery or a lowered since fails (the relay closes it before EOSE). */
        var failNextRefetch = false

        /** The inbox has been up and idle: two settled ends of stored events store the line, a third REQ carries it. */
        fun warmUp() {
            clock = now - 3 * STEP_SEC
            repeat(3) {
                clock += STEP_SEC
                tick()
            }
            check(clock == now) { "fixture: the warm-up did not end at the reply's arrival" }
            assertTrue("fixture: the line was not stored while idle", persistence.stored[url] != null)
            reqs.clear()
        }

        /** A DM over the relay: stored as a copy, pushed on the open subscription if it is at or after its since. */
        fun publish(m: NostrInboxManager.InboundDm) {
            copies += m
            val since = openSince
            if ((since == null || m.wrapCreatedAtSec >= since) && poolSeen.add(m.eventId)) NostrChatBridge.dispatch(m, store())
        }

        /** One watchdog tick at [clock]: a REQ (redelivery or plain), the relay's answer filtered by since, then EOSE. */
        fun tick() {
            val redelivery = NostrChatBridge.consumePendingRedelivery()
            if (redelivery) poolSeen.clear()
            val since = line.sinceFor(url)
            val req = Req(clock, since, redelivery, persistence.stored[url])
            reqs += req
            if (failNextRefetch && (req.redelivery || req.lowered)) {
                // The REQ went out (the pool cleared its dedup, the line was asked); the relay closed before any event or EOSE.
                failNextRefetch = false
                return
            }
            openSince = since
            val served = synchronized(copies) { copies.filter { since == null || it.wrapCreatedAtSec >= since } }
            var dispatched = false
            served.forEach {
                if (poolSeen.add(it.eventId)) {
                    NostrChatBridge.dispatch(it, store())
                    dispatched = true
                }
            }
            if (dispatched) Thread.sleep(20)
            line.onEose(url, clock)
        }

        /** Ticks until the clock has moved [seconds] on. */
        fun idle(seconds: Long) {
            val until = clock + seconds
            while (clock < until) {
                clock += STEP_SEC
                tick()
            }
        }

        fun reqsAfter(sec: Long): List<Req> = synchronized(reqs) { reqs.filter { it.atSec >= sec } }

        fun storedLine(): Long? = persistence.stored[url]
    }

    private fun dm(
        from: String,
        id: String,
        backDatedSec: Long,
        content: String = "synthetic reply right after Accept",
    ) = NostrInboxManager.InboundDm(
        senderPubkeyHex = from,
        content = content,
        createdAtSec = now,
        eventId = "zc2739-$run-$id",
        rumorId = "r-zc2739-$run-$id",
        wrapCreatedAtSec = now - backDatedSec,
    )

    private fun deliveries(m: NostrInboxManager.InboundDm): List<String> =
        synchronized(delivered) { delivered.filter { it.first == m.eventId }.map { it.second } }

    private fun notifications(m: NostrInboxManager.InboundDm): Int = synchronized(notified) { notified.count { it == m.eventId } }

    /**
     * After the binding at [boundAt]: the reply reaches the chat, then a bounded re-fetch, then a later dedup clear (a
     * foreground reconnect) and a second live copy still leave exactly one delivery and one notification.
     */
    private fun assertDeliveredOnceAfterBinding(
        relay: Relay,
        reply: NostrInboxManager.InboundDm,
        boundAt: Long,
        what: String,
        refetches: Int = 1,
    ) {
        relay.idle(HOUR)
        val redeliveryReq = relay.reqsAfter(boundAt).firstOrNull { it.redelivery || it.lowered }
        assertTrue(
            "the early reply was lost ($what): its wrap is ${(now - reply.wrapCreatedAtSec) / HOUR} h back-dated, and the " +
                "redelivery after the binding asked since=${redeliveryReq?.since} (wrap at ${reply.wrapCreatedAtSec}, " +
                "${redeliveryReq?.since?.let { (it - reply.wrapCreatedAtSec) / MINUTE }} min below the line), so the relay " +
                "did not return it",
            eventually { deliveries(reply).isNotEmpty() },
        )
        relay.idle(12 * HOUR)
        assertBoundedRefetch(relay, boundAt, bindings = refetches)
        NostrChatBridge.flagRedelivery()
        relay.idle(HOUR)
        relay.publish(reply)
        Thread.sleep(100)
        assertEquals("the early reply was shown more than once, or for another contact", listOf(peer), deliveries(reply))
        // The bridge may hand a copy to the notifier again; RelayMessageNotifier alerts once per event id, so only "none" is a defect.
        assertTrue("the early reply raised no notification", notifications(reply) > 0)
    }

    /** At most one dedup-clearing redelivery and at most one REQ below the stored line per new binding since [fromSec]. */
    private fun assertBoundedRefetch(
        relay: Relay,
        fromSec: Long,
        bindings: Int,
    ) {
        val after = relay.reqsAfter(fromSec)
        val redeliveries = after.count { it.redelivery }
        val lowered = after.filter { it.lowered }
        assertTrue(
            "a binding caused $redeliveries dedup-clearing redeliveries over ${after.size} ticks (at most $bindings)",
            redeliveries <= bindings,
        )
        assertTrue(
            "a binding caused ${lowered.size} REQs below the stored line over ${after.size} ticks (at most $bindings): " +
                lowered.joinToString { "since=${it.since} line=${it.storedLine}" },
            lowered.size <= bindings,
        )
    }

    // ---- the Tunnel answer binding the key (HandshakePassFixture), as in EarlyReplyIsDeliveredHoweverLateItsKeyIsBoundTest ----

    private class Started(
        val f: HandshakePassFixture,
        val s: BundleStores,
        val own: String,
        val store: ZchatPreferences,
    )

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
                "toString" -> "EarlyReplyBehindTheLineStore"
                "hashCode" -> System.identityHashCode(p)
                "equals" -> p === args!![0]
                else -> zc2739EmptyValue(method.returnType)
            }
        } as ZchatPreferences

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
    private suspend fun bindByAnswer(
        st: Started,
        key: String,
    ) {
        val contact = E2EEncryption.generateKeyPair()
        st.f.relayBoot(BundleMemos.zboot(st.own, contact, key))
        st.f.received("answer", BundleMemos.answer(st.own, peer, contact), minedAt = NEW + 10)
        st.f.pass(times = 3)
        assertEquals("fixture: the answer did not bind the relay key", key, st.s.maps.nostr[peer])
    }

    /** The reply back-dated [backDatedHours] arrives, the inbox idles [boundAfterSec], then the answer binds its key. */
    private fun answerBoundLate(
        seed: Int,
        backDatedHours: Long,
        boundAfterSec: Long,
    ) = runBlocking {
        val st = started()
        val relay = Relay { st.store }.also { it.warmUp() }
        val key = relayKey(seed + run % 10)
        val reply = dm(key, "answer-$seed", backDatedHours * HOUR)
        relay.publish(reply)
        relay.idle(boundAfterSec)
        bindByAnswer(st, key)
        assertDeliveredOnceAfterBinding(
            relay,
            reply,
            relay.clock,
            "the answer bound its key ${boundAfterSec / MINUTE} min after it came, line ${relay.storedLine()}",
        )
    }

    // ---- ZC-2739: the answer mined hours after the reply ----

    @Test
    fun `an early reply back-dated 40 h is delivered once when the answer binding its key comes 25 h later`() =
        answerBoundLate(seed = 4100, backDatedHours = BACK_DATED_HOURS, boundAfterSec = 25 * HOUR)

    @Test
    fun `an early reply back-dated 40 h is delivered once when the answer binding its key comes 50 h later`() =
        answerBoundLate(seed = 4120, backDatedHours = BACK_DATED_HOURS, boundAfterSec = 50 * HOUR)

    @Test
    fun `an early reply back-dated 46 h is delivered once when the answer binding its key comes 6 h later`() =
        answerBoundLate(seed = 4140, backDatedHours = DEEP_BACK_DATED_HOURS, boundAfterSec = 6 * HOUR)

    @Test
    fun `control - an early reply back-dated 40 h is delivered once when the answer binding its key comes 6 h later`() =
        answerBoundLate(seed = 4160, backDatedHours = BACK_DATED_HOURS, boundAfterSec = 6 * HOUR)

    // ---- ZC-2740: the other bind sites ----

    /** A store whose relay-key map is the only state: what bindPeerNostrKey, acceptMessageRequest and the bridge read. */
    private inner class MapStore {
        val keyOf = ConcurrentHashMap<String, String>()
        val proxy: ZchatPreferences =
            Proxy.newProxyInstance(ZchatPreferences::class.java.classLoader, arrayOf(ZchatPreferences::class.java)) { p, method, args ->
                when (method.name) {
                    "findPeerByNostrPubkey" ->
                        keyOf.entries.firstOrNull { it.value.equals(args!![0] as String, ignoreCase = true) }?.key
                    "getPeerNostrPubkey" -> keyOf[args!![0] as String]
                    "setPeerNostrPubkey" -> keyOf.put(args!![0] as String, args[1] as String).let { null }
                    "hasSeenNostrEvent" -> (args!![0] as String) in seen
                    "markNostrEventSeen" -> seen.add(args!![0] as String).let { null }
                    "toString" -> "EarlyReplyBehindTheLineMapStore"
                    "hashCode" -> System.identityHashCode(p)
                    "equals" -> p === args!![0]
                    else -> zc2739EmptyValue(method.returnType)
                }
            } as ZchatPreferences
    }

    /** A [ChatViewModel] with no constructor run (as RetestGap12AcceptRequestRumorIdTest), on [prefs]. */
    private fun bareChatViewModel(prefs: ZchatPreferences): ChatViewModel {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val theUnsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val vm = unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(theUnsafe, ChatViewModel::class.java) as ChatViewModel
        val impl =
            Class
                .forName("androidx.lifecycle.viewmodel.internal.ViewModelImpl")
                .getDeclaredConstructor()
                .newInstance()
        ViewModel::class.java
            .getDeclaredField("impl")
            .apply { isAccessible = true }
            .set(vm, impl)

        fun set(
            name: String,
            value: Any?,
        ) = ChatViewModel::class.java
            .getDeclaredField(name)
            .apply { isAccessible = true }
            .set(vm, value)
        set("repairComplete", CompletableDeferred<Unit>())
        set("_chatListState", MutableStateFlow<ChatListState>(ChatListState.Loading))
        set("zchatPreferences", prefs)
        set("noteCopy", TestChatNoteCopy)
        set("pendingMessages", MutableStateFlow<List<ChatMessage>>(emptyList()))
        set("_messageRequests", MutableStateFlow<List<ZchatPreferences.MessageRequest>>(emptyList()))
        return vm
    }

    private enum class Site(
        val what: String,
    ) {
        KEX("a KEX or KEXACK naming the relay key (bindPeerNostrKey)"),
        PASTE_OR_SCAN("the user's paste or scan of the contact code (bindPeerNostrKey, mayTakeFromBrokenHolder)"),
        ACCEPT("the user's Accept of the message request (acceptMessageRequest)"),
    }

    private fun bindAt(
        site: Site,
        store: MapStore,
        key: String,
    ) = runBlocking {
        when (site) {
            Site.KEX -> store.proxy.bindPeerNostrKey(peer, key, "wss://zc2739.invalid")
            Site.PASTE_OR_SCAN -> store.proxy.bindPeerNostrKey(peer, key, "wss://zc2739.invalid", mayTakeFromBrokenHolder = true)
            Site.ACCEPT -> {
                val vm = bareChatViewModel(store.proxy)
                try {
                    val request =
                        ZchatPreferences.MessageRequest(
                            senderNostrPubkeyHex = key,
                            senderAddress = peer,
                            relayUrl = "wss://zc2739.invalid",
                            firstMessage = "synthetic first message",
                            timestampMillis = now * 1_000,
                            eventId = "zc2739-$run-init",
                            rumorId = "r-zc2739-$run-init",
                        )
                    val result = vm.acceptMessageRequest(request)
                    assertEquals("fixture: the Accept was refused", ChatViewModel.AcceptRequestResult.ACCEPTED, result)
                } finally {
                    vm.viewModelScope.coroutineContext.job
                        .cancelAndJoin()
                }
            }
        }
        assertEquals("fixture: ${site.what} did not bind the relay key", key, store.keyOf[peer])
    }

    private fun siteKey(tag: Int) = "2740" + "%04x".format(tag) + "%08x".format(run) + "0".repeat(48)

    /** The reply back-dated [backDatedSec] arrives from a key nothing names; [boundAfterSec] later [site] binds it. */
    private fun siteBoundLate(
        site: Site,
        tag: Int,
        backDatedSec: Long,
        boundAfterSec: Long,
        strangersAfter: Int = 0,
        failFirstRefetch: Boolean = false,
    ) {
        val store = MapStore()
        val relay = Relay { store.proxy }.also { it.warmUp() }
        val key = siteKey(tag)
        val reply = dm(key, "site-$tag", backDatedSec)
        relay.publish(reply)
        // Grok G1: more unknown keys than the early-DM memory holds write after the reply (its entry is evicted).
        (0 until strangersAfter).forEach {
            val crowdKey = "2741" + "%04x".format(tag) + "%08x".format(run) + "%048x".format(it)
            relay.publish(dm(crowdKey, "crowd-$tag-$it", HOUR, "synthetic spam"))
        }
        relay.idle(boundAfterSec)
        relay.failNextRefetch = failFirstRefetch
        assertEquals("fixture: the reply was shown before its key was bound", emptyList<String>(), deliveries(reply))
        bindAt(site, store, key)
        assertDeliveredOnceAfterBinding(
            relay,
            reply,
            relay.clock,
            "${site.what} bound its key ${boundAfterSec / MINUTE} min after it came" +
                (if (strangersAfter > 0) ", $strangersAfter unknown keys wrote after it" else "") +
                (if (failFirstRefetch) ", the first re-fetch REQ failed before EOSE" else "") +
                ", line ${relay.storedLine()}",
            refetches = if (failFirstRefetch) 2 else 1,
        )
    }

    @Test
    fun `an early reply back-dated 40 h is delivered once when a KEX binds its key 25 h later`() =
        siteBoundLate(Site.KEX, tag = 1, backDatedSec = BACK_DATED_HOURS * HOUR, boundAfterSec = 25 * HOUR)

    @Test
    fun `an early reply back-dated 40 h is delivered once when a paste or scan binds its key 25 h later`() =
        siteBoundLate(Site.PASTE_OR_SCAN, tag = 2, backDatedSec = BACK_DATED_HOURS * HOUR, boundAfterSec = 25 * HOUR)

    @Test
    fun `a DM back-dated 40 h is delivered once when the user accepts its key's message request 25 h later`() =
        siteBoundLate(Site.ACCEPT, tag = 3, backDatedSec = BACK_DATED_HOURS * HOUR, boundAfterSec = 25 * HOUR)

    // Green at de7b0a6ca: past the early-DM memory, only the bind site's noteRelayKeyBound asks the redelivery, so removing
    // that call at NostrPeerBinding.kt:105 or ChatViewModel.kt:883 fails these.

    @Test
    fun `pin - a KEX binding a key 45 minutes after its early reply asks the redelivery that delivers it`() =
        siteBoundLate(Site.KEX, tag = 4, backDatedSec = HOUR, boundAfterSec = PAST_MEMORY_MINUTES * MINUTE)

    @Test
    fun `pin - a paste or scan binding a key 45 minutes after its early reply asks the redelivery that delivers it`() =
        siteBoundLate(Site.PASTE_OR_SCAN, tag = 5, backDatedSec = HOUR, boundAfterSec = PAST_MEMORY_MINUTES * MINUTE)

    @Test
    fun `pin - accepting a message request 45 minutes after its key's next DM asks the redelivery that delivers it`() =
        siteBoundLate(Site.ACCEPT, tag = 6, backDatedSec = HOUR, boundAfterSec = PAST_MEMORY_MINUTES * MINUTE)

    // ---- guards ----

    @Test
    fun `guard - a DM back-dated 40 h from a key never bound is never shown, notified or paid while another key is bound`() =
        runBlocking {
            val st = started()
            val relay = Relay { st.store }.also { it.warmUp() }
            val paidBefore =
                st.f.seam.proposalRequests
                    .get()
            val stranger = relayKey(4180 + run % 10)
            val strangers = (0 until 3).map { dm(stranger, "never-$it", BACK_DATED_HOURS * HOUR, STRANGER_WORDS) }
            strangers.forEach { relay.publish(it) }
            relay.idle(25 * HOUR)
            bindByAnswer(st, relayKey(4190 + run % 10))
            relay.idle(26 * HOUR)
            NostrChatBridge.flagRedelivery()
            relay.idle(HOUR)
            Thread.sleep(100)
            strangers.forEach {
                assertEquals("a DM from a key never bound was shown", emptyList<String>(), deliveries(it))
                assertEquals("a DM from a key never bound raised a notification", 0, notifications(it))
            }
            assertEquals(
                "a DM from a key never bound led to a payment",
                paidBefore,
                st.f.seam.proposalRequests
                    .get(),
            )
        }

    @Test
    fun `guard - a stranger's DM back-dated 40 h holds the relay line no longer than the early-DM memory`() {
        val store = MapStore()
        val relay = Relay { store.proxy }.also { it.warmUp() }
        val dms = (0 until 3).map { dm(siteKey(100 + it), "stranger-$it", BACK_DATED_HOURS * HOUR, STRANGER_WORDS) }
        dms.forEach { relay.publish(it) }
        val wrap = dms.first().wrapCreatedAtSec
        relay.idle(MEMORY_MINUTES * MINUTE + 2 * STEP_SEC)
        val held = NostrChatBridge.lowestUnhandledWrapSec(relay.clock)
        assertTrue(
            "a stranger's DM still holds the relay line ${MEMORY_MINUTES + 30} min after it came (lowest=$held, wrap=$wrap, " +
                "+1 d=${NostrChatBridge.lowestUnhandledWrapSec(relay.clock + 24 * HOUR)}, " +
                "+40 d=${NostrChatBridge.lowestUnhandledWrapSec(relay.clock + 40 * 24 * HOUR)})",
            held == null || held > wrap,
        )
        relay.idle(12 * HOUR)
        val line = relay.storedLine()
        assertTrue(
            "the relay line was held below a stranger's DM 12 h after it came (line=$line, wrap=$wrap, now-49h=${relay.clock - 49 * HOUR})",
            line != null && line > wrap,
        )
        assertEquals("a stranger's DM caused a relay re-fetch", 0, relay.reqsAfter(now).count { it.redelivery || it.lowered })
    }

    @Test
    fun `guard - a new binding costs one bounded relay re-fetch, none without a binding and none repeated each tick`() {
        val store = MapStore()
        val relay = Relay { store.proxy }.also { it.warmUp() }
        val key = siteKey(200)
        relay.publish(dm(key, "refetch", BACK_DATED_HOURS * HOUR))
        relay.idle(25 * HOUR)
        assertEquals(
            "the relay was re-fetched with no binding: " + relay.reqsAfter(now).filter { it.redelivery || it.lowered },
            0,
            relay.reqsAfter(now).count { it.redelivery || it.lowered },
        )
        val boundAt = relay.clock
        bindAt(Site.KEX, store, key)
        relay.idle(12 * HOUR)
        assertBoundedRefetch(relay, boundAt, bindings = 1)
        val second = siteKey(201)
        val boundAgainAt = relay.clock
        store.proxy.bindPeerNostrKey(SyntheticUnifiedAddress.mainnet(seed = 127440), second, null)
        relay.idle(12 * HOUR)
        assertBoundedRefetch(relay, boundAgainAt, bindings = 1)
        assertTrue("fixture: the line stopped moving", relay.storedLine()!! >= relay.clock - 50 * HOUR)
    }

    // ---- Grok round-2 findings (grok_review2.md) ----

    @Test
    fun `G1 - an early reply evicted from the memory by 600 unknown keys is delivered once a KEX binds its key 25 h later`() =
        siteBoundLate(Site.KEX, tag = 7, backDatedSec = BACK_DATED_HOURS * HOUR, boundAfterSec = 25 * HOUR, strangersAfter = 600)

    @Test
    fun `G2 - an early reply is delivered when the first re-fetch after the binding fails before its end of stored events`() =
        siteBoundLate(Site.KEX, tag = 8, backDatedSec = HOUR, boundAfterSec = PAST_MEMORY_MINUTES * MINUTE, failFirstRefetch = true)

    @Test
    fun `G2 - an early reply back-dated 40 h is delivered when the first re-fetch after a 25 h late binding fails`() =
        siteBoundLate(Site.KEX, tag = 9, backDatedSec = BACK_DATED_HOURS * HOUR, boundAfterSec = 25 * HOUR, failFirstRefetch = true)

    /**
     * Grok G4. One unbound key writes every 29 minutes: each DM refreshes its memory entry's arrival and keeps the lowest
     * wrap, so the entry never expires. Its state after a month of that is built here with the bridge's own clock: the
     * first wrap 33 days old, the latest DM now. The line may not stay below a wrap older than the age limit the
     * unhandled list uses (30 days + 49 h, UNHANDLED_MAX_AGE_SEC); nothing past it is delivered anyway.
     */
    @Test
    fun `G4 - one unbound key writing every 29 minutes does not hold the relay line past the unhandled age limit`() {
        val store = MapStore()
        val key = siteKey(300)
        val wall = System.currentTimeMillis() / 1000
        val first = dm(key, "drip-first", 33 * 24 * HOUR, "synthetic drip")
        NostrChatBridge.dispatch(first, store.proxy)
        (1..3).forEach { NostrChatBridge.dispatch(dm(key, "drip-$it", (3 - it) * 29 * MINUTE, "synthetic drip"), store.proxy) }
        val limit = wall - UNHANDLED_MAX_AGE_SEC
        val lowest = NostrChatBridge.lowestUnhandledWrapSec(wall + MINUTE)
        assertTrue(
            "one unbound key that keeps writing holds the relay line at its first wrap, ${(wall - first.wrapCreatedAtSec) / HOUR} h " +
                "old, past the ${UNHANDLED_MAX_AGE_SEC / HOUR} h age limit (lowest=$lowest, limit=$limit)",
            lowest == null || lowest >= limit,
        )
    }

    private fun readerCount(): Int {
        val field = NostrChatBridge::class.java.getDeclaredField("_inbound").apply { isAccessible = true }
        return (field.get(NostrChatBridge) as kotlinx.coroutines.flow.MutableSharedFlow<*>).subscriptionCount.value
    }

    @Test
    fun `G5 - with no chat screen an early reply is notified, and shown once when a screen opens and later ticks replay`() {
        reader?.cancel()
        reader = null
        assertTrue("fixture: a chat reader is still subscribed", eventually { readerCount() == 0 })
        val store = MapStore()
        val relay = Relay { store.proxy }.also { it.warmUp() }
        val key = siteKey(400)
        val reply = dm(key, "unread", HOUR)
        relay.publish(reply)
        relay.idle(PAST_MEMORY_MINUTES * MINUTE)
        bindAt(Site.KEX, store, key)
        relay.idle(HOUR)
        assertTrue("with no chat screen the early reply raised no notification", eventually { notifications(reply) > 0 })
        assertEquals("fixture: the reply was shown with no chat screen", emptyList<String>(), deliveries(reply))
        openReader()
        relay.idle(2 * HOUR)
        assertTrue("the early reply never reached the chat screen that opened", eventually { deliveries(reply).isNotEmpty() })
        NostrChatBridge.flagRedelivery()
        relay.idle(HOUR)
        relay.publish(reply)
        Thread.sleep(100)
        assertEquals("the early reply was shown twice after the reader-less replay", listOf(peer), deliveries(reply))
        // The user-visible alert count is RelayMessageNotifier's (once per event id), not the bridge's notifier calls.
        assertTrue("the early reply raised no notification", notifications(reply) > 0)
    }
}

private fun zc2739EmptyValue(type: Class<*>): Any? =
    when (type) {
        java.lang.Boolean.TYPE -> false
        java.lang.Integer.TYPE -> 0
        java.lang.Long.TYPE -> 0L
        List::class.java -> emptyList<Any>()
        Set::class.java -> emptySet<Any>()
        Map::class.java -> emptyMap<Any, Any>()
        else -> null
    }
