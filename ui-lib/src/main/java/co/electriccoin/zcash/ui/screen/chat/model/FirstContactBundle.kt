package co.electriccoin.zcash.ui.screen.chat.model

import cash.z.ecc.android.sdk.model.Zatoshi
import co.electriccoin.zcash.ui.common.model.PROPOSAL_POOL_IRONWOOD
import co.electriccoin.zcash.ui.common.model.ProposalChange
import co.electriccoin.zcash.ui.common.model.ProposalPayment
import co.electriccoin.zcash.ui.common.model.readSweepShape
import co.electriccoin.zcash.ui.common.sendattempt.BundleAttemptPayload
import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptEntry
import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptKind
import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptState
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.usecase.CreateChunkedMessageProposalUseCase

/**
 * ZC-1274 (SPEC draft 3 2.1, 2.2, 2.5, 2.7; draft 3.2 for 2.5-2.7) — what [FirstContactBundle.holdFor] answers for a second
 * typed on-chain message while a first contact in one transaction has not settled. Each is one sentence the chat shows;
 * nothing is built or paid for the second message.
 */
enum class FirstContactHold {
    /** The bundle row waits for its funds or is being built: the first message has not gone out yet. */
    NOT_GONE_YET,

    /** The bundle row stopped before it was handed off, or was proven not sent: Retry or delete it first. */
    RETRY_OR_DELETE,

    /** The bundle was handed off; the chain has not decided yet. */
    STILL_GOING_OUT,

    /** The bundle's set has no transaction id (a kill inside the stamp) or came back from a reorg: still being checked. */
    STILL_BEING_CHECKED,

    /** The user deleted the bundle row while its outcome was unknown: it is still being checked, up to about an hour. */
    DELETED_STILL_CHECKED,
}

/**
 * ZC-1274 — the pure rules of a first contact in one transaction: the message, our key exchange and (KZ) our relay
 * identity in ONE transaction to the contact, under one own conversation id, at one exact question. Nothing here sends,
 * pays or writes.
 */
object FirstContactBundle {
    /** The message and our KEX. */
    const val SHAPE_K = "K"

    /** The message, our KEX and our ZBOOT. */
    const val SHAPE_KZ = "KZ"

    /** The facts 2.2 plans a bundle from, read before anything is written and again under the claims. */
    data class Facts(
        /** Typed text at the default amount: no payment amount, Send All, file, reply, request or time lock. */
        val plainTypedText: Boolean,
        /** Tunnel or Shielded (Open never spends). */
        val paidMode: Boolean,
        val mainnetUnified: Boolean,
        val keystone: Boolean,
        val ownAddress: Boolean,
        val keyChangeWaiting: Boolean,
        val historyRead: Boolean,
        /** A contact key is stored, or a request waits for our Accept: we are the responder. */
        val responder: Boolean,
        /** A KEX ledger entry of ours for this contact in any state, other than this row's own settled set. */
        val kexEntryStands: Boolean,
        val storedOwnKexTxid: Boolean,
        val ownBootSent: Boolean,
        /** A KEX paid record names the key we would send. */
        val kexPaidRecord: Boolean,
        /** A classic question is in progress: a QuotedChatSetup, a ZBOOT allowance, or an owed mark this row may not adopt. */
        val classicInProgress: Boolean,
        /** Our ZBOOT must go on-chain (the contact's relay key is unknown or the relays are not ready). */
        val zbootDue: Boolean,
        /** Our relay identity can be derived (it is needed only when [zbootDue]). */
        val relayIdentityDerivable: Boolean,
    )

    /** The shape 2.2 plans for [facts] ("K" or "KZ"), or null when no bundle may be sent (the classic path, or a refusal). */
    @Suppress("CyclomaticComplexMethod")
    fun plan(facts: Facts): String? =
        when {
            !facts.plainTypedText || !facts.paidMode || !facts.mainnetUnified -> null
            facts.keystone || facts.ownAddress || facts.keyChangeWaiting || !facts.historyRead -> null
            facts.responder -> null
            facts.kexEntryStands || facts.storedOwnKexTxid || facts.ownBootSent || facts.kexPaidRecord -> null
            facts.classicInProgress -> null
            facts.zbootDue && !facts.relayIdentityDerivable -> null
            facts.zbootDue -> SHAPE_KZ
            else -> SHAPE_K
        }

    /** The memos of the one transaction: the message's own (today's, byte for byte), our KEX, then (KZ) our ZBOOT. */
    fun memos(
        messageMemos: List<String>,
        kexMemo: String,
        zbootMemo: String?,
    ): List<String> = messageMemos + listOfNotNull(kexMemo, zbootMemo)

