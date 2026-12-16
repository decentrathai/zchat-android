package co.electriccoin.zcash.ui.nostr

import android.util.Log
import java.util.concurrent.ConcurrentHashMap

/**
 * KI-24 part B — where each relay's inbox subscription may start (the NIP-01 `since` of its REQ). [NostrRelayPool]
 * asks [sinceFor] each time it builds a REQ for a relay, and reports each end of stored events ([onEose]).
 */
interface RelaySinceStore {
    /** The `since` (seconds) the next REQ to [relayUrl] carries, or null for none (the relay replays all it holds). */
    fun sinceFor(relayUrl: String): Long?

    /** The subscription on [relayUrl] reached the end of the stored events (EOSE) at [eoseWallSec]. */
    fun onEose(
        relayUrl: String,
        eoseWallSec: Long,
    )

    /**
     * RELAY-HEALTH: [relayUrl] was just swapped in; its first REQ may start at [sinceSec] (the seen list's floor + 1:
     * every wrap at or below the floor counts as seen anyway). A stored value only rises. Default: nothing.
     */
    fun seed(
        relayUrl: String,
        sinceSec: Long,
    ) = Unit

    /**
     * ZC-2747, ZC-2749: the `since` of the REQ [reqId] that asks [relayUrl] for the pool subscription [subscription] (the
     * same key for every REQ of one subscription), and whether it lies below the stored line (the pool then clears its
     * dedup before the REQ goes out, so a copy it passed before is delivered again). Default: [sinceFor], not lowered.
     */
    fun reqSince(
        relayUrl: String,
        subscription: String,
        reqId: String,
    ): ReqSince = ReqSince(sinceFor(relayUrl), lowered = false)

    /** ZC-2749: the REQ [reqId] on [relayUrl] reached the end of the stored events. Default: [onEose]. */
    fun onEose(
        relayUrl: String,
        reqId: String,
        eoseWallSec: Long,
    ) = onEose(relayUrl, eoseWallSec)
}

/** ZC-2747: what [RelaySinceStore.reqSince] answers: the REQ's `since` (null: none) and whether it is the lowered one. */
data class ReqSince(
    val sinceSec: Long?,
    val lowered: Boolean,
)

/**
 * KI-24 part B — the per-relay `since` line.
 *
 * Without it the inbox asks every relay for everything addressed to us, on every fresh subscription, and only the
 * bounded seen list stops old events. With it each relay is asked only from a point it has already served in full,
 * minus the NIP-59 jitter: a gift-wrap's created_at is back-dated by up to 48 h, so a wrap stored after that point may
 * carry a time up to 48 h before it. The point is EOSE wall time − 49 h ([MARGIN_SEC]).
 *
 * The line must never pass a message this app received but has not handled yet, or a restart would never get it
 * back: the relay replay is the only copy of a message no chat screen took (T1b-2: NostrChatBridge holds such messages
 * in memory and drops the oldest when full, and the watchdog then asks for a replay). So:
 *  - an EOSE while [isBacklogSettled] is false (a message held, one dropped and waiting for redelivery, or one still
 *    between the socket and the bridge) moves nothing, and forgets the earlier candidate;
 *  - a settled EOSE does not move the line to its own point at once. It keeps that point as a candidate, and the
 *    NEXT settled EOSE on the same relay stores the earlier candidate. The events that arrived before the first EOSE
 *    have by then gone through the whole path (the watchdog re-subscribes every two minutes when idle);
 *  - the stored value only rises and is never above now − 49 h ([Persistence.advance] enforces both);
 *  - the stored value is never above the lowest wrap time of a message handed to a chat screen's reader that no reader
 *    has handled and marked seen yet ([lowestUnhandledWrapSec], NostrChatBridge.lowestUnhandledWrapSec): a reader
 *    cancelled before it read a message, an unattributed ZBOOT, a group invite unmarked to handle later (fixup
 *    G-KI24-4). A relay keeps a wrap AT its `since`, so the line may stand at that wrap time;
 *  - a candidate from another wallet is never stored ([Persistence.scope]).
 * A relay with no stored value gets no `since` (the first run behaves as before).
 *
 * ZC-2739: a relay key newly bound to a contact ([boundKeyGeneration], NostrChatBridge.noteRelayKeyBound) lowers the next
 * REQ to each relay once, to now − [BOUND_KEY_REFETCH_SEC] (everything a relay still keeps that dispatch would take): a
 * reply from that key that came before the binding may carry a wrap time far below the stored line (back-dated up to
 * 48 h, and the binding may come hours or days later), and the redelivery the binding asks would otherwise start above
 * it. The lowering is done for a relay only once a REQ that carried it reached its end of stored events AND no relay
 * copy was dropped on the way to the chat ([droppedRelayCopies]) by the next REQ: a REQ that failed, or a copy dropped
 * for a redelivery, asks it again (Grok G2). Bindings before this line was made are not re-fetched by it. In memory only:
 * the stored line is unchanged.
 *
 * ZC-2747, ZC-2749, ZC-2750 (round 4): through [reqSince] the lowering is tied to one pool subscription and one REQ id at a
 * time per relay: only the EOSE of that very REQ answers it (an EOSE of another subscription, or of an earlier REQ, does
 * not), each subscription is done on its own, and the pool clears its dedup whenever it sends a lowered REQ (a reconnect's
 * replay or a re-subscribe after CLOSED takes the lowering as well as the watchdog's redelivery). One binding generation
 * costs a relay at most [MAX_LOWERED_REQS] lowered REQs, counting retries after drops and REQs never answered; after
 * that the relay is asked from its stored line.
 */
