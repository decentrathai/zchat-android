package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.model.ChatMessage
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus

/**
 * ZC-2798 (owner test 24 Nov, O14): copies of one message are one row, and a repeated id never crashes a chat screen. The
 * screens key their LazyColumn rows by [lazyKeys] (a repeat of an id gets its own key), and every list they draw goes
 * through [unique].
 *
 * - Copies of one message (same id, direction, contact, text, file and request amount, ZC-2829) are one row: the stored
 *   or confirmed copy wins over a live or pending one (mined, then on chain, then settled, then the first listed), at the
 *   place of the first copy.
 * - Two different messages that share an id are both kept, each under its REAL id (ZC-2820): every action (Pay, a
 *   reaction, Delete, Retry) runs under the id the contact knows. The screens key their rows by [lazyKeys], never by id.
 */
internal object RowIds {
    private const val DUPLICATE_SEPARATOR = "#"

    fun unique(rows: List<ChatMessage>): List<ChatMessage> {
        if (rows.size < 2) return rows
        val seen = HashSet<String>(rows.size)
        if (rows.all { seen.add(it.id) }) return rows
        val out = ArrayList<ChatMessage>(rows.size)
        // ZC-2829: the kept rows' places by id, so a long chat is not scanned once per row.
        val placesById = HashMap<String, MutableList<Int>>(rows.size)
        for (row in rows) {
            // ZC-2820: a copy merges into the kept row of the same message; a different message stays, under its real id.
            val places = placesById.getOrPut(row.id) { ArrayList(1) }
            val at = places.firstOrNull { sameMessage(out[it], row) }
            if (at == null) {
                places += out.size
                out += row
            } else if (rank(row) > rank(out[at])) {
                out[at] = row
            }
        }
        return out
    }

    /**
     * The last guard of a chat screen's list (ZC-2798): one key per row, never a dropped row. A row keeps its id as its
     * key; a repeat of an id (and the screen's own item keys in [reserved]) gets `<id>#k<n>`. The rows are not changed.
     */
    fun lazyKeys(
        rows: List<ChatMessage>,
        reserved: Set<String> = emptySet(),
    ): List<String> {
        val used = HashSet<String>(reserved)
        return rows.map { row ->
            if (used.add(row.id)) {
                row.id
            } else {
                var n = 2
                while ("${row.id}${DUPLICATE_SEPARATOR}k$n" in used) n++
                "${row.id}${DUPLICATE_SEPARATOR}k$n".also { used += it }
            }
        }
    }

    private fun sameMessage(
        a: ChatMessage,
        b: ChatMessage,
    ): Boolean =
        a.isOutgoing == b.isOutgoing &&
            a.peerAddress == b.peerAddress &&
            a.text == b.text &&
            a.fileHash == b.fileHash &&
            // ZC-2829: two requests with one text but different amounts are two requests, never one row.
            a.paymentRequest?.amountZatoshi == b.paymentRequest?.amountZatoshi

    /** Stored or confirmed beats live or pending: mined, then on chain, then settled (not pending, not drawn early). */
    private fun rank(m: ChatMessage): Int =
        (if (m.minedHeight != null) 4 else 0) +
            (if (m.txId != null) 2 else 0) +
            (if (!m.isPending && !m.optimistic) 1 else 0)

    /**
     * ZC-2798: re-key the row [fromId] to [toId] with [resolve]. The row is the first under [fromId] that is the same
     * message as [target] (any row under [fromId] when [target] is null); every other row, also another message under
     * [fromId], is left as it is (ZC-2829). When another row already holds [toId]:
     * - it is the user's own copy of the same message (outgoing, same contact, text, file and request amount): that row
     *   is resolved and the [fromId] row leaves, so no second row. A delivered row never turns FAILED (ZC-2820).
     * - anything else (an incoming row, another message): both rows stay, the [fromId] row resolved under its own id, so
     *   no row is hidden and no two rows (nor two stored rows) share an id (ZC-2820).
     */
    fun rekey(
        rows: List<ChatMessage>,
        fromId: String,
        toId: String,
        target: ChatMessage? = null,
        resolve: (ChatMessage) -> ChatMessage,
    ): List<ChatMessage> = rekeyed(rows, fromId, toId, target, resolve).rows

    /** [rekey]'s rows, and the resolved row (null when no row is the target): its id and status are what to store. */
    class Rekeyed(
        val rows: List<ChatMessage>,
        val resolved: ChatMessage?,
    )

    fun rekeyed(
        rows: List<ChatMessage>,
        fromId: String,
        toId: String,
        target: ChatMessage? = null,
        resolve: (ChatMessage) -> ChatMessage,
    ): Rekeyed {
        // ZC-2829: only this row is resolved or dropped, never another message that shares [fromId].
        val ownAt = rows.indexOfFirst { it.id == fromId && (target == null || ownCopyShape(it, target)) }
        if (ownAt < 0) return Rekeyed(rows, null)
        val own = rows[ownAt]
        val heldAt = if (toId == fromId) -1 else rows.indexOfFirst { it.id == toId && ownCopy(it, own) }
        if (heldAt >= 0) {
            val held = rows[heldAt]
            val merged = neverDowngrade(held, resolve(held).copy(id = toId))
            val out = rows.mapIndexedNotNull { i, m -> if (i == heldAt) merged else m.takeUnless { i == ownAt } }
            return Rekeyed(out, merged)
        }
        val targetId = if (toId != fromId && rows.any { it.id == toId }) fromId else toId
        val resolved = resolve(own).copy(id = targetId)
        val out = rows.mapIndexed { i, m -> if (i == ownAt) resolved else m }
        return Rekeyed(out, resolved)
    }

    /**
     * ZC-2820: [rows] hold two different messages under [id] (not copies of one: another direction, contact, text, file
     * or request amount). An action names its row by id only, so it could act on the other message.
     */
    fun ambiguous(
        rows: List<ChatMessage>,
        id: String,
    ): Boolean {
        val held = rows.filter { it.id == id }
        if (held.size < 2) return false
        val first = held.first()
        return held.any { !ownCopyShape(it, first) }
    }

    /** ZC-2820: [ambiguous] among the payment requests under [id]: a fulfil could mark the other request paid. */
    fun ambiguousRequest(
        rows: List<ChatMessage>,
        id: String,
    ): Boolean = ambiguous(rows.filter { it.paymentRequest != null }, id)

    private fun ownCopy(
        held: ChatMessage,
        own: ChatMessage,
    ): Boolean = held.isOutgoing && ownCopyShape(held, own)

    private fun ownCopyShape(
        a: ChatMessage,
        b: ChatMessage,
    ): Boolean = sameMessage(a, b)

    /** ZC-2820: a merge never turns a delivered row (not pending, not FAILED) into FAILED. */
    private fun neverDowngrade(
        before: ChatMessage,
        after: ChatMessage,
    ): ChatMessage =
        if (after.status == MessageStatus.FAILED && before.status != MessageStatus.FAILED && !before.isPending) {
            after.copy(isPending = false, status = before.status, failureReason = before.failureReason)
        } else {
            after
        }
}
