package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import java.lang.reflect.InvocationTargetException

/**
 * ZC-2216 Rev 2 (design ZC2216_DESIGN.md, R1) — covered legs and a ZBOOT allowance that name the row they were quoted for,
 * written as the fixed product writers write them, by name, so the fixtures compile before the owner API exists:
 * - the record `kex|message|zboot|account|ownerRow`, with `account` the account that paid beside `ownerRow` (R1 as amended
 *   for ZC-2231: the account stays beside the owner), or an empty field for a record that names none;
 * - `setZbootQuotedRow(peer, rowId)`, called by reflection while ZchatPreferences has no such method (then it writes
 *   nothing and answers false).
 *
 * Until the product reads a 5-part record (R1), such a record decodes as "nothing covered": a fixture seeded this way pays
 * nothing for that reason alone, so its expectations bind only once the implementer's decode is in.
 */
internal object OwnedQuotedSetup {
    /** The R1 record: legs [kex] and [zboot] (null: not covered), no message leg, paid by [account], owned by [ownerRow]. */
    fun legs(
        kex: Long?,
        zboot: Long?,
        ownerRow: String,
        account: String? = null,
    ): String = listOf(kex?.toString().orEmpty(), "", zboot?.toString().orEmpty(), account.orEmpty(), ownerRow).joinToString("|")

    /** `setZbootQuotedRow(peer, rowId)` on [store] if the interface has it; false when it does not, or the write was refused. */
    fun writeAllowanceRow(
        store: ZchatPreferences,
        peer: String,
        rowId: String?,
    ): Boolean {
        val writer =
            ZchatPreferences::class.java.methods.firstOrNull { it.name == "setZbootQuotedRow" && it.parameterCount == 2 }
                ?: return false
        return try {
            writer.invoke(store, peer, rowId) != false
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }
}
