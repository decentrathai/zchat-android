package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.model.ZBootMessage
import co.electriccoin.zcash.ui.screen.chat.model.ZMSGProtocol

/** One transaction of a history pass, as the frozen readers below see it. */
internal data class FrozenTx(
    val id: String,
    val isSend: Boolean,
    val minedHeight: Long?,
    val memos: List<String>,
)

/**
 * ZC-1274 (compat-2124 rule 1): how a ZChat 2.13.0 phone (`v2.13.0`, 650a25ea5) reads the transactions of a one-transaction
 * first contact, copied from `git show v2.13.0:` and not from HEAD.
 *
 * - [splitMemosByKind] and its [memoKind]: v2.13.0 `ui-lib/.../screen/chat/model/ZMSGProtocol.kt` lines 349-375, verbatim.
 *   The predicates they call (`ZMSGProtocol.isKEXMessage`, `isKEXAckMessage`, `ZBootMessage.isBootMessage`) are called live:
 *   `git diff v2.13.0 HEAD -- model/ZMSGProtocol.kt model/ZBootMessage.kt` is empty at 1bde12231 (SPEC draft 3 section 3).
 * - [kexSetsOfPass]: the parts of v2.13.0 `ChatViewModel.convertToConversations` that decide which txids enter the root's KEX
 *   and KEXACK sets: the hidden-row skip (lines 10297-10327: only an old received hidden transaction is read, and only for
 *   its answers, which never enter the sets; then `continue`), the one-unit-per-kind loop (10287, 10357-10365), and the fold
 *   (10454-10457 and 10510-10516: a mined KEX or KEXACK unit's txid, by its convId alone). The logs, the ZC-1121 flag and the
 *   answer list are dropped: they feed no set.
 */
internal object Frozen2130Bundle {
    private enum class MemoKind { KEX, KEXACK, ZBOOT, OTHER }

    private fun memoKind(memo: String): MemoKind {
        val text = memo.trim()
        return when {
            ZMSGProtocol.isKEXMessage(text) -> MemoKind.KEX
            ZMSGProtocol.isKEXAckMessage(text) -> MemoKind.KEXACK
            ZBootMessage.isBootMessage(text) -> MemoKind.ZBOOT
            else -> MemoKind.OTHER
        }
    }

    fun splitMemosByKind(memos: List<String>): List<List<String>> {
        val byKind = memos.groupBy(::memoKind)
        if (byKind.size <= 1) return listOf(memos)
        val handshakes =
            listOf(MemoKind.KEX, MemoKind.KEXACK, MemoKind.ZBOOT)
                .flatMap { byKind[it].orEmpty() }
                .map { listOf(it) }
        val rest = byKind[MemoKind.OTHER].orEmpty().takeIf { others -> others.any { it.isNotBlank() } }
        return if (rest == null) handshakes else handshakes + listOf(rest)
    }

    /** The KEX and the KEXACK sets, per convId, that one 2.13.0 pass over [txs] (with [hidden] ids) collects. */
    fun kexSetsOfPass(
        txs: List<FrozenTx>,
        hidden: Set<String>,
    ): Pair<Map<String, Set<String>>, Map<String, Set<String>>> {
        val scannedKexByConv = HashMap<String, MutableSet<String>>()
        val scannedKexAckByConv = HashMap<String, MutableSet<String>>()
        val memoReads = ArrayDeque(txs.map { it to null as List<String>? })
        while (memoReads.isNotEmpty()) {
            val (tx, memoUnit) = memoReads.removeFirst()
            val messageId = tx.id
            // Skip hidden messages (10297-10327): nothing of it reaches the fold.
            if (messageId in hidden) continue
            val txMemos = memoUnit ?: tx.memos
            if (txMemos.isEmpty()) continue
            val memos =
                if (memoUnit != null) {
                    memoUnit
                } else {
                    val units = splitMemosByKind(txMemos)
                    memoReads.addAll(0, units.drop(1).map { tx to it })
                    units.first()
                }
            val memoText = memos.joinToString("\n").trim()
            if (ZMSGProtocol.isKEXMessage(memoText) || ZMSGProtocol.isKEXAckMessage(memoText)) {
                val txIdStr = tx.id
                if (tx.minedHeight != null) {
                    val scanKex = ZMSGProtocol.parseKEXMessage(memoText)
                    val scanAck = if (scanKex == null) ZMSGProtocol.parseKEXAckMessage(memoText) else null
                    val convId = scanKex?.first ?: scanAck?.first
                    if (convId != null) {
                        if (ZMSGProtocol.isKEXMessage(memoText)) {
                            scannedKexByConv.getOrPut(convId) { mutableSetOf() }.add(txIdStr)
                        } else if (ZMSGProtocol.isKEXAckMessage(memoText)) {
                            scannedKexAckByConv.getOrPut(convId) { mutableSetOf() }.add(txIdStr)
                        }
                    }
                }
            }
        }
        return scannedKexByConv to scannedKexAckByConv
    }
}

