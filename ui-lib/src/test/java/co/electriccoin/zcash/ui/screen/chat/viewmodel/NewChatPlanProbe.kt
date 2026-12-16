package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.model.FeeProbe
import co.electriccoin.zcash.ui.common.model.PROPOSAL_POOL_IRONWOOD
import co.electriccoin.zcash.ui.common.model.PlanProbe
import co.electriccoin.zcash.ui.common.model.ProposalInputOutpoint
import co.electriccoin.zcash.ui.screen.chat.usecase.zip317ChatPrice
import co.electriccoin.zcash.ui.screen.chat.usecase.zip321Amounts

/**
 * ZC-2780: the first-message plan probe ([co.electriccoin.zcash.ui.common.datasource.ProposalDataSource.probeZip321Plan])
 * over [notes], oldest first, priced like SDK 3.0.0 ([zip317ChatPrice]) as NewChatBundleWorld answers it: the notes it
 * spends (one outpoint each) and its Ironwood change, or Short when the notes cannot pay. New Chat runs the chat's plan
 * check before a Tunnel first contact; a fixture whose wallet can pay both legs answers it with this. Synthetic only.
 */
internal fun zip317ChatPlan(
    notes: List<Long>,
    zip321Uri: String,
): PlanProbe {
    val amounts = zip321Amounts(zip321Uri)
    val built = zip317ChatPrice(notes, amounts) as? FeeProbe.Built ?: return PlanProbe.Short(need = null)
    // The selector stops at the first prefix of the notes that pays: those are its inputs.
    val used = (1..notes.size).first { zip317ChatPrice(notes.take(it), amounts) is FeeProbe.Built }
    val inputs =
        notes.take(used).mapIndexed { i, note ->
            ProposalInputOutpoint(txIdHex = "synthetic-note-$i", pool = PROPOSAL_POOL_IRONWOOD, value = note, index = 0)
        }
    val change = built.change.orEmpty().map { it.value }
    return PlanProbe.Built(built.fee, transactionCount = 1, usesOrchardInputs = false, inputs = inputs, change = change)
}