class RelaySinceLine(
    private val persistence: Persistence,
    private val isBacklogSettled: () -> Boolean,
    private val nowSec: () -> Long = { System.currentTimeMillis() / 1000 },
    private val lowestUnhandledWrapSec: (nowSec: Long) -> Long? = { null },
) : RelaySinceStore {
    /** Where the line is kept (the "zchat_nostr_seen" file, with the seen list, so a wipe or a wallet move takes both). */
    interface Persistence {
        fun get(relayUrl: String): Long?

        /** Stores [sinceSec] for [relayUrl] if it is higher than the stored value and not above now − 49 h. */
        fun advance(
            relayUrl: String,
            sinceSec: Long,
        ): Boolean

        /** Changes whenever the wallet's stores are swapped (ZchatPreferences.walletScopeGeneration). */
        fun scope(): Long
    }

    private data class Candidate(
        val sinceSec: Long,
        val scope: Long,
    )

    private val candidates = ConcurrentHashMap<String, Candidate>()

    /**
     * ZC-2739: the lowered REQ [reqId] (null: asked through [sinceFor], answered by any EOSE of the relay) for the pool
     * subscription [subscription], with [droppedAtAsk] copies dropped at the time.
     */
    private class Asked(
        val subscription: String,
        val reqId: String?,
        val droppedAtAsk: Long?,
        val askedAtSec: Long,
    ) {
        @Volatile var answered = false
    }

    /** ZC-2749, ZC-2750: one relay's re-fetch for bindings up to [generation]: the REQ out, the subscriptions done, the cost. */
    private class Refetch(
        val generation: Long,
    ) {
        var asked: Asked? = null
        val done = HashSet<String>()
        var lowered = 0
    }

    // ZC-2739: read from the bridge (not constructor parameters: tests find the four-parameter constructor by reflection).
    private val boundKeyGeneration: () -> Long = { NostrChatBridge.boundKeyGeneration() }
    private val droppedRelayCopies: () -> Long = { NostrChatBridge.droppedRelayCopies() }
    private val boundKeysFrom = runCatching { boundKeyGeneration() }.getOrDefault(0L)
    private val refetching = ConcurrentHashMap<String, Refetch>()
    private val refetchedTo = ConcurrentHashMap<String, Long>()

    override fun sinceFor(relayUrl: String): Long? = since(relayUrl, PLAIN_SUBSCRIPTION, null).sinceSec

    override fun reqSince(
        relayUrl: String,
        subscription: String,
        reqId: String,
    ): ReqSince = since(relayUrl, subscription, reqId)

    private fun since(
        relayUrl: String,
        subscription: String,
        reqId: String?,
    ): ReqSince {
        val stored = runCatching { persistence.get(relayUrl) }.getOrNull() ?: return ReqSince(null, lowered = false)
        val asStored = ReqSince(stored, lowered = false)
        val generation = runCatching { boundKeyGeneration() }.getOrDefault(boundKeysFrom)
        if (generation <= (refetchedTo[relayUrl] ?: boundKeysFrom)) return asStored
        val dropped = runCatching { droppedRelayCopies() }.getOrNull()
        val floor = maxOf(1L, nowSec() - BOUND_KEY_REFETCH_SEC)
        if (floor >= stored) {
            refetchedTo.merge(relayUrl, generation, ::maxOf)
            refetching.remove(relayUrl)
            return asStored
        }
        val refetch =
            synchronized(refetching) {
                val current = refetching[relayUrl]
                // A newer binding asks the same window again: its own count, with nothing done yet.
                if (current != null && current.generation >= generation) current else Refetch(generation).also { refetching[relayUrl] = it }
            }
        synchronized(refetch) {
            val asked = refetch.asked
            if (asked != null && asked.answered) {
                // Done only if no relay copy was dropped on the way to the chat meanwhile; else that subscription asks again.
                if (dropped != null && asked.droppedAtAsk == dropped) refetch.done += asked.subscription
                refetch.asked = null
            }
            if (subscription in refetch.done) return asStored
            val pending = refetch.asked
            // ZC-2749: one lowered REQ at a time per relay; a new REQ of the same subscription replaces one that died, and one
            // unanswered for [PENDING_DEAD_SEC] (its subscription may be gone) no longer holds the others back.
            if (pending != null && pending.subscription != subscription && nowSec() - pending.askedAtSec < PENDING_DEAD_SEC) {
                return asStored
            }
            // ZC-2750: the cap counts every lowered REQ of this generation, answered or not.
            if (refetch.lowered >= MAX_LOWERED_REQS) {
                if (pending != null) refetch.asked = null
                Log.d(TAG, "since line for $relayUrl: the re-fetch for a new binding used its $MAX_LOWERED_REQS REQs, stored line")
                return asStored
            }
            refetch.lowered++
            refetch.asked = Asked(subscription, reqId, dropped, nowSec())
        }
        Log.d(TAG, "since line for $relayUrl lowered to $floor for one REQ: a relay key was newly bound")
        return ReqSince(floor, lowered = true)
    }

    // RELAY-HEALTH: Persistence.advance only raises the value and never stores above now − 49 h.
    override fun seed(
        relayUrl: String,
        sinceSec: Long,
    ) {
        val stored = runCatching { persistence.advance(relayUrl, sinceSec) }.getOrDefault(false)
        if (stored) Log.d(TAG, "since line for $relayUrl seeded at $sinceSec (the seen list's floor + 1)")
    }

    // ZC-2749: only the EOSE of the lowered REQ itself answers it.
    override fun onEose(
        relayUrl: String,
        reqId: String,
        eoseWallSec: Long,
    ) {
        refetching[relayUrl]?.let { refetch -> synchronized(refetch) { refetch.asked?.takeIf { it.reqId == reqId }?.answered = true } }
        moveLine(relayUrl, eoseWallSec)
    }

    // Asked through [sinceFor] (no REQ id known): any EOSE of the relay answers a lowered REQ asked that way.
    override fun onEose(
        relayUrl: String,
        eoseWallSec: Long,
    ) {
        refetching[relayUrl]?.let { refetch -> synchronized(refetch) { refetch.asked?.takeIf { it.reqId == null }?.answered = true } }
        moveLine(relayUrl, eoseWallSec)
    }

    private fun moveLine(
        relayUrl: String,
        eoseWallSec: Long,
    ) {
        val settled = runCatching { isBacklogSettled() }.getOrDefault(false)
        if (!settled) {
            if (candidates.remove(relayUrl) != null) {
                Log.d(TAG, "since line for $relayUrl held: a relay message is not handled yet")
            }
            return
        }
        val now = nowSec()
        val scope = runCatching { persistence.scope() }.getOrDefault(Long.MIN_VALUE)
        val point = minOf(eoseWallSec, now) - MARGIN_SEC
        val earlier = candidates.put(relayUrl, Candidate(point, scope)) ?: return
        if (earlier.scope != scope) return
        // G-KI24-4: never past a message a reader was handed but has not handled (unknown: the line stays).
        val unhandled = runCatching { lowestUnhandledWrapSec(now) }.getOrElse { return } ?: Long.MAX_VALUE
        val proposed = minOf(earlier.sinceSec, now - MARGIN_SEC, unhandled)
        val stored = runCatching { persistence.advance(relayUrl, proposed) }.getOrDefault(false)
        if (stored) Log.d(TAG, "since line for $relayUrl moved to $proposed")
    }

    companion object {
        private const val TAG = "NostrSince"

        /** The 48 h NIP-59 jitter (Nip17.JITTER_WINDOW_SEC) plus one hour. */
        const val MARGIN_SEC = 49L * 60 * 60

        /**
         * ZC-2739: how far back the REQ after a new binding asks: 30 days (dispatch's window, about what a relay keeps)
         * plus the 49 h margin, the same limit as NostrChatBridge's unhandled list.
         */
        const val BOUND_KEY_REFETCH_SEC = 30L * 24 * 60 * 60 + MARGIN_SEC

        /** ZC-2750 (Grok K2): lowered REQs one binding generation may cost a relay (the REQ, a retry after a failure, one more). */
        const val MAX_LOWERED_REQS = 3

        /** ZC-2749: a lowered REQ unanswered this long (one watchdog tick) no longer holds back another subscription's. */
        private const val PENDING_DEAD_SEC = 120L

        /** The subscription key of a REQ asked through [sinceFor] (callers that name no subscription). */
        private const val PLAIN_SUBSCRIPTION = ""

        /**
         * The rule a [Persistence] applies: the value to store for a relay holding [stored] when [proposed] comes in,
         * or null to keep [stored]. The line only rises, and never above now − 49 h.
         */
        fun nextStored(
            stored: Long?,
            proposed: Long,
            nowSec: Long,
        ): Long? {
            val capped = minOf(proposed, nowSec - MARGIN_SEC)
            return if (capped > 0 && (stored == null || capped > stored)) capped else null
        }
    }
}