/**
 * ZC-1274, ZC-1331 (compat-2124 rule 1): how a ZChat 2.12.4 phone (`v2.12.4`, a1fb4136f) reads one transaction, copied from
 * `git show v2.12.4:`.
 *
 * - [memoText]: v2.12.4 `ChatViewModel.kt` line 3271, `memos.joinToString("\n").trim()` (2.12.4 has no split by kind).
 * - [folds]: lines 3336-3349: a mined transaction whose joined text starts as a KEX or KEXACK folds its txid by the convId
 *   alone, before any check of the payload.
 * - [isKEXMessage], [isKEXAckMessage], [parseKEXMessage]: v2.12.4 `model/ZMSGProtocol.kt` lines 275-320 (the log dropped),
 *   with the constants of v2.12.4 lines 40 and 48 and 237-238 written out (`ZMSG|v4|`, 8, `KEX|`, `KEXACK|`).
 * - [offeredKey]: v2.12.4 `crypto/E2EEncryption.kt` lines 543-548 (parseKEXPayloadFull) and the address pick and verify of
 *   626-655 (parseKEXWire); `E2EEncryption.verify` is called live: the file's only change since v2.12.4 is one new constant
 *   (`git diff v2.12.4 HEAD -- crypto/E2EEncryption.kt`).
 */
internal object Frozen2124Bundle {
    private const val PREFIX_V4 = "ZMSG|v4|"
    private const val CONV_ID_LENGTH = 8
    private const val KEX_MARKER = "KEX|"
    private const val KEXACK_MARKER = "KEXACK|"

    fun memoText(memos: List<String>): String = memos.joinToString("\n").trim()

    fun isKEXMessage(memo: String): Boolean {
        if (!memo.startsWith(PREFIX_V4)) return false
        val afterPrefix = memo.removePrefix(PREFIX_V4)
        return afterPrefix.length > CONV_ID_LENGTH + 1 &&
            afterPrefix[CONV_ID_LENGTH] == '|' &&
            afterPrefix.substring(CONV_ID_LENGTH + 1).startsWith(KEX_MARKER)
    }

    fun isKEXAckMessage(memo: String): Boolean {
        if (!memo.startsWith(PREFIX_V4)) return false
        val afterPrefix = memo.removePrefix(PREFIX_V4)
        return afterPrefix.length > CONV_ID_LENGTH + 1 &&
            afterPrefix[CONV_ID_LENGTH] == '|' &&
            afterPrefix.substring(CONV_ID_LENGTH + 1).startsWith(KEXACK_MARKER)
    }

    fun parseKEXMessage(memo: String): Pair<String, String>? {
        if (!isKEXMessage(memo)) return null
        try {
            val afterPrefix = memo.removePrefix(PREFIX_V4)
            val parts = afterPrefix.split("|", limit = 4)
            if (parts.size < 4) return null
            val convId = parts[0]
            val kexPayload = parts[3]
            return Pair(convId, kexPayload)
        } catch (e: Exception) {
            return null
        }
    }

    /**
     * Whether a mined transaction with [memos] folds its txid into 2.12.4's KEX set (lines 3336-3349). A bundle carries no
     * KEXACK (SPEC draft 3 section 3), so the KEXACK half of that branch is not copied.
     */
    fun folds(memos: List<String>): Boolean = isKEXMessage(memoText(memos)) && parseKEXMessage(memoText(memos))?.first != null

    /** The key 2.12.4's handleKEXMessage would take from [memos] (a verified KEX payload), or null. */
    fun offeredKey(memos: List<String>): String? {
        val payload = parseKEXMessage(memoText(memos))?.second ?: return null
        if (!payload.startsWith("KEX:")) return null
        val parts = payload.removePrefix("KEX:").split(":")
        if (parts.size < 2) return null
        val publicKey = parts[0]
        val signature = parts[1]
        val payloadAddress = parts.drop(2).firstOrNull { it.length > 60 && it.startsWith("u1") } ?: return null
        val messageToVerify = payloadAddress + publicKey
        return publicKey.takeIf { E2EEncryption.verify(publicKey, messageToVerify, signature) }
    }
}
