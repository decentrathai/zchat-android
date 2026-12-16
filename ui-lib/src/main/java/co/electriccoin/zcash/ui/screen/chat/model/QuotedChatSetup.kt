package co.electriccoin.zcash.ui.screen.chat.model

/**
 * ZC-1272 — what the one price question of a chat covered, leg by leg (zatoshi, the whole transaction), kept on disk from
 * Pay until each leg is paid. A null leg was not in the question and is never paid under it. Pay never writes the standing
 * handshake consent: this record is for one contact only.
 *
 * ZC-1348: [account] is the account that answered the question (GetDefaultUnifiedAddressUseCase.accountKeyOf). The store
 * outlives an account switch and a restore, and no other account's wallet pays under this answer. Every writer names it.
 *
 * ZC-2216 (money-path rule 2): [ownerRow] is the unsent row the question was asked for, when there is one (a stopped
 * row's Retry Pay). A spend of these legs is refused once that row is deleted. Stored as a 5th field
 * (`kex|message|zboot|account|ownerRow`). ZC-2231: the account that paid stays in field 4 beside the owner (an empty
 * field only when none was named; the owner row's accepted account then stands in for it). A record without an owner
 * (2.12.4, 2.13.0, every ownerless writer) keeps the 3- or 4-field form and pays as before.
 */
data class QuotedChatSetup(
    val kex: Long? = null,
    val message: Long? = null,
    val zboot: Long? = null,
    val account: String? = null,
    val ownerRow: String? = null,
) {
    val isEmpty: Boolean get() = kex == null && message == null && zboot == null

    fun encode(): String {
        val legs = listOf(kex, message, zboot).map { it?.toString().orEmpty() }
        return (if (ownerRow == null) legs + listOfNotNull(account) else legs + account.orEmpty() + ownerRow).joinToString(SEPARATOR)
    }

    companion object {
        private const val SEPARATOR = "|"
        private const val LEGS = 3
        private const val ACCOUNT = 3
        private const val OWNER = 4

        /** Null for nothing stored or for anything that does not read as three legs, an account and an owner. */
        fun decode(stored: String?): QuotedChatSetup? {
            val parts = stored?.split(SEPARATOR)?.takeIf { it.size in LEGS..LEGS + 2 } ?: return null
            val legs = parts.take(LEGS).map { part -> if (part.isEmpty()) null else part.toLongOrNull() ?: return null }
            return QuotedChatSetup(
                legs[0],
                legs[1],
                legs[2],
                parts.getOrNull(ACCOUNT)?.takeIf { it.isNotEmpty() },
                parts.getOrNull(OWNER)?.takeIf { it.isNotEmpty() },
            ).takeUnless { it.isEmpty }
        }
    }
}
