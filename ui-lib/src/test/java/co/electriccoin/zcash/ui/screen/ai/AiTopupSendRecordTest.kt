package co.electriccoin.zcash.ui.screen.ai

import co.electriccoin.zcash.ui.common.model.SubmitResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * ZC-2355 (money-path rule 4): the send flow writes down a pending AI top-up only for a top-up memo and only for a submit
 * the network accepted whole, with one transaction id. A failure, a partial send or an unknown outcome records nothing.
 * Transaction ids and memos are synthetic.
 */
class AiTopupSendRecordTest {
    @Test
    fun `an accepted top-up send is recorded under its one transaction id`() {
        assertEquals(TXID, AiTopupSendRecord.txIdToRecord(TOPUP_MEMO, ZATOSHI, SubmitResult.Success(listOf(TXID))))
    }

    @Test
    fun `a send that was not accepted whole records nothing`() {
        val notAccepted =
            listOf(
                SubmitResult.Failure(listOf(TXID), code = 1, description = "synthetic refusal"),
                SubmitResult.GrpcFailure(listOf(TXID)),
                SubmitResult.Partial(listOf(TXID, OTHER_TXID), listOf("ok", "refused")),
                SubmitResult.SentUnconfirmed(listOf(TXID), description = null),
                SubmitResult.Success(emptyList()),
                SubmitResult.Success(listOf(TXID, OTHER_TXID)),
            )
        notAccepted.forEach { result -> assertNull("recorded for $result", AiTopupSendRecord.txIdToRecord(TOPUP_MEMO, ZATOSHI, result)) }
    }

    @Test
    fun `a payment without the top-up memo, or of no amount, records nothing`() {
        val accepted = SubmitResult.Success(listOf(TXID))
        assertNull(AiTopupSendRecord.txIdToRecord("hello", ZATOSHI, accepted))
        assertNull(AiTopupSendRecord.txIdToRecord("", ZATOSHI, accepted))
        assertNull(AiTopupSendRecord.txIdToRecord(TOPUP_MEMO, 0L, accepted))
    }

    private companion object {
        const val TOPUP_MEMO = "ai-topup:synthetic-account-2355"
        const val TXID = "synthetic-topup-txid-2355"
        const val OTHER_TXID = "synthetic-topup-txid-2355-b"
        const val ZATOSHI = 122_359L
    }
}
