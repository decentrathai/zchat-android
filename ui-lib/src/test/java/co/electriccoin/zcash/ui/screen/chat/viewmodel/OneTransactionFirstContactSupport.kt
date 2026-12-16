package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.common.repository.Transaction
import co.electriccoin.zcash.ui.common.repository.TransactionRepository
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EKeyPair
import co.electriccoin.zcash.ui.screen.chat.datasource.ConversationIdStoreFixture
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferencesImpl
import co.electriccoin.zcash.ui.screen.chat.model.Conversation
import co.electriccoin.zcash.ui.screen.chat.model.ZBootMessage
import co.electriccoin.zcash.ui.screen.chat.model.ZMSGProtocol
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ClaimMarkChat.Companion.RELAY
import kotlinx.coroutines.flow.MutableStateFlow
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.time.Instant
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

/**
 * ZC-1274 (SPEC draft 3, W-196) test support for the reader tests: one-transaction first contacts ("bundles") built from
 * today's memo builders, since no sender writes one yet (SPEC 2.1: "memos are today's, byte for byte, and all carry the same
 * own conversation id"), and the stores the real history pass ([HandshakePassFixture]) reads and writes for them.
 *
 * Builders (today's, called as the app calls them): the message is `ZMSGProtocol.createV4InitMessage`; the key exchange is
 * `ZMSGProtocol.createV4KEXMessage` over `E2EEncryption.createKEXPayload` (ChatViewModel.buildKexMemo; a first-contact KEX
 * carries the address, no relay fields); the ZBOOT is the version-3 `ZBootMessage` signed over `ZBootMessage.signedDataFor`
 * with the E2E key the KEX carries (ChatViewModel.zbootMemoFor).
 *
 * The SPEC 2.4 hold slot (`answerwaitboot:<peer>`) does not exist yet. Seam: every ZchatPreferences function whose name holds
 * `AnswerWait` (any case), and `forgetHeldBoots` and `findPeerByHeldBootNostrPubkey`, which SPEC 2.4 says also clear and
 * read that slot, are answered by a REAL [ZchatPreferencesImpl] ([BundleStores.slotStore]) over in-memory files, sharing the
 * fixture's conversation-id file, so the slot's format and signatures stay the implementer's. Everything is synthetic.
 */
internal object BundleMemos {
    const val TEXT = "synthetic words of a one-transaction first contact"

    /** The three memos of a bundle from [sender] under [convId], in the order Orchard may list them: message, KEX, ZBOOT. */
    fun of(
        convId: String,
        sender: String,
        keys: E2EKeyPair,
        relayKey: String,
        text: String = TEXT,
        epoch: Long = 0L,
    ): List<String> = listOf(message(convId, sender, text), kex(convId, sender, keys), zboot(convId, keys, relayKey, epoch))

    fun message(
        convId: String,
        sender: String,
        text: String = TEXT,
    ): String = ZMSGProtocol.createV4InitMessage(convId, sender, text)

    fun kex(
        convId: String,
        sender: String,
        keys: E2EKeyPair,
    ): String = ZMSGProtocol.createV4KEXMessage(convId, sender, E2EEncryption.createKEXPayload(sender, keys.publicKey, keys.privateKey))

    fun answer(
        convId: String,
        sender: String,
        keys: E2EKeyPair,
    ): String =
        ZMSGProtocol.createV4KEXAckMessage(convId, sender, E2EEncryption.createKEXAckPayload(sender, keys.publicKey, keys.privateKey))

    fun zboot(
        convId: String,
        keys: E2EKeyPair,
        relayKey: String,
        epoch: Long = 0L,
    ): String {
        val signed = ZBootMessage.signedDataFor(convId, relayKey, RELAY, epoch)
        return ZBootMessage(convId, relayKey, RELAY, E2EEncryption.sign(keys.privateKey, signed), epoch = epoch).serialize()
    }

