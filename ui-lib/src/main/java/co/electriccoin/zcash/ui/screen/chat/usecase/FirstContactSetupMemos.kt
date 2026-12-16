package co.electriccoin.zcash.ui.screen.chat.usecase

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * ZC-1274 (SPEC draft 3 2.2, 2.7) — a first contact in one transaction: [memos] (our KEX, then our ZBOOT) ride after the
 * message's own memos in the one chat transaction [CreateChunkedMessageProposalUseCase.invoke] builds, to the same
 * recipient at the continuation amount. Carried in the coroutine context of that one call (as [ProposalPriceSink] is), so
 * the use case's signature stays as it is. With it, the proposal must keep every contact output and every change in
 * Ironwood, or nothing is signed (SendQuoteChangedException).
 */
class FirstContactSetupMemos(
    val memos: List<String>,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<FirstContactSetupMemos>
}