    /**
     * Section 3 "never emitted": the memos carry a message (INIT or REPLY), exactly one KEX, at most one ZBOOT, no KEXACK,
     * and every memo fits the Zcash memo field.
     */
    fun mayShareOneTransaction(memos: List<String>): Boolean {
        val kex = memos.count { ZMSGProtocol.isKEXMessage(it) && !ZMSGProtocol.isKEXAckMessage(it) }
        val kexAck = memos.count { ZMSGProtocol.isKEXAckMessage(it) }
        val zboot = memos.count { ZBootMessage.isBootMessage(it) }
        val message = memos.count { it.startsWith("ZMSG|v4|") && !ZMSGProtocol.isKEXMessage(it) && !ZMSGProtocol.isKEXAckMessage(it) }
        return kex == 1 &&
            kexAck == 0 &&
            zboot <= 1 &&
            message >= 1 &&
            CreateChunkedMessageProposalUseCase.firstOverflowingMemoBytes(memos) == null
    }

    /** The setup memos a shape adds to the message's own. */
    fun setupMemos(shape: String): Int = if (shape == SHAPE_KZ) 2 else 1

    /** The least the one transaction costs on a one-note wallet (its outputs, ZChat's one fee and the ZIP 317 fee). */
    fun minimumCost(
        messageMemos: Int,
        shape: String,
        amountPerOutput: Zatoshi,
    ): Zatoshi = CreateChunkedMessageProposalUseCase.minimumRequiredSpendable(messageMemos + setupMemos(shape), amountPerOutput)

    /**
     * 2.7 — the serialized [proposal] of a request of [memos] memo payments (the fee payment is index [memos]) keeps the
     * contact's outputs and every change in Ironwood. False on an unreadable shape.
     */
    fun outputsHeldToIronwood(
        proposal: ByteArray,
        memos: Int,
    ): Boolean {
        val shape = readSweepShape(proposal) ?: return false
        return outputsHeldToIronwood(shape.payments, shape.change, memos)
    }

    /**
     * 2.7 — every payment index from 0 to [memos] - 1 appears exactly once and is Ironwood; no index repeats or lies
     * outside the request; every change output is Ironwood. The fee payment (index [memos]) keeps today's rule: its pool is
     * not judged. Null payments or change (not read) refuse.
     */
    fun outputsHeldToIronwood(
        payments: List<ProposalPayment>?,
        change: List<ProposalChange>?,
        memos: Int,
    ): Boolean {
        if (payments == null || change == null || memos < 1) return false
        val indexes = payments.map { it.paymentIndex }
        if (indexes.size != indexes.toSet().size) return false
        if (indexes.any { it < 0 || it > memos }) return false
        for (index in 0 until memos) {
            val payment = payments.singleOrNull { it.paymentIndex == index } ?: return false
            if (payment.valuePool != PROPOSAL_POOL_IRONWOOD) return false
        }
        return change.all { it.pool == PROPOSAL_POOL_IRONWOOD }
    }

    /** The BUNDLE entries of [entries] whose payload names [rowId] (null: every bundle entry). */
    fun entriesOf(
        entries: List<SendAttemptEntry>,
        rowId: String?,
    ): List<SendAttemptEntry> =
        entries.filter { entry -> BundleAttemptPayload.of(entry)?.let { rowId == null || it.rowId == rowId } == true }

    /**
     * 2.5 "One predicate for a second typed message". [rows] are the contact's bundle rows still on disk and not
     * deleted, [entries] the contact's BUNDLE entries. Null when the chat is Open, the exchange is complete (a chat whose
     * keys were completed another way follows today's rules), nothing stands, or the bundle was mined.
     */
    @Suppress("ReturnCount")
    fun holdFor(
        rows: List<ZchatPreferences.PendingMessageData>,
        entries: List<SendAttemptEntry>,
        mode: ConversationMode,
        exchangeComplete: Boolean,
    ): FirstContactHold? {
        if (mode == ConversationMode.OPEN || exchangeComplete) return null
        val set = entries.filter { it.reason == BundleAttemptPayload.REASON }
        if (set.any { it.state == SendAttemptState.MINED }) return null
        val row = rows.filter { it.firstContactBundle != null }.maxByOrNull { it.timestampMillis }
        val live = set.filter { it.state == SendAttemptState.LIVE }
        if (row == null) return if (live.isNotEmpty()) FirstContactHold.DELETED_STILL_CHECKED else null
        if (row.status == MessageStatus.SENT.name) return null
        return when {
            live.isNotEmpty() && live.all { it.txIds.isNotEmpty() } -> FirstContactHold.STILL_GOING_OUT
            live.isNotEmpty() -> FirstContactHold.STILL_BEING_CHECKED
            set.isNotEmpty() -> FirstContactHold.RETRY_OR_DELETE
            row.isPending && row.status != MessageStatus.FAILED.name -> FirstContactHold.NOT_GONE_YET
            else -> FirstContactHold.RETRY_OR_DELETE
        }
    }

    /** The ledger kinds of a shape's set, KEX first. */
    fun kinds(shape: String): List<SendAttemptKind> =
        if (shape == SHAPE_KZ) listOf(SendAttemptKind.KEX, SendAttemptKind.ZBOOT) else listOf(SendAttemptKind.KEX)
}