    /** Every order of [memos] (Orchard shuffles outputs). */
    fun <T> orders(memos: List<T>): List<List<T>> =
        if (memos.size <= 1) {
            listOf(memos)
        } else {
            memos.indices.flatMap { i -> orders(memos.filterIndexed { j, _ -> j != i }).map { listOf(memos[i]) + it } }
        }
}

/**
 * The stores a bundle test reads: [ClaimMarkMaps] (relay binding, epochs, claim slots), the root's txid sets and scalars
 * (setKexTxIds, setKexAckTxIds, setE2EKexTxId, setE2EKexAckTxId), every call by name ([calls]), per-test answers
 * ([answers]), and the SPEC 2.4 slot on a real store ([slotStore]). Install with [install].
 */
internal class BundleStores(
    private val f: HandshakePassFixture,
) {
    val maps = ClaimMarkMaps(f.prefs.e2ePeerKey, f.prefs.askedKey)
    val kexSets = ConcurrentHashMap<String, Set<String>>()
    val ackSets = ConcurrentHashMap<String, Set<String>>()
    val kexScalar = ConcurrentHashMap<String, String>()
    val ackScalar = ConcurrentHashMap<String, String>()
    val calls: MutableList<Pair<String, List<Any?>>> = Collections.synchronizedList(mutableListOf())
    val answers = ConcurrentHashMap<String, (Array<Any?>) -> Any?>()

    /**
     * When true, the ZC-1346 Accept-waiting slot also lives on [slotStore]: `holdAcceptWaitingBoot` is answered there and
     * every `setInboundKexAwaitingAccept` is copied there (and still reaches the fixture's store). ZC-2895
     * ([test-change-ok: the fix reads the stored slot at settle]): `getAcceptWaitingBoot` is then read there too.
     */
    @Volatile var realAcceptSlot = false

    /** A real store for the SPEC 2.4 slot, over in-memory files; its conversation ids are the fixture's. */
    val slotStore: ZchatPreferencesImpl = realStore(f.ids.file)

    fun install() {
        f.extra = { method, args -> handle(method, args) }
    }

    fun called(name: String): List<List<Any?>> = synchronized(calls) { calls.filter { it.first == name }.map { it.second } }

    @Suppress("UNCHECKED_CAST")
    private fun handle(
        method: Method,
        a: Array<Any?>,
    ): Any? {
        calls += method.name to a.toList()
        answers[method.name]?.let { return it(a) }
        val name = method.name
        if (realAcceptSlot && name == "setInboundKexAwaitingAccept") slotStore.setInboundKexAwaitingAccept(a[0] as String, a[1] as String?)
        if (realAcceptSlot && name == "holdAcceptWaitingBoot") return slotStore.holdAcceptWaitingBoot(a[0] as String, a[1] as String)
        if (realAcceptSlot && name == "getAcceptWaitingBoot") return slotStore.getAcceptWaitingBoot(a[0] as String)
        if (name.contains("AnswerWait", ignoreCase = true) || name == "forgetHeldBoots" || name == "findPeerByHeldBootNostrPubkey") {
            return try {
                method.invoke(slotStore, *a)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        }
        return when (name) {
            "setKexTxIds" -> kexSets.put(a[0] as String, (a[1] as Set<String>).toSet()).let { Unit }
            "getKexTxIds" -> kexSets[a[0] as String] ?: emptySet<String>()
            "setKexAckTxIds" -> ackSets.put(a[0] as String, (a[1] as Set<String>).toSet()).let { Unit }
            "getKexAckTxIds" -> ackSets[a[0] as String] ?: emptySet<String>()
            "setE2EKexTxId" -> scalar(kexScalar, a)
            "getE2EKexTxId" -> kexScalar[a[0] as String]
            "setE2EKexAckTxId" -> scalar(ackScalar, a)
            "getE2EKexAckTxId" -> ackScalar[a[0] as String]
            else -> maps.handle(method, a)
        }
    }

    private fun scalar(
        map: ConcurrentHashMap<String, String>,
        a: Array<Any?>,
    ): Any? {
        val value = a[1] as String?
        if (value == null) map.remove(a[0] as String) else map[a[0] as String] = value
        return if (a.size > 2) true else null
    }

    companion object {
        /** A [ZchatPreferencesImpl] made without its constructor: every file in memory, [convIds] its conversation-id file. */
        fun realStore(convIds: ConversationIdStoreFixture.RecordingPrefs): ZchatPreferencesImpl {
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val unsafe =
                unsafeClass
                    .getDeclaredField("theUnsafe")
                    .apply { isAccessible = true }
                    .get(null)
            val impl =
                unsafeClass
                    .getMethod("allocateInstance", Class::class.java)
                    .invoke(unsafe, ZchatPreferencesImpl::class.java) as ZchatPreferencesImpl
            for (field in ZchatPreferencesImpl::class.java.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                field.isAccessible = true
                when {
                    field.name == "convMappingPrefs" -> field.set(impl, convIds)
                    field.type == android.content.SharedPreferences::class.java ->
                        field.set(impl, ConversationIdStoreFixture.RecordingPrefs())
                    field.type == Any::class.java && field.get(impl) == null -> field.set(impl, Any())
                    field.name == "_e2eHandshakeTicks" -> field.set(impl, MutableStateFlow(0L))
                }
            }
            return impl
        }
    }
}

/** From here the repository answers the labelled transactions with these memos, in this order, and the rest as before. */
internal fun HandshakePassFixture.bundleMemos(byLabel: Map<String, List<String>>) {
    val field = ChatViewModel::class.java.getDeclaredField("transactionRepository").apply { isAccessible = true }
    val inner = field.get(vm)
    val byTx = byLabel.mapKeys { txid(it.key) }
    val wrapped =
        Proxy.newProxyInstance(
            TransactionRepository::class.java.classLoader,
            arrayOf(TransactionRepository::class.java),
        ) { _, method, args ->
            val mixed = (args?.firstOrNull() as? Transaction)?.let { byTx[it.id.txIdString()] }
            if (method.name == "getMemos" && mixed != null) {
                mixed
            } else {
                try {
                    method.invoke(inner, *(args ?: emptyArray()))
                } catch (e: InvocationTargetException) {
                    throw e.targetException
                }
            }
        }
    PaymentHarness.setField(vm, "transactionRepository", wrapped)
}

/** One more real pass over the fixture's list (with its hidden set), and the texts of every row it lists. */
@Suppress("UNCHECKED_CAST")
internal suspend fun HandshakePassFixture.listedTexts(): List<String> {
    val method =
        ChatViewModel::class.java.declaredMethods
            .single { it.name == "convertToConversations" && it.parameterCount == 7 }
            .apply { isAccessible = true }
    val txs =
        (
            HandshakePassFixture::class.java
                .getDeclaredField("txs")
                .apply { isAccessible = true }
                .get(this) as List<Transaction>
        ).sortedBy { it.timestamp ?: Instant.MIN }
    val hiddenIds = hidden.mapTo(HashSet()) { txid(it) }
    val listed =
        suspendCoroutineUninterceptedOrReturn<Any?> { continuation ->
            try {
                val pending = PaymentHarness.pendingMessages(vm)
                method.invoke(vm, txs, HandshakePassFixture.SELF, hiddenIds, pending, emptySet<String>(), true, continuation)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        } as List<Conversation>
    idle()
    return listed.flatMap { it.messages }.map { it.text }
}

/** attributeBoot([raw]) on the fixture's ViewModel: a ZBOOT that came over the relays from a key no contact holds. */
internal fun HandshakePassFixture.relayBoot(raw: String): String? {
    val method = ChatViewModel::class.java.getDeclaredMethod("attributeBoot", String::class.java).apply { isAccessible = true }
    return try {
        method.invoke(vm, raw) as String?
    } catch (e: InvocationTargetException) {
        throw e.targetException
    }
}
