package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.crypto.SeedDerivedE2EKeyProvider
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.AutomaticSetupQueue
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakeHarness.awaitIdle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ZC-2930 (FABLE_REVIEW_b27211697.md, findings 1 and 2). Money-path rule 1: a setup is paid only on an answer that named
 * its count and price, never later under the standing consent.
 *
 * b27211697 voids an unanswered received-KEX mark only inside the contact's KEXACK handler, once per txid. Two stored
 * states keep the mark after that KEXACK was already processed, and the responder retry then pays one unquoted KEXACK:
 * - a1: the state an earlier build (2.12.4 too) left, written directly: its Reset done (our new key, our sent-KEXACK mark
 *   cleared), the contact's same-key KEXACK already processed there (its txid in the processed-txid record and the
 *   KEXACK txid record, the contact's key stored), the received-KEX mark still set, our answer never paid. This build
 *   starts; a chat open and a block under the standing consent: 0 KEXACK.
 * - b1: on this build the contact's same-key KEXACK is handled (the void runs), but the void's write is lost to a kill:
 *   the mark is put back after the handler, the processed-txid record kept; a restart; a chat open and a block: 0 KEXACK.
 * - c1 (control, green before and after the fix): a genuinely owed answer (the contact's KEX received and processed, no
 *   KEXACK from the contact, our answer unpaid) still pays exactly one KEXACK under the consent.
 * - g1..g4 (finding 2, green guards at b27211697): the handler's void keeps the mark while a key waits for Accept, while
 *   our KEXACK is in flight, once we answered that key, and when the mark names another key.
 *
 * Fixtures: [ResetOwedChat] as in ARefusedPutBackOrAnEarlierBuildsResetPaysNothingUnquotedTest e1, with [AckStore] keeping
 * the received-KEX mark, the processed-txid record, the KEX/KEXACK txid records and the Accept hold. Every address, key
 * and txid is synthetic; assertions are counts and booleans only, never a key or an address.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AnAnsweredSameKeyKexAckPaysNoKexAckFromStoredStateTest {
    private val sendScopes = SendHarnessScopes()
    private val scheduler = TestCoroutineScheduler()

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher(scheduler))
        endProcess()
        FirstMessagePlanChat.resetOwedKexState()
        NostrChatBridge.unregisterPublisher()
        kexAckInFlight().clear()
    }

    @After
    fun tearDown() {
        kexAckInFlight().clear()
        NostrChatBridge.unregisterPublisher()
        sendScopes.close()
        Dispatchers.resetMain()
        endProcess()
        FirstMessagePlanChat.resetOwedKexState()
    }

    // ---- ZC-2930 RED ----

    @Test
    fun `a1 - ZC-2930 - an earlier build processed the same-key KEXACK, left the mark - chat open and a block pay no KEXACK`() =
        runBlocking {
            val peer = SyntheticUnifiedAddress.mainnet(seed = 293001)
            val chat = ResetOwedChat(peer, consent = true)
            val store = AckStore(chat.store)
            val contact = E2EEncryption.generateKeyPair()
            // As the earlier build left it: its Reset (our new key, its KEX paid and mined; sent-KEXACK and ZBOOT marks
            // cleared), then the contact's KEXACK carrying the same key processed there (txid recorded, key stored), the
            // received-KEX mark of the contact's KEX we once answered still set. Our answer to that mark was never paid.
            val ours = E2EEncryption.generateKeyPair()
            chat.store.setE2EOurKeys(peer, ours.publicKey, ours.privateKey)
            chat.store.setSentKexAckPubkey(peer, null)
            chat.store.setSentNostrBootPubkey(peer, null)
            chat.peerKeys[peer] = contact.publicKey
            store.processed += KEXACK_TX
            store.processed += OUR_KEX_TX
            store.kexAckTx[peer] = KEXACK_TX
            store.kexAckTxSet[peer] = setOf(KEXACK_TX)
            store.kexTx[peer] = OUR_KEX_TX
            store.kexTxSet[peer] = setOf(OUR_KEX_TX)
            store.receivedKex[peer] = contact.publicKey
            store.receivedKexConvId[peer] = ResetFixture.CONV_ID

            // This build starts.
            val vm = wired(chat, store)
            assertTrue("fixture: the received-KEX mark stands at start", store.receivedKex[peer] == contact.publicKey)
            chatOpenAndABlock(chat, vm)
            assertEquals(
                "an earlier build processed the contact's same-key KEXACK (it answers our KEX) and left the received-KEX " +
                    "mark; at this build's chat open and block we sent ${chat.seam.submittedOf("OTHER")} KEXACK " +
                    "(proposals ${chat.seam.otherAnswered.get()}) under the standing consent, outside any answer (ZC-2930 a)",
                0,
                chat.seam.submittedOf("OTHER"),
            )
        }

    @Test
    fun `b1 - ZC-2930 - the void of the same-key KEXACK lost to a kill - after a restart chat open and a block pay no KEXACK`() =
        runBlocking {
            val peer = SyntheticUnifiedAddress.mainnet(seed = 293002)
            val chat = ResetOwedChat(peer, consent = true)
            val store = AckStore(chat.store)
            val contact = E2EEncryption.generateKeyPair()
            earlierBuildsReset(chat, store, contact.publicKey)
            val vm = wired(chat, store)

            // On this build the contact's same-key KEXACK is handled: the void runs.
            chat.kexAckFromContact(vm, contact, txId = KEXACK_TX)
            awaitIdle(vm)
            assertTrue("fixture: the contact's KEXACK was not taken", chat.peerKeys[peer] == contact.publicKey)
            assertTrue("fixture: the KEXACK txid was not recorded as processed", KEXACK_TX in store.processed)
            assertTrue("fixture: the handler's void did not run", store.receivedKex[peer] == null)

            // The void's write is lost to a kill (its apply() never reached the disk): the mark as before, the processed-
            // txid record kept. A restart: a new screen over the same store.
            store.receivedKex[peer] = contact.publicKey
            store.receivedKexConvId[peer] = ResetFixture.CONV_ID
            ResetOwedChat.kill(vm)
            endProcess()
            val restarted = wired(chat, store)
            chatOpenAndABlock(chat, restarted)
            assertEquals(
                "the void of the received-KEX mark by the contact's same-key KEXACK was lost to a kill; after a restart, " +
                    "a chat open and a block we sent ${chat.seam.submittedOf("OTHER")} KEXACK (proposals " +
                    "${chat.seam.otherAnswered.get()}) under the standing consent, outside any answer (ZC-2930 b)",
                0,
                chat.seam.submittedOf("OTHER"),
            )
        }

    // ---- control (green before and after) ----

    @Test
    fun `c1 - control - a genuinely owed answer to the contact's KEX still pays exactly one KEXACK under the consent`() =
        runBlocking {
            val peer = SyntheticUnifiedAddress.mainnet(seed = 293003)
            val chat = ResetOwedChat(peer, consent = true)
            val store = AckStore(chat.store)
            val contact = E2EEncryption.generateKeyPair()
            // The contact's KEX received and processed (its key stored, the responder mark set); no KEXACK from the
            // contact; our answer not paid (sent-KEXACK mark clear), as a kill before the answer's submit leaves it.
            chat.store.setSentKexAckPubkey(peer, null)
            chat.peerKeys[peer] = contact.publicKey
            store.processed += CONTACT_KEX_TX
            store.kexTx[peer] = CONTACT_KEX_TX
            store.kexTxSet[peer] = setOf(CONTACT_KEX_TX)
            store.receivedKex[peer] = contact.publicKey
            store.receivedKexConvId[peer] = ResetFixture.CONV_ID

            val vm = wired(chat, store)
            chatOpenAndABlock(chat, vm, awaitSubmit = true)
            assertEquals(
                "a genuinely owed answer to the contact's KEX (no KEXACK from it) must still be paid once under the " +
                    "standing consent; sent ${chat.seam.submittedOf("OTHER")} (control)",
                1,
                chat.seam.submittedOf("OTHER"),
            )
        }

    // ---- finding 2: the void's guards keep the mark (green at b27211697) ----

    @Test
    fun `g1 - guard - a key waiting for Accept keeps the received-KEX mark`() =
        runBlocking {
            val peer = SyntheticUnifiedAddress.mainnet(seed = 293011)
            val chat = ResetOwedChat(peer, consent = true)
            val store = AckStore(chat.store)
            val contact = E2EEncryption.generateKeyPair()
            earlierBuildsReset(chat, store, contact.publicKey)
            store.awaitingAccept[peer] = contact.publicKey
            val vm = wired(chat, store)
            chat.kexAckFromContact(vm, contact, txId = KEXACK_TX)
            awaitIdle(vm)
            assertTrue("fixture: the KEXACK txid was not recorded as processed", KEXACK_TX in store.processed)
            assertTrue("fixture: the contact's KEXACK was not taken", chat.peerKeys[peer] == contact.publicKey)
            assertTrue(
                "a key waiting for Accept: the same-key KEXACK voided the received-KEX mark (its Accept is quoted)",
                store.receivedKex[peer] == contact.publicKey && store.receivedKexConvId[peer] == ResetFixture.CONV_ID,
            )
        }

    @Test
    fun `g2 - guard - our KEXACK in flight keeps the received-KEX mark`() =
        runBlocking {
            val peer = SyntheticUnifiedAddress.mainnet(seed = 293012)
            val chat = ResetOwedChat(peer, consent = true)
            val store = AckStore(chat.store)
            val contact = E2EEncryption.generateKeyPair()
            earlierBuildsReset(chat, store, contact.publicKey)
            val vm = wired(chat, store)
            kexAckInFlight().add(peer)
            try {
                chat.kexAckFromContact(vm, contact, txId = KEXACK_TX)
                awaitIdle(vm)
            } finally {
                kexAckInFlight().remove(peer)
            }
            assertTrue("fixture: the contact's KEXACK was not taken", chat.peerKeys[peer] == contact.publicKey)
            assertTrue(
                "our KEXACK in flight: the same-key KEXACK voided the received-KEX mark",
                store.receivedKex[peer] == contact.publicKey && store.receivedKexConvId[peer] == ResetFixture.CONV_ID,
            )
        }

    @Test
    fun `g3 - guard - a key we already answered keeps the received-KEX mark`() =
        runBlocking {
            val peer = SyntheticUnifiedAddress.mainnet(seed = 293013)
            val chat = ResetOwedChat(peer, consent = true)
            val store = AckStore(chat.store)
            val contact = E2EEncryption.generateKeyPair()
            earlierBuildsReset(chat, store, contact.publicKey)
            chat.store.setSentKexAckPubkey(peer, contact.publicKey)
            val vm = wired(chat, store)
            chat.kexAckFromContact(vm, contact, txId = KEXACK_TX)
            awaitIdle(vm)
            assertTrue("fixture: the contact's KEXACK was not taken", chat.peerKeys[peer] == contact.publicKey)
            assertTrue(
                "a key we already answered: the same-key KEXACK voided the received-KEX mark",
                store.receivedKex[peer] == contact.publicKey && store.receivedKexConvId[peer] == ResetFixture.CONV_ID,
            )
        }

    @Test
    fun `g4 - guard - a mark naming another key is kept by the KEXACK`() =
        runBlocking {
            val peer = SyntheticUnifiedAddress.mainnet(seed = 293014)
            val chat = ResetOwedChat(peer, consent = true)
            val store = AckStore(chat.store)
            val contact = E2EEncryption.generateKeyPair()
            val other = E2EEncryption.generateKeyPair()
            earlierBuildsReset(chat, store, other.publicKey)
            val vm = wired(chat, store)
            chat.kexAckFromContact(vm, contact, txId = KEXACK_TX)
            awaitIdle(vm)
            assertTrue("fixture: the contact's KEXACK was not taken", chat.peerKeys[peer] == contact.publicKey)
            assertTrue(
                "a mark naming another key: the KEXACK voided it",
                store.receivedKex[peer] == other.publicKey && store.receivedKexConvId[peer] == ResetFixture.CONV_ID,
            )
        }

    // ---- steps ----

    /**
     * The state an earlier build's Reset left (as ARefusedPutBack… e1): our new key, the contact's key wiped, our
     * sent-KEXACK and ZBOOT marks cleared, the received-KEX mark of [markKey] still set.
     */
    private fun earlierBuildsReset(
        chat: ResetOwedChat,
        store: AckStore,
        markKey: String,
    ) {
        val ours = E2EEncryption.generateKeyPair()
        chat.store.setE2EOurKeys(chat.peer, ours.publicKey, ours.privateKey)
        chat.peerKeys.remove(chat.peer)
        chat.store.setSentKexAckPubkey(chat.peer, null)
        chat.store.setSentNostrBootPubkey(chat.peer, null)
        store.receivedKex[chat.peer] = markKey
        store.receivedKexConvId[chat.peer] = ResetFixture.CONV_ID
    }

    /** A screen of [chat] over [store]. */
    private suspend fun wired(
        chat: ResetOwedChat,
        store: AckStore,
    ): ChatViewModel {
        val vm = chat.viewModel()
        AutoSpendVm.setField(vm, "zchatPreferences", store.proxy)
        AutoSpendVm.setField(vm, "seedKeyProvider", SeedDerivedE2EKeyProvider(store.proxy) { null })
        AutoSpendVm.setField(vm, "messageProcessors", ConcurrentHashMap<String, Any>())
        return vm
    }

    /** The chat opens under the standing consent (owed-KEX re-arm, bootstrap, responder retry), then a block. */
    private suspend fun chatOpenAndABlock(
        chat: ResetOwedChat,
        vm: ChatViewModel,
        awaitSubmit: Boolean = false,
    ) {
        chat.openChat(vm)
        awaitIdle(vm)
        vm.ensureNostrBootstrapSent(chat.peer)
        awaitIdle(vm)
        vm.retryKexAckIfResponder(chat.peer)
        awaitIdle(vm)
        chat.tick(vm)
        awaitIdle(vm)
        withTimeoutOrNull(SETTLE_MS) {
            while (chat.seam.submitted.isEmpty()) delay(POLL_MS)
        }
        awaitIdle(vm)
        if (awaitSubmit) withTimeoutOrNull(SETTLE_MS) { while (chat.seam.submittedOf("OTHER") < 1) delay(POLL_MS) }
    }

    private fun endProcess() {
        LedgerProcess.reset()
        AutoSpendVm.setHistoryRead(true)
        AutomaticSetupQueue.clearAll()
        for (field in AutomaticSetupQueue::class.java.declaredFields) {
            field.isAccessible = true
            (runCatching { field.get(AutomaticSetupQueue) }.getOrNull() as? AtomicBoolean)?.set(false)
        }
    }

    /** ChatViewModel's process-wide KEXACK in-flight claims (one per contact). */
    @Suppress("UNCHECKED_CAST")
    private fun kexAckInFlight(): MutableSet<String> =
        ChatViewModel::class.java
            .getDeclaredField("kexAckInFlight")
            .apply { isAccessible = true }
            .get(null) as MutableSet<String>

    // ---- fixture ----

    /**
     * [delegate] with, kept in maps: the responder mark (received-KEX key and conversation id), the processed KEX/KEXACK
     * txid record, the per-contact KEX and KEXACK txid records (scalar and set) and the Accept hold.
     */
    private class AckStore(
        private val delegate: ZchatPreferences,
    ) {
        val receivedKex = ConcurrentHashMap<String, String>()
        val receivedKexConvId = ConcurrentHashMap<String, String>()
        val processed: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val kexTx = ConcurrentHashMap<String, String>()
        val kexAckTx = ConcurrentHashMap<String, String>()
        val kexTxSet = ConcurrentHashMap<String, Set<String>>()
        val kexAckTxSet = ConcurrentHashMap<String, Set<String>>()
        val awaitingAccept = ConcurrentHashMap<String, String>()

        @Suppress("CyclomaticComplexMethod")
        val proxy: ZchatPreferences =
            Proxy.newProxyInstance(ZchatPreferences::class.java.classLoader, arrayOf(ZchatPreferences::class.java)) { p, method, args ->
                val a = args ?: emptyArray()
                when (method.name) {
                    "hashCode" -> System.identityHashCode(p)
                    "equals" -> p === a.getOrNull(0)
                    "toString" -> "AckStore"
                    "getReceivedKexPubkey" -> receivedKex[a[0] as String]
                    "setReceivedKexPubkey" -> put(receivedKex, a[0] as String, a[1] as String?)
                    "getReceivedKexConvId" -> receivedKexConvId[a[0] as String]
                    "setReceivedKexConvId" -> put(receivedKexConvId, a[0] as String, a[1] as String?)
                    "hasProcessedKexTx" -> a[0] in processed
                    "markKexTxProcessed" -> {
                        processed += a[0] as String
                        null
                    }
                    "getE2EKexTxId" -> kexTx[a[0] as String]
                    "setE2EKexTxId" -> put(kexTx, a[0] as String, a[1] as String)
                    "removeE2EKexTxId" -> put(kexTx, a[0] as String, null)
                    "getE2EKexAckTxId" -> kexAckTx[a[0] as String]
                    "setE2EKexAckTxId" -> put(kexAckTx, a[0] as String, a[1] as String)
                    "removeE2EKexAckTxId" -> put(kexAckTx, a[0] as String, null)
                    "getKexTxIds" -> kexTxSet[a[0] as String] ?: emptySet<String>()
                    "getKexAckTxIds" -> kexAckTxSet[a[0] as String] ?: emptySet<String>()
                    "setKexTxIds" -> {
                        @Suppress("UNCHECKED_CAST")
                        kexTxSet[a[0] as String] = (a[1] as Set<String>).toSet()
                        null
                    }
                    "setKexAckTxIds" -> {
                        @Suppress("UNCHECKED_CAST")
                        kexAckTxSet[a[0] as String] = (a[1] as Set<String>).toSet()
                        null
                    }
                    "clearKexTxIds" -> {
                        kexTxSet.remove(a[0] as String)
                        kexAckTxSet.remove(a[0] as String)
                        null
                    }
                    "getInboundKexAwaitingAccept" -> awaitingAccept[a[0] as String]
                    "setInboundKexAwaitingAccept" -> {
                        put(awaitingAccept, a[0] as String, a[1] as String?)
                        true
                    }
                    else ->
                        try {
                            method.invoke(delegate, *a)
                        } catch (e: InvocationTargetException) {
                            throw e.targetException
                        }
                }
            } as ZchatPreferences

        private fun put(
            map: ConcurrentHashMap<String, String>,
            key: String,
            value: String?,
        ): Any? {
            if (value == null) map.remove(key) else map[key] = value
            return null
        }
    }

    private companion object {
        const val SETTLE_MS = 2_000L
        const val POLL_MS = 10L
        const val KEXACK_TX = "synthetic-zc2930-contact-kexack-01"
        const val OUR_KEX_TX = "synthetic-zc2930-our-kex-01"
        const val CONTACT_KEX_TX = "synthetic-zc2930-contact-kex-01"
    }
}
