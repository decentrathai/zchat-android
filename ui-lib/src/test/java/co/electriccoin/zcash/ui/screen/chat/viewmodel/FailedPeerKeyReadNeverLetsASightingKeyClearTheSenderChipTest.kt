package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.model.ChatMessage
import co.electriccoin.zcash.ui.screen.chat.model.MessageAuthentication
import co.electriccoin.zcash.ui.screen.chat.model.UnverifiedChip
import co.electriccoin.zcash.ui.screen.chat.viewmodel.HandshakePassFixture.Companion.NEW
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.time.Instant

/**
 * ZC-2897 (GPT review of fix/2131-tunnelheader 57fa8e839..ac57b1db6): ChatViewModel.markRowsBeforeContactKex reads the
 * contact's stored key with `runCatching { getE2EPeerPublicKey(peer) }.getOrNull()`, so a storage read that FAILS is taken
 * as "no key stored yet" and the ZC-2877 fallback (the one key all of the chat's sightings carry) applies. A chat whose
 * real key A is stored, whose pass sees only an attacker's key exchange with key B under the chat's id (no KEXACK of the
 * chat), then has the attacker transaction's unauthenticated row marked pre-session: its "Sender not verified" chip goes.
 *
 * Over the REAL ViewModel of [HandshakePassFixture] with the [BundleStores] answers seam:
 * - RED: key A stored, its read throws in the marking step, one sighting of key B and a row in that transaction: the row
 *   stays not pre-session and keeps the SENDER chip.
 * - Control (true before and after the fix): no key stored (the read returns null), one consistent sighting key: the row
 *   of the key exchange's own transaction is marked pre-session (ZC-2877 first contact), no chip.
 * - Control (true before and after the fix): key A read fine, one sighting of key B: nothing is marked.
 *
 * Asserts print booleans only, never a key. Every address, key, id and txid is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FailedPeerKeyReadNeverLetsASightingKeyClearTheSenderChipTest {
    private val sendScopes = SendHarnessScopes()
    private val scheduler = TestCoroutineScheduler()
    private val peer = SyntheticUnifiedAddress.mainnet(seed = 289701)

    private companion object {
        const val CONV = "ZC2897A1"
        const val TX = "zc2897-attacker-tx"
        const val TEXT = "synthetic attacker row 2897"
        const val HEIGHT = NEW + 20
    }

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher(scheduler))
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        NostrChatBridge.unregisterPublisher()
    }

    @After
    fun tearDown() {
        NostrChatBridge.unregisterPublisher()
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
    }

    private enum class StoredKey { READ_FAILS, ABSENT, READ_OK }

    /**
     * Runs markRowsBeforeContactKex over one received KEX sighting of key B (txid [TX], at [HEIGHT], under [CONV] mapped to
     * the peer) and the peer's one unauthenticated row in that transaction, with the stored key per [stored]. Returns the row.
     */
    private suspend fun markedRow(stored: StoredKey): ChatMessage {
        val f = HandshakePassFixture(scheduler, peer)
        val s = BundleStores(f).also { it.install() }
        f.open()
        f.ids.store.setConversationMapping(CONV, peer)
        val keyA = E2EEncryption.generateKeyPair().publicKey
        val keyB = E2EEncryption.generateKeyPair().publicKey
        when (stored) {
            StoredKey.READ_FAILS -> {
                f.prefs.e2ePeerKey[peer] = keyA
                s.answers["getE2EPeerPublicKey"] = { throw IllegalStateException("synthetic storage read failure") }
            }
            StoredKey.ABSENT -> f.prefs.e2ePeerKey.remove(peer)
            StoredKey.READ_OK -> f.prefs.e2ePeerKey[peer] = keyA
        }
        val row =
            ChatMessage(
                id = TX,
                txId = null,
                text = TEXT,
                timestamp = Instant.EPOCH,
                isOutgoing = false,
                peerAddress = peer,
                minedHeight = HEIGHT,
                authenticated = false,
            )
        val messagesByPeer: MutableMap<String, MutableList<ChatMessage>> = hashMapOf(peer to mutableListOf(row))
        val sighting = newPrivate("ReceivedKexSighting", CONV, TX, HEIGHT, keyB)
        invokeMark(f.vm, listOf(sighting), emptyList<Any>(), messagesByPeer)
        return messagesByPeer.getValue(peer).single()
    }

    private fun newPrivate(
        simpleName: String,
        vararg args: Any?,
    ): Any {
        val type = Class.forName("co.electriccoin.zcash.ui.screen.chat.viewmodel.$simpleName")
        val ctor = type.declaredConstructors.single { it.parameterCount == args.size }.apply { isAccessible = true }
        return ctor.newInstance(*args)
    }

    private fun invokeMark(
        vm: ChatViewModel,
        sightings: List<Any>,
        acks: List<Any>,
        messagesByPeer: MutableMap<String, MutableList<ChatMessage>>,
    ) {
        val method =
            ChatViewModel::class.java.declaredMethods
                .single { it.name == "markRowsBeforeContactKex" && it.parameterCount == 3 }
                .apply { isAccessible = true }
        try {
            method.invoke(vm, sightings, acks, messagesByPeer)
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    /** The chip ChatDetailView draws on [row] in a chat that has a session. */
    private fun chipOf(row: ChatMessage): UnverifiedChip? =
        MessageAuthentication.unverifiedChip(
            isOutgoing = row.isOutgoing,
            authenticated = row.authenticated,
            isE2EReady = true,
            preSession = row.preSession,
            isPaymentRequest = row.paymentRequest != null,
            senderSessionExists = true,
        )

    @Test
    fun `ZC-2897 a failed read of the stored key never lets the one sighting key B mark the attacker row pre-session`() =
        runBlocking {
            val row = markedRow(StoredKey.READ_FAILS)
            val marked = row.preSession
            assertFalse(
                "a failed read of the contact's stored key was taken as 'no key stored': the one sighting's key (an attacker " +
                    "KEX, another key) marked its transaction's row pre-session (preSession=$marked)",
                marked,
            )
            val keepsChip = chipOf(row) == UnverifiedChip.SENDER
            assertTrue("the attacker row lost its 'Sender not verified' chip (keepsSenderChip=$keepsChip)", keepsChip)
        }

    @Test
    fun `control - no key stored and one consistent sighting key still marks the row of that KEX's transaction`() =
        runBlocking {
            val row = markedRow(StoredKey.ABSENT)
            val marked = row.preSession
            assertTrue("a first contact's row in its KEX's own transaction was not marked pre-session (preSession=$marked)", marked)
            val noChip = chipOf(row) == null
            assertTrue("a first contact's row in its KEX's own transaction shows a chip (noChip=$noChip)", noChip)
        }

    @Test
    fun `control - a stored key read fine that no sighting carries marks nothing`() =
        runBlocking {
            val row = markedRow(StoredKey.READ_OK)
            val marked = row.preSession
            assertEquals("a sighting of another key marked a row pre-session (preSession=$marked)", false, marked)
        }
}
