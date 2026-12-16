package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * ZC-2635, ZC-2637, ZC-2639, ZC-2640 — [world]'s store with the quoted-ZBOOT allowance's owner row kept on disk as the
 * real store keeps it (`setZbootQuotedRow` / `getZbootQuotedRow`; [ReRoutedFirstMessageChat]'s store drops it) and every
 * owner row written recorded ([ownerRows]). The allowance itself stays in [ReRoutedFirstMessageChat.quoted]. Optionally
 * [relayKey] answers the contact's relay key (null: unknown, so a first-message question quotes our ZBOOT). Synthetic only.
 */
internal class ZbootOwnerRowStore(
    world: ReRoutedFirstMessageChat,
) {
    private val peer = world.peer
    private val inner = world.prefs
    private val owner = ConcurrentHashMap<String, String>()

    /** Every owner row the store was given for the contact's allowance, in order (null: cleared). */
    val ownerRows: MutableList<String?> = Collections.synchronizedList(mutableListOf())

    @Volatile var relayKey: String? = null

    /** The owner row on disk now. */
    fun ownerRow(): String? = owner[peer]

    val prefs: ZchatPreferences =
        Proxy.newProxyInstance(
            ZchatPreferences::class.java.classLoader,
            arrayOf(ZchatPreferences::class.java),
        ) { p, method, args ->
            val forPeer = args?.firstOrNull() == peer
            when {
                forPeer && method.name == "getPeerNostrPubkey" && relayKey != null -> relayKey
                forPeer && method.name == "getZbootQuotedRow" -> owner[peer]
                forPeer && method.name == "setZbootQuotedRow" -> {
                    val row = args[1] as String?
                    ownerRows += row
                    if (row == null) owner.remove(peer) else owner[peer] = row
                    true
                }
                method.name == "toString" -> "ZbootOwnerRowStore"
                method.name == "hashCode" -> System.identityHashCode(p)
                method.name == "equals" -> p === args?.get(0)
                else ->
                    try {
                        method.invoke(inner, *(args ?: emptyArray()))
                    } catch (e: InvocationTargetException) {
                        throw e.targetException
                    }
            }
        } as ZchatPreferences

    /** Installs this store on [vm]. */
    fun on(vm: ChatViewModel): ChatViewModel {
        PaymentHarness.setField(vm, "zchatPreferences", prefs)
        return vm
    }

    /** Whether [rowId] is a stored row of the contact. */
    fun rowOnDisk(rowId: String?): Boolean = rowId != null && inner.getPendingMessages().any { it.id == rowId }

    companion object {
        /** What the chat screen shows the Accept of the contact's request as: our KEXACK, plus our ZBOOT if it may go on-chain. */
        fun acceptTransactions(
            vm: ChatViewModel,
            peer: String,
        ): Int = vm.chatRequestAcceptTransactions(peer)
    }
}
