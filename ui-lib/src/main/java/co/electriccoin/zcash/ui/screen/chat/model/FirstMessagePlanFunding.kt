package co.electriccoin.zcash.ui.screen.chat.model

import cash.z.ecc.android.sdk.model.Zatoshi
import co.electriccoin.zcash.ui.common.model.PROPOSAL_POOL_IRONWOOD
import co.electriccoin.zcash.ui.common.model.PlanProbe
import co.electriccoin.zcash.ui.common.model.ProposalInputOutpoint

/**
 * M2 (fix-all 2.13.0) — whether the wallet can pay both transactions of a first on-chain message to a contact we hold
 * no key for: our key exchange (KEX), then the message. The send pays the KEX first and alone; if the message cannot
 * follow, the user has paid for half a send (the Seeker paid 17,000 of a 34,000 quote and the message then failed).
 */
sealed interface FirstMessagePlan {
    /** Both legs can be paid: from different notes now, or the message from the KEX's change once it confirms. */
    data object Fundable : FirstMessagePlan

    /** The wallet's notes cannot pay both legs (or what they would spend could not be read). Adding ZEC clears it. */
    data object NotFundable : FirstMessagePlan

    /** A leg is short only because Ironwood is still confirming: wait for it, nothing to add. */
    data object WaitForFunds : FirstMessagePlan

    /** The check could not answer ([cause] when it threw). Fail closed: nothing is paid. */
    data class Unchecked(
        val cause: Throwable? = null,
    ) : FirstMessagePlan
}

/**
 * M2 — the one question the first-message send asks before it pays anything: the plan check for a first message of
 * [messageMemos] memos at [amountPerOutput] to [destination]. ChatViewModel gets it from Koin
 * (screen.chat.usecase.ProbeFirstMessagePlanUseCase); the courtesy check before the question and the gate in the send
 * ask the same one.
 */
fun interface FirstMessagePlanCheck {
    suspend fun check(
        destination: String,
        messageMemos: Int,
        amountPerOutput: Zatoshi,
    ): FirstMessagePlan
}

/** M2 — the pure rule over the two never-stored probes of the current wallet, one per leg. */
object FirstMessagePlanFunding {
    /**
     * Fundable only when both legs were built and either (1) their inputs are disjoint, so two different note sets pay
     * them now, or (2) one Ironwood change note of the KEX covers [messageAlone] (the message's own minimum) by
     * [spendableCovers] (ZC-1813: exactly, or with the marginal fee to spare), so it pays the message once it confirms
     * (the send waits up to 8 blocks for it; own change needs 3).
     *
     * Everything else is NotFundable (fail closed): a Short leg, unreadable inputs, a proposal that spends nothing, or
     * an input without txid or output index (it may be the same note as any other). Accepted false refusals: another
     * disjoint selection may exist, or the change plus another small note might pay the message; nothing is paid on a
     * refusal and adding ZEC always clears it.
     *
     * ZC-2793: a leg counts only when [paidFromIronwoodAlone] (the send door spends Ironwood only; SDK 3.0.0 funds a
     * request Ironwood cannot pay from Orchard or Sapling, and that leg's change is not Ironwood).
     */
    fun decide(
        kex: PlanProbe,
        message: PlanProbe,
        messageAlone: Zatoshi,
    ): FirstMessagePlan {
        if (kex !is PlanProbe.Built || message !is PlanProbe.Built) return FirstMessagePlan.NotFundable
        if (!paidFromIronwoodAlone(kex) || !paidFromIronwoodAlone(message)) return FirstMessagePlan.NotFundable
        val kexInputs = kex.inputs
        val messageInputs = message.inputs
        if (kexInputs.isNullOrEmpty() || messageInputs.isNullOrEmpty()) return FirstMessagePlan.NotFundable
        if (disjoint(kexInputs, messageInputs)) return FirstMessagePlan.Fundable
        val change = kex.change ?: return FirstMessagePlan.NotFundable
        // ZC-1813: the change follows the ZC-1417 rule (exactly the message's cost, or the cost plus the marginal fee): a
        // 17,001..21,999 change for a 17,000 message leaves the message a change the SDK refuses, so the KEX would be paid
        // for a message that cannot follow.
        return if (change.any { spendableCovers(it, messageAlone.value) }) FirstMessagePlan.Fundable else FirstMessagePlan.NotFundable
    }

