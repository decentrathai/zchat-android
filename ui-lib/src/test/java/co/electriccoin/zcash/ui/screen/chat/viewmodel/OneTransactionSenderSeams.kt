package co.electriccoin.zcash.ui.screen.chat.viewmodel

import cash.z.ecc.android.sdk.model.Proposal
import cash.z.ecc.android.sdk.model.Zatoshi
import co.electriccoin.zcash.ui.common.model.FeeProbe
import co.electriccoin.zcash.ui.common.model.PROPOSAL_POOL_IRONWOOD
import co.electriccoin.zcash.ui.common.model.ProposalChange
import co.electriccoin.zcash.ui.common.model.SweepProposalBytes
import co.electriccoin.zcash.ui.common.model.readSweepShape
import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptEntry
import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptKind
import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptState
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.ZBootMessage
import co.electriccoin.zcash.ui.screen.chat.model.ZMSGProtocol
import org.json.JSONObject
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * ZC-1274 (SPEC draft 3 with draft 3.2 for 2.5-2.7 and tests 19-34; W-196): the sender's NEW names, reached by name so
 * every sender RED compiles (with the reader REDs beside it) on a build that has no sender. A missing name fails the test
 * that needs it with "ZC-1274 seam missing: ..."; most tests drive behaviour and need none. THE SEAMS THE IMPLEMENTER
 * PROVIDES (exact names; types as written):
 *
 * 1. `screen.chat.model.FirstContactBundle` (a Kotlin `object`):
 *    `fun holdFor(rows: List<ZchatPreferences.PendingMessageData>, entries: List<SendAttemptEntry>, mode: ConversationMode,
 *    exchangeComplete: Boolean): FirstContactHold?` (2.5: one predicate; [rows] the contact's bundle rows on disk, a
 *    deleted one being absent; [entries] the contact's BUNDLE ledger entries) and
 *    `fun outputsHeldToIronwood(proposal: ByteArray, memos: Int): Boolean` (2.7: the serialized proposal; [memos] the
 *    request's memo count, so the fee payment is index [memos]).
 * 2. `screen.chat.model.FirstContactHold`: an enum with exactly NOT_GONE_YET, RETRY_OR_DELETE, STILL_GOING_OUT,
 *    STILL_BEING_CHECKED, DELETED_STILL_CHECKED.
 * 3. `PaidAction.FIRST_CONTACT_ONE_TRANSACTION` (2.8), the action of the one question.
 * 4. `ZchatPreferences.PendingMessageData.firstContactBundle: String?` ("K" or "KZ"; null on every row an older build
 *    wrote), stored by `toJson`/read by `fromJson` under the JSON key `firstContactBundle`, written only when not null.
 * 5. `ZchatPreferences.KEX_OWED_REASON_BUNDLE = "bundle"` and `ZchatPreferences.bundleOwedReason(rowId: String): String`
 *    (companion), the stored owed reason of a bundle row; `ZchatPreferences.bundleOwedRow(reason: String?): String?`
 *    reads the row id back (null: not a bundle reason).
 * 6. Ledger entries of a bundle: `reason = "BUNDLE"`, kinds KEX and ZBOOT under today's keys (`SendAttemptLedgerRules.key`
 *    with the contact as subject and the carried key as identity), payload a JSON object with `rowId` (String),
 *    `stampedAt` (Long, the paid records' stamp time), `shape` ("K"/"KZ"), `settled` (Boolean) and `deliveredByRelay`
 *    (Boolean); a flag that is absent reads false.
 * 7. `SendAttemptLedger.beginPair(kex: SendAttemptTag, zboot: SendAttemptTag, startedAt: Long, attemptHeight: Long?,
 *    processId: String, accountHash: String?, seen: Long?)` (as [SendAttemptLedger.begin], both keys in one editor commit
 *    or neither), and `recordStoredPair`, `discardPair`, `markSettledPair`, `deletePair` by those names, on the interface
 *    (so the in-memory twin has them) and on `PrefsSendAttemptLedger`.
 * 8. The proposal reader keeps each payment's index (2.7): `SweepShape` gains a `List` property whose elements expose
 *    `getPaymentIndex(): Int` and `getValuePool(): Int` (proto `PaymentOutputPool { paymentIndex = 1; valuePool = 2 }`;
 *    an absent index reads 0).
 * 9. `internal fun feeProbeOf(proposal: Proposal): FeeProbe.Built` in `common/model/ProposalWireReader.kt` (class
 *    `ProposalWireReaderKt`): the one mapping from a proposal to its probe, which ProposalDataSourceImpl's probes use, so
 *    the pairs of seam 8 reach the price-time check. The fakes price through it; without it they build today's Built.
 * 10. ZC-2316 (W-205): the hold a Cancel on a first-contact question (the one-transaction question or the classic
 *    FIRST_MESSAGE one) puts on the automatic key exchange is stored per contact, so it outlives the process:
 *    `ZchatPreferences.isFirstContactDeclined(peerAddress: String): Boolean` (an absent key, as on every phone upgraded in
 *    place from 2.12.4 or 2.13.0, reads false) and `ZchatPreferences.setFirstContactDeclined(peerAddress: String,
 *    declined: Boolean): Boolean` (true: it reached the disk). A send or a Pay for that contact clears it.
 */
internal object BundleSeams {
    private const val MODEL = "co.electriccoin.zcash.ui.screen.chat.model"
    const val BUNDLE = "$MODEL.FirstContactBundle"
    const val HOLD = "$MODEL.FirstContactHold"
    const val PAID_ACTION = "FIRST_CONTACT_ONE_TRANSACTION"
    const val LEDGER_REASON = "BUNDLE"
    const val OWED_REASON = "bundle"
    val HOLDS = listOf("NOT_GONE_YET", "RETRY_OR_DELETE", "STILL_GOING_OUT", "STILL_BEING_CHECKED", "DELETED_STILL_CHECKED")
    val PAIR_METHODS = listOf("beginPair", "recordStoredPair", "discardPair", "markSettledPair", "deletePair")

    fun missing(what: String): Nothing = throw AssertionError("ZC-1274 seam missing: $what (see OneTransactionSenderSeams.kt)")

    fun cls(name: String): Class<*> = runCatching { Class.forName(name) }.getOrElse { missing("class $name") }

    /** Calls [name] on the Kotlin object [owner] (its INSTANCE) or as a static, unwrapping the target's exception. */
    fun callObject(
        owner: String,
        name: String,
        vararg args: Any?,
    ): Any? {
        val type = cls(owner)
        val method = type.methods.firstOrNull { it.name == name && it.parameterCount == args.size } ?: missing("$owner.$name/${args.size}")
        val target = if (Modifier.isStatic(method.modifiers)) null else instance(type)
        return invoke(method, target, *args)
    }

    private fun instance(type: Class<*>): Any =
        runCatching { type.getField("INSTANCE").get(null) }.getOrNull()
            ?: runCatching { type.getField("Companion").get(null) }.getOrNull()
            ?: missing("${type.name} is not an object")

    fun invoke(
        method: Method,
        target: Any?,
        vararg args: Any?,
    ): Any? =
        try {
            method.isAccessible = true
            method.invoke(target, *args)
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }

    /** 2.5's one predicate; the answer's name, or null. */
    fun holdFor(
        rows: List<ZchatPreferences.PendingMessageData>,
        entries: List<SendAttemptEntry>,
        mode: ConversationMode,
        exchangeComplete: Boolean,
    ): String? = callObject(BUNDLE, "holdFor", rows, entries, mode, exchangeComplete)?.toString()

    /** 2.7's rule over a serialized proposal of [memos] memos. */
    fun outputsHeldToIronwood(
        proposal: ByteArray,
        memos: Int,
    ): Boolean = callObject(BUNDLE, "outputsHeldToIronwood", proposal, memos) as Boolean

    /** The stored owed reason of bundle row [rowId] (seam 5); [fallback] when the seam does not exist yet. */
    fun owedReason(
        rowId: String,
        fallback: Boolean = true,
    ): String {
        val method = ZchatPreferences::class.java.methods.firstOrNull { it.name == "bundleOwedReason" && it.parameterCount == 1 }
        val companion = runCatching { ZchatPreferences::class.java.getField("Companion").get(null) }.getOrNull()
        val onCompanion = companion?.javaClass?.methods?.firstOrNull { it.name == "bundleOwedReason" && it.parameterCount == 1 }
        return when {
            method != null && Modifier.isStatic(method.modifiers) -> invoke(method, null, rowId) as String
            onCompanion != null -> invoke(onCompanion, companion, rowId) as String
            fallback -> "$OWED_REASON:$rowId"
            else -> missing("ZchatPreferences.bundleOwedReason(rowId)")
        }
    }

    fun isBundleReason(reason: String?): Boolean = reason != null && reason.startsWith(OWED_REASON)

    /** The row's plan (seam 4), or a failure when the field does not exist. */
    fun shapeOf(row: ZchatPreferences.PendingMessageData): String? {
        val getter =
            row.javaClass.methods.firstOrNull { it.name == "getFirstContactBundle" && it.parameterCount == 0 }
                ?: missing("PendingMessageData.firstContactBundle")
        return getter.invoke(row) as String?
    }

    /** [row] as a bundle row of [shape], through the stored form (seam 4's JSON key). */
    fun asBundleRow(
        row: ZchatPreferences.PendingMessageData,
        shape: String,
    ): ZchatPreferences.PendingMessageData {
        val json = JSONObject(ZchatPreferences.PendingMessageData.toJson(row)).put("firstContactBundle", shape)
        return ZchatPreferences.PendingMessageData.fromJson(json.toString())
    }

    /** True when the build has every pair method of seam 7 on the ledger interface. */
    fun ledgerHasPairs(): Boolean {
        val ledger = Class.forName(LedgerNames.LEDGER)
        return PAIR_METHODS.all { name -> ledger.methods.any { it.name == name } }
    }

    /** A probe for [proposal] through seam 9, or today's Built read from the same bytes. */
    fun probeOf(proposal: Proposal): FeeProbe.Built {
        val seam =
            runCatching { Class.forName("co.electriccoin.zcash.ui.common.model.ProposalWireReaderKt") }
                .getOrNull()
                ?.methods
                ?.firstOrNull { it.name == "feeProbeOf" && it.parameterCount == 1 }
        if (seam != null) return invoke(seam, null, proposal) as FeeProbe.Built
        val shape = readSweepShape(proposal.toByteArray())
        return FeeProbe.Built(proposal.totalFeeRequired(), proposal.usesOrchardInputs(), proposal.transactionCount(), shape?.change)
    }

    /** The (paymentIndex, valuePool) pairs a SweepShape carries (seam 8), or a failure when it carries none. */
    fun paymentPairs(bytes: ByteArray): List<Pair<Int, Int>>? {
        val shape = readSweepShape(bytes) ?: return null
        for (getter in shape.javaClass.methods.filter { it.parameterCount == 0 && List::class.java.isAssignableFrom(it.returnType) }) {
            val list = getter.invoke(shape) as List<*>
            val first = list.firstOrNull() ?: continue
            val index = first.javaClass.methods.firstOrNull { it.name == "getPaymentIndex" } ?: continue
            val pool = first.javaClass.methods.firstOrNull { it.name == "getValuePool" } ?: continue
            return list.map { (index.invoke(it) as Int) to (pool.invoke(it) as Int) }
        }
        missing("SweepShape (paymentIndex, valuePool) pairs")
    }
}

/** A bundle's ledger entries as the sender writes them (seam 6), and their payload read back. */
internal object BundleEntries {
    fun payload(
        rowId: String,
        stampedAt: Long,
        shape: String,
        settled: Boolean = false,
        deliveredByRelay: Boolean = false,
    ): String =
        JSONObject()
            .put("rowId", rowId)
            .put("stampedAt", stampedAt)
            .put("shape", shape)
            .put("settled", settled)
            .put("deliveredByRelay", deliveredByRelay)
            .toString()

    @Suppress("LongParameterList")
    fun entry(
        kind: SendAttemptKind,
        peer: String,
        identity: String,
        rowId: String,
        stampedAt: Long,
        shape: String,
        state: SendAttemptState = SendAttemptState.LIVE,
        txIds: List<String> = emptyList(),
        expiry: Long? = null,
        attemptHeight: Long? = SendAttemptHarness.H,
        accountHash: String? = BundleChat.ACCOUNT,
        settled: Boolean = false,
        deliveredByRelay: Boolean = false,
        minedHeight: Long? = null,
        provenNotSentAtHeight: Long? = null,
        processId: String = "an-ended-process",
    ): SendAttemptEntry =
        SendAttemptEntry(
            kind = kind,
            subject = peer,
            identity = identity,
            startedAtMillis = stampedAt,
            attemptHeight = attemptHeight,
            processId = processId,
            accountHash = accountHash,
            txIds = txIds,
            expiries = if (expiry == null) emptyMap() else txIds.associateWith { expiry },
            provenNotSentAtHeight = provenNotSentAtHeight,
            state = state,
            minedHeight = minedHeight,
            payload = payload(rowId, stampedAt, shape, settled, deliveredByRelay),
            reason = BundleSeams.LEDGER_REASON,
        )

    fun reasonOf(entry: EntryView): String? =
        entry.raw.javaClass
            .getMethod("getReason")
            .invoke(entry.raw) as String?

    fun isBundle(entry: EntryView): Boolean = reasonOf(entry) == BundleSeams.LEDGER_REASON

    private fun flag(
        entry: EntryView,
        name: String,
    ): Boolean = entry.payload?.let { runCatching { JSONObject(it).optBoolean(name, false) }.getOrNull() } == true

    fun settled(entry: EntryView): Boolean = flag(entry, "settled")

    fun deliveredByRelay(entry: EntryView): Boolean = flag(entry, "deliveredByRelay")

    fun stampedAt(entry: EntryView): Long? = entry.payload?.let { runCatching { JSONObject(it).getLong("stampedAt") }.getOrNull() }
}

/** The memos, addresses and kinds of one ZIP 321 request (payment index order). */
internal object Zip321Request {
    private fun params(uri: String): Map<String, String> =
        uri
            .substringAfter('?', "")
            .split('&')
            .filter { it.contains('=') }
            .associate { it.substringBefore('=') to it.substringAfter('=') }

    private fun indexOf(key: String): Int = key.substringAfter('.', "0").toIntOrNull() ?: 0

    /** Every memo of [uri] by payment index, decoded. */
    fun memos(uri: String): Map<Int, String> =
        params(uri)
            .filterKeys { it == "memo" || it.startsWith("memo.") }
            .map { (k, v) ->
                indexOf(k) to
                    String(
                        java.util.Base64
                            .getUrlDecoder()
                            .decode(v),
                        Charsets.UTF_8,
                    )
            }.toMap()
            .toSortedMap()

    /** Every recipient of [uri] by payment index (the first one may be the URI's path). */
    fun addresses(uri: String): Map<Int, String> {
        val out = sortedMapOf<Int, String>()
        val path = uri.removePrefix("zcash:").substringBefore('?')
        if (path.isNotEmpty()) out[0] = path
        params(uri).filterKeys { it == "address" || it.startsWith("address.") }.forEach { (k, v) -> out[indexOf(k)] = v }
        return out
    }

    /** INIT, REPLY, KEX, KEXACK, ZBOOT or OTHER. */
    fun kindOf(memo: String): String =
        when {
            ZMSGProtocol.parseV4Init(memo) != null -> "INIT"
            ZMSGProtocol.isKEXAckMessage(memo) -> "KEXACK"
            ZMSGProtocol.isKEXMessage(memo) -> "KEX"
            ZBootMessage.isBootMessage(memo) -> "ZBOOT"
            memo.startsWith("ZMSG|v4") -> "REPLY"
            else -> "OTHER"
        }

    fun kinds(uri: String): List<String> = memos(uri).values.map(::kindOf)

    /** The conversation id a memo is sent under (null when it names none). */
    fun convIdOf(memo: String): String? =
        when {
            ZBootMessage.isBootMessage(memo) -> ZBootMessage.parse(memo)?.convId
            memo.startsWith("ZMSG|v4|") -> memo.removePrefix("ZMSG|v4|").take(CONV_ID_LENGTH)
            else -> null
        }

    /** True when [uri] is a first contact in one transaction: the INIT, our KEX and (KZ) our ZBOOT, one conversation id. */
    fun isBundle(
        uri: String,
        withZboot: Boolean,
    ): Boolean {
        val kinds = kinds(uri).sorted()
        val wanted = if (withZboot) listOf("INIT", "KEX", "ZBOOT") else listOf("INIT", "KEX")
        return kinds == wanted &&
            memos(uri)
                .values
                .mapNotNull(::convIdOf)
                .toSet()
                .size == 1
    }

    /** A request that carries a key exchange and no message: a lone key exchange (money-path: never). */
    fun isLoneKex(uri: String): Boolean = kinds(uri).let { "KEX" in it && "INIT" !in it && "REPLY" !in it }

    private const val CONV_ID_LENGTH = 8
}

/**
 * Proposal bytes with a payment index per payment (proto field 1, left out for index 0 when [omitZeroIndex], as proto3
 * does) and its pool (field 2), and the change and fee of one step; one Ironwood input. Field numbers are those of
 * SweepProposalBytes (checked against the SDK's own parser by SweepShapeReaderTest).
 */
internal object BundleProposalBytes {
    fun bytes(
        payments: List<Pair<Int?, Int>>,
        change: List<ProposalChange> = listOf(ProposalChange(500_000L, PROPOSAL_POOL_IRONWOOD)),
        fee: Long = 15_000L,
        omitZeroIndex: Boolean = true,
    ): ByteArray {
        val step =
            SweepProposalBytes.message {
                for ((index, pool) in payments) {
                    val payment =
                        SweepProposalBytes.message {
                            if (index != null && !(omitZeroIndex && index == 0)) varint(1, index.toLong())
                            varint(2, pool.toLong())
                        }
                    bytes(2, payment)
                }
                val input =
                    SweepProposalBytes.message {
                        bytes(
                            1,
                            SweepProposalBytes.message {
                                bytes(1, ByteArray(32) { 9 })
                                varint(2, PROPOSAL_POOL_IRONWOOD.toLong())
                                varint(3, 0)
                                varint(4, 1_000_000L)
                            },
                        )
                    }
                bytes(4, input)
                bytes(
                    5,
                    SweepProposalBytes.message {
                        change.forEach { c ->
                            bytes(
                                1,
                                SweepProposalBytes.message {
                                    varint(1, c.value)
                                    varint(2, c.pool.toLong())
                                },
                            )
                        }
                        varint(2, fee)
                    },
                )
            }
        return SweepProposalBytes.message {
            varint(1, 1)
            varint(2, 3)
            bytes(4, step)
        }
    }

    /** Every payment of a request of [payments] payments in Ironwood, indexes 0..n-1 in order. */
    fun ironwood(payments: Int): List<Pair<Int?, Int>> = (0 until payments).map { it to PROPOSAL_POOL_IRONWOOD }

    fun proposal(bytes: ByteArray): Proposal = Proposal.fromByteArray(bytes)

    /** Today's probe over [bytes] priced at [fee] (no pairs), for fixtures that must not depend on seam 9. */
    fun plainProbe(fee: Long): FeeProbe.Built = FeeProbe.Built(Zatoshi(fee), usesOrchardInputs = false, transactionCount = 1)
}

/**
 * A [LedgerWorld] for the bundle tests. ZC-2305: its attempts and its seeded entries ([BundleScene.set]) carry the hash of
 * the account the ledger pass reads ([LedgerWorld.accountHash], zchatAccountHash), as on a phone: the pass judges only
 * the entries of that account, so a seed under any other hash was skipped by the reconcile and its test proved nothing.
 */
internal fun bundleLedgerWorld(
    peer: String,
    mode: ConversationMode = ConversationMode.VAULT,
    exchangeComplete: Boolean = false,
): LedgerWorld = LedgerWorld(peer, mode = mode, exchangeComplete = exchangeComplete)
