package co.electriccoin.zcash.ui.service

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.nostr.NostrInboxManager
import co.electriccoin.zcash.ui.nostr.NostrRelayPool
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Collections
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * ZC-2755 (2.13.2; Fable review of 69f7cc88e, normal finding 1). Round 4 of ZC-2728 (ZC-2746) lets a re-fetched early
 * reply through NostrChatBridge.alreadyHandled when its wrap is at or below the seen list's floor and its key was bound
 * since the floor last rose: the chat shows it. But the service's real RelayMessageNotifier repeats the floor check
 * (RelayMessageNotifier.onInbound, prefs.hasSeenNostrEvent(eventId, wrapCreatedAtSec)), which is true below the floor,
 * so the user gets the message in the chat and no notification. The round-4 RED
 * (ReFetchedEarlyReplySurvivesTheSeenFloorAndAReconnectTest) registered a stub notifier, so it never saw this.
 *
 * Composition as SyncForegroundService builds it (SyncForegroundService.kt, "R9-6 (REVIEW_R8 F6)"): the real
 * RelayMessageNotifier over the real ZchatPreferencesImpl ([realPreferences], its NostrSeenLedger with its prune and
 * floor), registered with NostrChatBridge.registerChatNotifier, `deliver` collecting the alerts postChatAlert would
 * post, the app in the background. The relay pool is left out: the re-fetched copy goes straight to
 * NostrChatBridge.dispatch, as the pool hands it. A chat reader marks each delivered message seen by id, as
 * ChatViewModel.observeNostrInbound does. The floor is raised as the round-4 floor scene does it (260 handled wraps,
 * the line at now − 49 h, one more handled wrap runs the prune). All keys, ids and addresses are synthetic.
 *
 * Wanted: the recovered reply raises exactly one notification. Guards (green today, must stay green): an
 * already-handled wrap still in the seen list raises none; a stranger's wrap raises none; a second copy of the same
 * wrap raises no second notification.
 */
class RecoveredEarlyReplyRaisesItsNotificationTest {
    private companion object {
        const val HOUR = 3_600L
        const val MINUTE = 60L
        const val FAR_FUTURE = Long.MAX_VALUE / 4
        val serial = AtomicInteger(0)
    }

    private val run = "${serial.incrementAndGet()}-${UUID.randomUUID().toString().take(8)}"
    private val now = System.currentTimeMillis() / 1000
    private val prefs: ZchatPreferencesImpl = realPreferences().first.also(::installSelfAddressRegistry)
    private val collector = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var reader: Job? = null
    private val delivered: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val alerts: MutableList<ChatAlert> = Collections.synchronizedList(mutableListOf())

    @Before
    fun setUp() {
        drainTheBridge()
        // SyncForegroundService: RelayMessageNotifier(prefs, isInForeground, deliver = postChatAlert), registered as the
        // bridge's chat notifier. In the background, so each alert is a system notification.
        val relayNotifier =
            RelayMessageNotifier(
                prefs = prefs,
                isInForeground = { false },
                deliver = { alert -> alerts += alert },
            )
        NostrChatBridge.registerChatNotifier { chat -> relayNotifier.onInbound(chat) }
        openReader()
    }

    @After
    fun tearDown() {
        NostrChatBridge.unregisterChatNotifier()
        runBlocking { reader?.cancelAndJoin() }
        collector.cancel()
        drainTheBridge()
    }

    // ---- fixture ----

    private fun drainTheBridge() =
        runBlocking {
            val drain =
                CoroutineScope(Dispatchers.Default).launch(start = CoroutineStart.UNDISPATCHED) {
                    NostrChatBridge.inbound.collect { }
                }
            awaitTrue(3_000) { NostrChatBridge.consumePendingRedelivery() || NostrChatBridge.isRelayBacklogSettled() }
            awaitTrue(3_000) { !NostrChatBridge.consumePendingRedelivery() && NostrChatBridge.isRelayBacklogSettled() }
            drain.cancelAndJoin()
            NostrChatBridge.lowestUnhandledWrapSec(FAR_FUTURE)
        }

