package co.electriccoin.zcash.ui.screen.ai

import co.electriccoin.zcash.ui.common.model.SubmitResult
import co.electriccoin.zcash.ui.screen.chat.model.ZMSGConstants

/**
 * ZC-2355: what the send flow writes down after an AI top-up send, so Top-up history shows it before the server credits
 * it ([AiPreferences.recordPendingTopup]).
 *
 * Only a payment with the top-up memo ([ZMSGConstants.AI_TOPUP_MEMO_PREFIX]) counts, and only a submit the network
 * accepted whole, with one transaction id: a failure, a partial send or one whose outcome is unknown records nothing
 * (money-path rule 4: the app does not say "sent" for a payment it cannot show was accepted). Such a send that lands
 * anyway shows up in Top-up history once the server credits it.
 */
object AiTopupSendRecord {
    /** The transaction id to record for this send, or null when nothing is recorded. */
    fun txIdToRecord(
        memo: String,
        amountZatoshi: Long,
        result: SubmitResult,
    ): String? {
        if (!memo.startsWith(ZMSGConstants.AI_TOPUP_MEMO_PREFIX) || amountZatoshi <= 0L) return null
        val accepted = result as? SubmitResult.Success ?: return null
        return accepted.txIds.singleOrNull()?.takeIf { it.isNotBlank() }
    }
}