    /**
     * ZC-2782 — [decide], then our relay identity (ZBOOT) after both: one memo at the default amount, the same request as
     * the KEX, so [kex] is its probe and [relayAlone] its minimum. Fundable only when the wallet still pays it once the
     * KEX and the message are paid: from the change of either leg when they spend different notes, or from what the KEX
     * change keeps after the message (by [spendableCovers]) when the message follows from it. Everything else is
     * NotFundable (fail closed). ZC-2787: a NotFundable here with [decide] Fundable is not yet a refusal; the notes
     * neither leg spends may still pay the relay leg ([notesSpentByBoth], probed by the caller).
     */
    fun decideWithRelayIdentity(
        kex: PlanProbe,
        message: PlanProbe,
        messageAlone: Zatoshi,
        relayAlone: Zatoshi,
    ): FirstMessagePlan {
        val twoLegs = decide(kex = kex, message = message, messageAlone = messageAlone)
        if (twoLegs != FirstMessagePlan.Fundable) return twoLegs
        // decide() returned Fundable: both legs are Built with readable inputs.
        val kexBuilt = kex as? PlanProbe.Built ?: return FirstMessagePlan.NotFundable
        val messageBuilt = message as? PlanProbe.Built ?: return FirstMessagePlan.NotFundable
        val relay = relayAlone.value
        val fundable =
            if (disjoint(kexBuilt.inputs.orEmpty(), messageBuilt.inputs.orEmpty())) {
                (kexBuilt.change.orEmpty() + messageBuilt.change.orEmpty()).any { spendableCovers(it, relay) }
            } else {
                kexBuilt.change.orEmpty().any { it >= messageAlone.value && spendableCovers(it - messageAlone.value, relay) }
            }
        return if (fundable) FirstMessagePlan.Fundable else FirstMessagePlan.NotFundable
    }

    /**
     * ZC-2787 — the value of the notes the [kex] and [message] probes spend, each note counted once (a note both spend
     * is one note). Null when an input has no txid or output index, so it could be any other note (fail closed).
     */
    fun notesSpentByBoth(
        kex: PlanProbe.Built,
        message: PlanProbe.Built,
    ): Long? {
        val inputs = kex.inputs.orEmpty() + message.inputs.orEmpty()
        if (inputs.isEmpty() || inputs.any { it.txIdHex == null || it.index == null }) return null
        return inputs.distinctBy { Triple(it.txIdHex, it.index, it.pool) }.sumOf { it.value }
    }

    /**
     * ZC-2789 — whether the ZC-2787 [relay] probe (the relay request plus the value of [notesSpentByBoth] on its peer
     * output) proves that Ironwood notes neither [kex] nor [message] spends pay the relay leg. Fundable only when the
     * probe is one transaction with no Orchard input, every input names its txid and index, it spends every note of the
     * two legs, and every other note it spends is Ironwood (the relay identity is Ironwood-only; SDK 3.0.0 funds a request
     * the Ironwood notes cannot pay from another pool). Fable P2-2: those other notes are at most
     * [MAX_RELAY_EXTRA_NOTES] and together cover [relayAlone] by [spendableCovers], so the leg is priced at its minimum.
     * Everything else is NotFundable (fail closed).
     */
    fun relayLegFromUntouchedNotes(
        kex: PlanProbe.Built,
        message: PlanProbe.Built,
        relay: PlanProbe,
        relayAlone: Zatoshi,
    ): FirstMessagePlan {
        if (relay !is PlanProbe.Built || !paidFromIronwoodAlone(relay)) return FirstMessagePlan.NotFundable
        val relayInputs = relay.inputs
        val legInputs = kex.inputs.orEmpty() + message.inputs.orEmpty()
        if (relayInputs.isNullOrEmpty() || legInputs.isEmpty()) return FirstMessagePlan.NotFundable
        if ((relayInputs + legInputs).any { it.txIdHex == null || it.index == null }) return FirstMessagePlan.NotFundable
        val spent = legInputs.mapTo(HashSet()) { Triple(it.txIdHex, it.index, it.pool) }
        val relayNotes = relayInputs.map { Triple(it.txIdHex, it.index, it.pool) }
        if (relayNotes.size != relayNotes.toSet().size || !relayNotes.containsAll(spent)) return FirstMessagePlan.NotFundable
        val others = relayInputs.filter { Triple(it.txIdHex, it.index, it.pool) !in spent }
        if (others.isEmpty() || others.size > MAX_RELAY_EXTRA_NOTES) return FirstMessagePlan.NotFundable
        if (others.any { it.pool != PROPOSAL_POOL_IRONWOOD }) return FirstMessagePlan.NotFundable
        return if (spendableCovers(others.sumOf { it.value }, relayAlone.value)) {
            FirstMessagePlan.Fundable
        } else {
            FirstMessagePlan.NotFundable
        }
    }

    /** ZC-2789 (Fable P2-2): the most notes beyond the two legs' that the relay leg may spend and still cost its minimum. */
    const val MAX_RELAY_EXTRA_NOTES = 3

    /**
     * ZC-2789, ZC-2793 — the shape every leg probe must have to count: one transaction, no Orchard input, and every input
     * an Ironwood note with its txid and output index. Anything else is a leg the Ironwood-only send door cannot pay.
     */
    fun paidFromIronwoodAlone(probe: PlanProbe.Built): Boolean {
        val inputs = probe.inputs
        return probe.transactionCount == 1 &&
            !probe.usesOrchardInputs &&
            !inputs.isNullOrEmpty() &&
            inputs.all { it.txIdHex != null && it.index != null && it.pool == PROPOSAL_POOL_IRONWOOD }
    }

    private fun disjoint(
        first: List<ProposalInputOutpoint>,
        second: List<ProposalInputOutpoint>,
    ): Boolean {
        val known = (first + second).all { it.txIdHex != null && it.index != null }
        if (!known) return false
        val firstNotes = first.mapTo(HashSet()) { Triple(it.txIdHex, it.index, it.pool) }
        return second.none { Triple(it.txIdHex, it.index, it.pool) in firstNotes }
    }
}
