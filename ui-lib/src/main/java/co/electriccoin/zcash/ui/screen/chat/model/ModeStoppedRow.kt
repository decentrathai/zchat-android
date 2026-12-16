package co.electriccoin.zcash.ui.screen.chat.model

import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptState
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences

/**
 * ZC-2804 (owner test 24 Nov, O5/O7; Fable lane-3-lite critique, required changes 4 and 5) — the text of a row that waited
 * for its funds and was stopped because the chat left the mode its price was accepted in.
 *
 * [ChatSendCopy.MODE_STOPPED_NOTHING_PAID] ("nothing was paid", send it again as a new message free over the relays, delete
 * this row) only when the row re-read from the store after the stop was written proves all of it:
 * - it was read, is this peer's outgoing row, is FAILED and not pending (or still the never-submitted queue state), and its
 *   submit was tracked (an untracked on-chain row may have gone out);
 * - no submit marker, no txid and no superseded txid (as `shieldedLinkRowNeverSubmitted`, the Retry check and
 *   `carriesSendAttempt`);
 * - its run paid no setup ([setupPaidInRun], from `rowsWithKexPaid` and, after a restart, a KEX paid record or ledger entry
 *   from the row's time on (ZC-2824), and none of the three setup-paid reasons stored);
 * - a bundle row's set was read and every entry is NOT_SENT;
 * - (app-texts rule 2) the chat is in a relay mode with the contact's relay key bound ([relayReady]), so the new send the
 *   text names is free.
 * Otherwise today's text, [ChatSendCopy.RETRY_MODE_CHANGED].
 */
object ModeStoppedRow {
    private val setupPaidReasons =
        setOf(
            ChatSendCopy.FAILED_BUILD_TOO_LONG_KEX_PAID,
            ChatSendCopy.FAILED_FUNDS_CONFIRMING_SETUP_PAID,
            ChatSendCopy.ACCEPT_FIRST_NOT_SENT_SETUP_PAID,
        )

    @Suppress("ComplexCondition", "ReturnCount")
    fun reason(
        row: ZchatPreferences.PendingMessageData?,
        peerAddress: String,
        setupPaidInRun: Boolean,
        bundleSetStates: List<SendAttemptState>?,
        relayReady: Boolean,
    ): String {
        if (row == null || row.peerAddress != peerAddress || !row.isOutgoing || !row.submitTracked) {
            return ChatSendCopy.RETRY_MODE_CHANGED
        }
        val neverSubmittedQueue = row.isPending && (row.status == null || row.status == MessageStatus.SENDING.name)
        val failedAtRest = !row.isPending && row.status == MessageStatus.FAILED.name
        if (!neverSubmittedQueue && !failedAtRest) return ChatSendCopy.RETRY_MODE_CHANGED
        if (row.submitStartedAtMillis != null || row.submittedTxIds.isNotEmpty() || row.supersededTxIds.isNotEmpty()) {
            return ChatSendCopy.RETRY_MODE_CHANGED
        }
        if (setupPaidInRun || row.failureReason in setupPaidReasons) return ChatSendCopy.RETRY_MODE_CHANGED
        if (row.firstContactBundle != null &&
            (bundleSetStates.isNullOrEmpty() || bundleSetStates.any { it != SendAttemptState.NOT_SENT })
        ) {
            return ChatSendCopy.RETRY_MODE_CHANGED
        }
        if (!relayReady) return ChatSendCopy.RETRY_MODE_CHANGED
        return ChatSendCopy.MODE_STOPPED_NOTHING_PAID
    }
}
