package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.sendattempt.ChainTiming
import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptKind
import co.electriccoin.zcash.ui.common.sendattempt.SendAttemptState
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.AutomaticSetupKind
import co.electriccoin.zcash.ui.screen.chat.model.HandshakePaidRecord
import co.electriccoin.zcash.ui.screen.chat.model.MessageStatus
import co.electriccoin.zcash.ui.screen.chat.model.ZMSGProtocol
import java.lang.reflect.InvocationTargetException
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

/**
 * ZC-1274 sender REDs: a one-transaction first contact put on a [LedgerWorld] phone the way the sender of SPEC draft 3.2
 * leaves it (2.5 step 4 and 5, 2.6 "States"), so the ledger pass, the settle, a Retry, a Delete, a Reset and the automatic
 * triggers can be driven on it with no sender: the set (BUNDLE entries, seam 6), the bundle row (seam 4), the `bundle`
 * mark (seam 5), the markers and paid records of the shape. Heights are past NU7 ([BundleScene.N]) where a test reads the
 * 156-block anchor rule. Synthetic only.
 */
internal class BundleScene(
    val world: LedgerWorld,
    val shape: String = "KZ",
) {
    val peer: String get() = world.peer
    val rowId: String = SendAttemptHarness.newRowId()
    val stamp: Long = System.currentTimeMillis() - 2 * 3_600_000L
    lateinit var relay: String
    val txid: String = SendAttemptHarness.txId(TXID_NUMBER)

    /** Reads our current relay identity from [vm] (the one a ZBOOT entry must name to stand). */
    suspend fun bind(vm: ChatViewModel): BundleScene {
        relay = ourRelayKey(vm)
        return this
    }

    fun kexEntry(): EntryView? = world.ledger.all().firstOrNull { BundleEntries.isBundle(it) && it.kind == "KEX" }

    fun zbootEntry(): EntryView? = world.ledger.all().firstOrNull { BundleEntries.isBundle(it) && it.kind == "ZBOOT" }

    fun entries(): List<EntryView> = world.ledger.all().filter(BundleEntries::isBundle)

    /** The set: [state], with [txIds] (empty: killed before the txid write), begun at [attemptHeight]. */
    @Suppress("LongParameterList")
    fun set(
        state: SendAttemptState,
        txIds: List<String> = listOf(txid),
        attemptHeight: Long = N,
        provenAt: Long? = if (state == SendAttemptState.NOT_SENT) attemptHeight + 400 else null,
        minedHeight: Long? = null,
        settled: Boolean = false,
        deliveredByRelay: Boolean = false,
        zbootIdentity: String = relay,
        // ZC-2279, ZC-2305: the account the entries carry: by default the one the pass reads (zchatAccountHash), so the
        // reconcile judges them; a test of another account's entry names it.
        accountHash: String? = world.accountHash(),
    ): BundleScene {
        val kinds =
            if (shape == "KZ") {
                listOf(SendAttemptKind.KEX to world.ourKeys.publicKey, SendAttemptKind.ZBOOT to zbootIdentity)
            } else {
                listOf(SendAttemptKind.KEX to world.ourKeys.publicKey)
            }
        for ((kind, identity) in kinds) {
            world.ledger.put(
                BundleEntries.entry(
                    kind,
                    peer,
                    identity,
                    rowId,
                    stamp,
                    shape,
                    state = state,
                    txIds = txIds,
                    expiry = if (txIds.isEmpty()) null else attemptHeight + ChainTiming.NU7_EXPIRY_DELTA,
                    attemptHeight = attemptHeight,
                    settled = settled,
                    deliveredByRelay = deliveredByRelay && kind == SendAttemptKind.ZBOOT,
                    minedHeight = minedHeight,
                    provenNotSentAtHeight = provenAt,
                    accountHash = accountHash,
                ),
            )
        }
        return this
    }

    /** The markers and paid records step 4 writes for the shape, stamped at [stamp]. */
    fun markers(): BundleScene {
        world.base.ownBootSent[peer] = true
        world.base.paidRecords[HandshakePaidRecord.slot(AutomaticSetupKind.KEX, peer)] =
            HandshakePaidRecord.encode(world.ourKeys.publicKey, stamp)
        if (shape == "KZ") {
            world.base.sentNostrBoot[peer] = relay
            world.base.paidRecords[HandshakePaidRecord.slot(AutomaticSetupKind.ZBOOT, peer)] = HandshakePaidRecord.encode(relay, stamp)
        }
        return this
    }

    /** The `bundle` mark of this row (seam 5). */
    fun mark(): BundleScene {
        world.prefs.kexOwed += peer
        world.prefs.kexOwedReason[peer] = BundleSeams.owedReason(rowId)
        return this
    }

    /** The bundle row: FAILED and resolved not sent ([notSent]), or waiting with its submit record and the set's txids. */
    fun row(
        notSent: Boolean,
        txIds: List<String> = listOf(txid),
    ): BundleScene {
        val base =
            SendAttemptHarness.possiblySentRow(
                rowId,
                peer,
                TEXT,
                txIds,
                N,
                marker = stamp,
            )
        val row =
            if (notSent) {
                base.copy(resolvedNotSentAtHeight = N + 400)
            } else {
                base.copy(isPending = true, status = MessageStatus.SENDING.name)
            }
        world.prefs.rows[rowId] = BundleSeams.asBundleRow(row, shape)
        return this
    }

    fun storedRow(): ZchatPreferences.PendingMessageData? = world.prefs.rows[rowId]

    /** A mined transaction of ours to the contact carrying our KEX of the current key, at [height]. */
    fun minedOwnKex(height: Long): SendAttemptHarness.ChainTx =
        SendAttemptHarness.ChainTx(
            number = MINED_KEX_NUMBER,
            recipient = peer,
            memo =
                ZMSGProtocol.createV4KEXMessage(
                    world.base.convIdFor(peer),
                    PaymentHarness.SELF,
                    E2EEncryption.createKEXPayload(PaymentHarness.SELF, world.ourKeys.publicKey, world.ourKeys.privateKey),
                ),
            minedHeight = height,
            expiryHeight = null,
            amount = 1_000L,
        )

    /** A mined payment of ours to the contact that carries no key exchange. */
    fun minedUnrelated(height: Long): SendAttemptHarness.ChainTx =
        SendAttemptHarness.ChainTx(UNRELATED_NUMBER, peer, SendAttemptHarness.messageMemo("unrelated"), height, null, amount = 50_000L)

    companion object {
        /** A height past NU7 (the 156-block window applies). */
        const val N = ChainTiming.MAINNET_NU7_HEIGHT + 10_000L
        const val TEXT = "synthetic words of a bundle row"
        const val TXID_NUMBER = 9_901
        const val MINED_KEX_NUMBER = 9_902
        const val UNRELATED_NUMBER = 9_903

        /** The process-wide claim of [peer] (`owedKexLocks`), which a test may hold to make the settle find it busy. */
        fun claim(peer: String): kotlinx.coroutines.sync.Mutex {
            val field =
                ChatViewModel::class.java.declaredFields
                    .first { it.name == "owedKexLocks" }
                    .apply { isAccessible = true }

            @Suppress("UNCHECKED_CAST")
            val locks = field.get(null) as MutableMap<String, kotlinx.coroutines.sync.Mutex>
            return locks.getOrPut(peer) { kotlinx.coroutines.sync.Mutex() }
        }
    }
}

/** Our current relay public key as [vm] derives it (the identity a ZBOOT of ours names). */
internal suspend fun ourRelayKey(vm: ChatViewModel): String {
    val method =
        ChatViewModel::class.java.declaredMethods
            .single { it.name == "deriveOurNostrIdentity" && it.parameterCount == 1 }
            .apply { isAccessible = true }
    val identity =
        suspendCoroutineUninterceptedOrReturn<Any?> { continuation ->
            try {
                method.invoke(vm, continuation)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        } ?: throw AssertionError("fixture: this phone derives no relay identity")
    return identity.javaClass.getMethod("getPublicKey").invoke(identity) as String
}