    private suspend fun awaitTrue(
        timeoutMs: Long,
        check: () -> Boolean,
    ): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (check()) return true
            delay(20)
        }
        return check()
    }

    private fun eventually(check: () -> Boolean): Boolean = runBlocking { awaitTrue(3_000, check) }

    private fun openReader() {
        reader =
            collector.launch(start = CoroutineStart.UNDISPATCHED) {
                NostrChatBridge.inboundReader.collect {
                    delivered += it.eventId
                    // ChatViewModel.observeNostrInbound: the receipt mark, by id only.
                    prefs.markNostrEventSeen(it.eventId)
                }
            }
        assertTrue("fixture: the chat reader did not subscribe", eventually { readerCount() > 0 })
    }

    private fun readerCount(): Int =
        (
            NostrChatBridge::class.java
                .getDeclaredField("_inbound")
                .apply { isAccessible = true }
                .get(NostrChatBridge) as kotlinx.coroutines.flow.MutableSharedFlow<*>
        ).subscriptionCount.value

    private fun hex(tag: String): String {
        val random = UUID.randomUUID().toString().replace("-", "")
        return (tag + run.replace("-", "") + random).padEnd(64, '0').take(64)
    }

    private fun dm(
        from: String,
        name: String,
        wrapAt: Long,
        createdAt: Long,
    ) = NostrInboxManager.InboundDm(
        senderPubkeyHex = from,
        content = "synthetic reply $name",
        createdAtSec = createdAt,
        eventId = "zc2755-$run-$name",
        rumorId = "r-zc2755-$run-$name",
        wrapCreatedAtSec = wrapAt,
    )

    private fun bind(
        peer: String,
        key: String,
    ) {
        assertEquals("fixture: the relay key was not bound", NostrBindResult.BOUND, prefs.bindPeerNostrKey(peer, key, null).result)
    }

    private fun deliveries(m: NostrInboxManager.InboundDm): Int = synchronized(delivered) { delivered.count { it == m.eventId } }

    private fun notifications(m: NostrInboxManager.InboundDm): Int =
        synchronized(alerts) { alerts.count { it is ChatAlert.SystemNotification && it.key == "nostr:${m.eventId}" } }

    private class Scene(
        val reply: NostrInboxManager.InboundDm,
        val key: String,
        val peer: String,
    )

    /**
     * The reply came 50 h ago, back-dated 39 h (wrap now − 89 h), from a key nothing named. Meanwhile a contact's 260
     * wraps were handled (20 in the hour after the reply, 240 later); the line climbed to now − 49 h; one more handled
     * wrap ran the prune and raised the floor above the reply's wrap. Then the reply's key is bound
     * (bindPeerNostrKey -> NostrChatBridge.noteRelayKeyBound records the floor), and the re-fetch brings the reply.
     */
    private fun floorScene(): Scene {
        val contact = "usynthetic2755contact$run"
        bind(contact, hex("c"))
        (0 until 260).forEach { i ->
            val at = if (i < 20) now - 50 * HOUR + i * MINUTE else now - 49 * HOUR + 10 * MINUTE + (i - 20) * 10 * MINUTE
            prefs.markNostrEventSeen("zc2755-$run-handled-$i", at)
        }
        val line = now - 49 * HOUR - MINUTE
        NostrRelayPool.DEFAULT_RELAYS.forEach { prefs.advanceNostrRelaySince(it, line) }
        assertEquals("fixture: the line did not rise", line, prefs.getNostrRelaySince(NostrRelayPool.OWN_RELAY))
        prefs.markNostrEventSeen("zc2755-$run-handled-260")
        val key = hex("e")
        val reply = dm(key, "floor-reply", wrapAt = now - 89 * HOUR, createdAt = now - 50 * HOUR)
        assertTrue(
            "fixture: no prune pass raised the seen floor to the reply's wrap (floor=${prefs.nostrSeenFloorSec()}, " +
                "wrap=${reply.wrapCreatedAtSec})",
            prefs.nostrSeenFloorSec() >= reply.wrapCreatedAtSec,
        )
        assertTrue("fixture: the reply's id is in the seen list", !prefs.hasSeenNostrEvent(reply.eventId))
        val peer = "usynthetic2755peer$run"
        bind(peer, key)
        return Scene(reply, key, peer)
    }

    // ---- ZC-2755 ----

    @Test
    fun `ZC-2755 - a re-fetched early reply below the seen floor from a just-bound contact raises exactly one notification`() {
        val s = floorScene()
        NostrChatBridge.dispatch(s.reply, prefs)
        assertTrue(
            "fixture: the round-4 exemption did not deliver the re-fetched reply to the chat",
            eventually { deliveries(s.reply) == 1 },
        )
        runBlocking { delay(200) }
        assertEquals(
            "the recovered early reply was shown in the chat but raised no notification: RelayMessageNotifier repeats " +
                "hasSeenNostrEvent(id, wrap ${s.reply.wrapCreatedAtSec}), true at or below the seen floor " +
                "${prefs.nostrSeenFloorSec()}, though the bridge let the wrap through as never handled",
            1,
            notifications(s.reply),
        )
    }

    // ---- guards (green on HEAD; must stay green) ----

    @Test
    fun `guard - a fresh message from the just-bound contact above the floor notifies once`() {
        val s = floorScene()
        val fresh = dm(s.key, "fresh", wrapAt = now - 3 * HOUR, createdAt = now - MINUTE)
        NostrChatBridge.dispatch(fresh, prefs)
        assertTrue("fixture: the fresh message was not delivered", eventually { deliveries(fresh) == 1 })
        assertTrue("a fresh message from a bound contact raised no notification", eventually { notifications(fresh) == 1 })
    }

    @Test
    fun `guard - an already-handled wrap from the just-bound contact still in the seen list raises no notification`() {
        val s = floorScene()
        val handled = dm(s.key, "handled-below-floor", wrapAt = now - 88 * HOUR, createdAt = now - 49 * HOUR)
        prefs.markNostrEventSeen(handled.eventId)
        NostrChatBridge.dispatch(handled, prefs)
        runBlocking { delay(300) }
        assertEquals("an already-handled wrap was shown again", 0, deliveries(handled))
        assertEquals("an already-handled wrap raised a notification", 0, notifications(handled))
    }

    @Test
    fun `guard - a stranger's below-floor wrap raises no notification`() {
        floorScene()
        val stranger = dm(hex("9"), "stranger", wrapAt = now - 89 * HOUR, createdAt = now - 50 * HOUR)
        NostrChatBridge.dispatch(stranger, prefs)
        runBlocking { delay(300) }
        assertEquals("a wrap from a key never bound was shown", 0, deliveries(stranger))
        assertEquals("a wrap from a key never bound raised a notification", 0, notifications(stranger))
    }

    @Test
    fun `guard - a second copy of the recovered reply raises no second notification`() {
        val s = floorScene()
        NostrChatBridge.dispatch(s.reply, prefs)
        assertTrue("fixture: the reply was not delivered", eventually { deliveries(s.reply) == 1 })
        assertTrue("fixture: the reader did not mark the reply seen", eventually { prefs.hasSeenNostrEvent(s.reply.eventId) })
        NostrChatBridge.dispatch(s.reply, prefs)
        runBlocking { delay(300) }
        assertEquals("the second copy of the reply was shown again", 1, deliveries(s.reply))
        assertTrue(
            "the second copy of the reply raised a second notification (${notifications(s.reply)})",
            notifications(s.reply) <= 1,
        )
    }
}

/** [realPreferences] leaves the self-address registry unset; bindPeerNostrKey asks it (isSelfAddress), as on a phone. */
private fun installSelfAddressRegistry(prefs: ZchatPreferencesImpl) {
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
