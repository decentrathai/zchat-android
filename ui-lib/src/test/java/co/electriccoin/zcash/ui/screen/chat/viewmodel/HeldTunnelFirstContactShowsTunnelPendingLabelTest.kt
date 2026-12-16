package co.electriccoin.zcash.ui.screen.chat.viewmodel

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.SyncAlt
import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EKeyPair
import co.electriccoin.zcash.ui.screen.chat.datasource.ConversationIdStoreFixture
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferencesImpl
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ClaimMarkChat.Companion.relayKey
import co.electriccoin.zcash.ui.screen.chat.viewmodel.ClaimMarkChat.Companion.v3Boot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap

/**
 * ZC-2805 (owner test 24 Nov, O2; step 0 at 20:58 confirmed it on a fresh HONOR debug receiver): a Tunnel first contact
 * that waits for the receiver's Accept shows "Mode: Shielded" in the receiver's header, while the sender's says Tunnel.
 * The KEX set the Accept hold, the ZBOOT that came with it was held beside the hold ("acceptheldboot:" slot, ZC-1346), and
 * the stored mode stays unset until the answer is sent and routeIncomingBoot adopts Tunnel (`adoptsTunnel`).
 *
 * Wanted (Fable lane-3-lite critique, required changes 1-3): a display-only label, its own Boolean, never the mode value.
 * `currentMode` / `conversationMode` stay the stored mode, because the send-button cost, the payment-request cost, the
 * Reconnect menu, the mode picker and the Accept banner gate read it (a held chat priced as Tunnel would show a paid send
 * as free). The seams are reached by name so this compiles before they exist:
 * - `model.TunnelPendingAccept.showsTunnelPendingAccept(holdStands, acceptSlotBoot, claimStands, legacyMarkStands,
 *   storedMode, ownBootSentPubkey): Boolean`, the pure predicate: true exactly when the hold stands, the Accept slot (not
 *   the claim or legacy slot) holds a ZBOOT, no claim or legacy mark stands, the stored mode is unset and our own ZBOOT was
 *   not delivered. It mirrors `adoptsTunnel` (ChatViewModel ~1861-1868) for the chat Accept would turn into Tunnel.
 * - `TunnelPendingAccept.showsTunnelPendingAccept(prefs: ZchatPreferences, peerAddress: String): Boolean`, the same
 *   read from the store, through a new `ZchatPreferences.getAcceptWaitingBoot(peerAddress): String?` (the slot's ZBOOT
 *   while the hold stands, else null).
 * - the slot write (`holdAcceptWaitingBoot`) bumps `e2eHandshakeTicks`, so an open chat re-reads the label at once.
 * - in ChatDetailView: a `tunnelPendingAccept: Boolean` parameter and the chip helpers `modeChipLabelRes`,
 *   `modeChipContentDescription`, `modeChipIcon` and `modeChipDialogTextRes`, each `(ConversationMode, Boolean)`.
 * - strings `chat_header_mode_tunnel_pending` (a short chip word), `chat_a11y_mode_tunnel_pending` and
 *   `chat_mode_dialog_tunnel_pending` (the sentence), EN and ES.
 *
 * Everything is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HeldTunnelFirstContactShowsTunnelPendingLabelTest {
    private val sendScopes = SendHarnessScopes()

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher())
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

    // ---- 1. the pure predicate ----

    private fun predicateClass(): Class<*> =
        runCatching { Class.forName(PREDICATE_CLASS) }.getOrElse {
            throw AssertionError("there is no Tunnel-pending label predicate ($PREDICATE_CLASS)")
        }

    private fun pure(
        holdStands: Boolean = true,
        acceptSlotBoot: String? = heldBoot,
        claimStands: Boolean = false,
        legacyMarkStands: Boolean = false,
        storedMode: ConversationMode? = null,
        ownBootSentPubkey: String? = null,
    ): Boolean {
        val k = predicateClass()
        val method =
            k.methods.firstOrNull { it.name == PREDICATE && it.parameterCount == 6 }
                ?: throw AssertionError("$PREDICATE_CLASS has no $PREDICATE(holdStands, acceptSlotBoot, claim, legacy, mode, ownBoot)")
        return call(method, k, holdStands, acceptSlotBoot, claimStands, legacyMarkStands, storedMode, ownBootSentPubkey) as Boolean
    }

    private fun fromStore(
        prefs: ZchatPreferences,
        peer: String,
    ): Boolean {
        val k = predicateClass()
        val method =
            k.methods.firstOrNull {
                it.name == PREDICATE && it.parameterCount == 2 && it.parameterTypes[0] == ZchatPreferences::class.java
            } ?: throw AssertionError("$PREDICATE_CLASS has no $PREDICATE(prefs, peerAddress)")
        return call(method, k, prefs, peer) as Boolean
    }

    private fun call(
        method: Method,
        k: Class<*>,
        vararg args: Any?,
    ): Any? {
        val target = runCatching { k.getField("INSTANCE").get(null) }.getOrNull()
        return try {
            method.invoke(target, *args)
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    private val signer: E2EKeyPair by lazy { E2EEncryption.generateKeyPair() }
    private val heldBoot: String by lazy { v3Boot(signer, relayKey(2805)) }

    @Test
    fun `the plain held Tunnel first contact shows the label`() {
        assertTrue("a held Tunnel first contact shows no Tunnel-pending label", pure())
    }

    @Test
    fun `the label is shown only where Accept leads to Tunnel`() {
        assertFalse("a claimed key's chat showed the label (its ZBOOT stays held after Accept)", pure(claimStands = true))
        assertFalse("a key saved before 2.13 showed the label (its ZBOOT stays held after Accept)", pure(legacyMarkStands = true))
        assertFalse("a chat with a stored Shielded mode showed the label", pure(storedMode = ConversationMode.VAULT))
        assertFalse("a chat already Tunnel showed the waiting label", pure(storedMode = ConversationMode.TUNNEL))
        assertFalse("an Open chat showed the label", pure(storedMode = ConversationMode.OPEN))
        assertFalse(
            "a chat whose own ZBOOT went out showed the label (the contact's ZBOOT answers ours, the mode stays)",
            pure(ownBootSentPubkey = relayKey(2806)),
        )
        assertFalse("a chat with an empty Accept slot showed the label", pure(acceptSlotBoot = null))
        assertFalse("a slot that holds no ZBOOT showed the label", pure(acceptSlotBoot = "not a zboot"))
        assertFalse("a chat with no Accept hold showed the label (the answer was sent)", pure(holdStands = false))
    }

    // ---- 2. the store: live, and the hold's end takes it away ----

    @Test
    fun `KEX then ZBOOT shows the label at once, and the answer takes it away`() {
        val modes = ConversationIdStoreFixture.RecordingPrefs()
        val ticks = MutableStateFlow(0L)
        val store = realStore(ConversationIdStoreFixture.RecordingPrefs(), modes, ticks)

        assertTrue("fixture: the KEX hold was not saved", store.setInboundKexAwaitingAccept(STORE_PEER, HOLD_KEY))
        assertFalse("the label showed before any ZBOOT was held", fromStore(store, STORE_PEER))

        val before = ticks.value
        assertTrue("fixture: the held ZBOOT was not saved", store.holdAcceptWaitingBoot(STORE_PEER, heldBoot))
        assertTrue("the held Tunnel first contact shows no label", fromStore(store, STORE_PEER))
        assertTrue(
            "the slot write bumped no handshake tick: an open chat keeps 'Shielded' until it is reopened",
            ticks.value > before,
        )
        assertNull("the label wrote a mode", store.getConversationModeOrNull(STORE_PEER))

        val beforeAnswer = ticks.value
        assertTrue(store.setInboundKexAwaitingAccept(STORE_PEER, null))
        assertFalse("the label outlived the Accept hold", fromStore(store, STORE_PEER))
        assertTrue("the hold's end bumped no handshake tick", ticks.value > beforeAnswer)
    }

    @Test
    fun `once Tunnel is adopted the waiting label goes`() {
        val store =
            realStore(ConversationIdStoreFixture.RecordingPrefs(), ConversationIdStoreFixture.RecordingPrefs(), MutableStateFlow(0L))
        store.setInboundKexAwaitingAccept(STORE_PEER, HOLD_KEY)
        store.holdAcceptWaitingBoot(STORE_PEER, heldBoot)
        assertTrue("fixture: the label is not shown", fromStore(store, STORE_PEER))

        store.setConversationMode(STORE_PEER, ConversationMode.TUNNEL)
        assertFalse("the waiting label stayed after Tunnel was adopted", fromStore(store, STORE_PEER))
    }

    // ---- 3. the real routing: the label changes nothing ----

    /** The Accept slot as the store keeps it, over [ClaimMarkChat]'s store. */
    private val slots = ConcurrentHashMap<String, String>()

    private suspend fun heldFirstContact(
        configure: (ClaimMarkChat, E2EKeyPair) -> Unit = { _, _ -> },
    ): Triple<ClaimMarkChat, ChatViewModel, ZchatPreferences> {
        val chat = ClaimMarkChat(SyntheticUnifiedAddress.mainnet(seed = 28050), firstContact = true)
        val contact = E2EEncryption.generateKeyPair()
        chat.prefs.e2eEnabled += chat.peer
        chat.prefs.ourKeyStore[chat.peer] = chat.prefs.ourKeys.publicKey to chat.prefs.ourKeys.privateKey
        chat.prefs.e2ePeerKey[chat.peer] = contact.publicKey
        chat.prefs.askedKey[chat.peer] = contact.publicKey
        chat.prefs.awaitingAccept[chat.peer] = contact.publicKey
        configure(chat, contact)
        val vm = chat.viewModel()
        val store =
            Proxy.newProxyInstance(ZchatPreferences::class.java.classLoader, arrayOf(ZchatPreferences::class.java)) { _, method, args ->
                when (method.name) {
                    "holdAcceptWaitingBoot" -> {
                        slots[args!![0] as String] = args[1] as String
                        true
                    }
                    "getAcceptWaitingBoot" -> {
                        val peer = args!![0] as String
                        slots[peer]?.takeIf { chat.store.getInboundKexAwaitingAccept(peer) != null }
                    }
                    else ->
                        try {
                            method.invoke(chat.store, *(args ?: emptyArray()))
                        } catch (e: InvocationTargetException) {
                            throw e.targetException
                        }
                }
            } as ZchatPreferences
        PaymentHarness.setField(vm, "zchatPreferences", store)
        return Triple(chat, vm, store)
    }

    @Test
    fun `a held Tunnel first contact shows the label and keeps its stored mode and relay key, and opening it pays nothing`() =
        runBlocking {
            val (chat, vm, store) = heldFirstContact()
            val raw = v3Boot(contactKeyOf(chat), relayKey(2807))
            assertFalse("fixture: the ZBOOT was not held back", chat.route(vm, raw))

            assertTrue("fixture: the held ZBOOT filled no Accept slot", slots.containsKey(chat.peer))
            assertNull("the held ZBOOT wrote a mode", chat.maps.modes[chat.peer])
            assertNull("the held ZBOOT bound a relay key", chat.maps.nostr[chat.peer])

            vm.ensureNostrBootstrapSent(chat.peer)
            assertEquals("opening the held chat asked to pay", 0, chat.proposals())
            assertNull("opening the held chat wrote a mode", chat.maps.modes[chat.peer])
            assertNull("opening the held chat bound a relay key", chat.maps.nostr[chat.peer])

            assertTrue("the held Tunnel first contact shows no Tunnel-pending label", fromStore(store, chat.peer))
            assertNull("the label wrote a mode", chat.maps.modes[chat.peer])
            assertEquals("showing the label asked to pay", 0, chat.proposals())
        }

    @Test
    fun `a claimed key's held ZBOOT shows no label`() =
        runBlocking {
            val (chat, vm, store) = heldFirstContact { c, contact -> c.maps.claims[c.peer] = contact.publicKey }
            assertFalse("fixture: the ZBOOT was not held back", chat.route(vm, v3Boot(contactKeyOf(chat), relayKey(2808))))
            assertFalse("a claimed key's chat shows the Tunnel-pending label", fromStore(store, chat.peer))
            assertEquals(0, chat.proposals())
        }

    @Test
    fun `a key saved before 2_13 shows no label even with its ZBOOT in the Accept slot`() =
        runBlocking {
            val (chat, vm, store) = heldFirstContact { c, contact -> c.maps.legacy[c.peer] = contact.publicKey }
            chat.route(vm, v3Boot(contactKeyOf(chat), relayKey(2809)))
            assertTrue("fixture: the ZBOOT was not held in the Accept slot", slots.containsKey(chat.peer))
            assertFalse("a key saved before 2.13 shows the Tunnel-pending label", fromStore(store, chat.peer))
        }

    @Test
    fun `a chat whose own ZBOOT went out shows no label`() =
        runBlocking {
            val (chat, vm, store) = heldFirstContact { c, _ -> c.maps.sentNostrBoot[c.peer] = relayKey(2810) }
            chat.route(vm, v3Boot(contactKeyOf(chat), relayKey(2811)))
            assertFalse("a chat whose own ZBOOT was delivered shows the Tunnel-pending label", fromStore(store, chat.peer))
        }

    private fun contactKeyOf(chat: ClaimMarkChat): E2EKeyPair {
        val keys = E2EEncryption.generateKeyPair()
        chat.prefs.e2ePeerKey[chat.peer] = keys.publicKey
        chat.prefs.askedKey[chat.peer] = keys.publicKey
        chat.prefs.awaitingAccept[chat.peer] = keys.publicKey
        if (chat.maps.claims.containsKey(chat.peer)) chat.maps.claims[chat.peer] = keys.publicKey
        if (chat.maps.legacy.containsKey(chat.peer)) chat.maps.legacy[chat.peer] = keys.publicKey
        return keys
    }

    // ---- 4. the screen: a label of its own, the mode readers untouched ----

    private val androidChat by lazy { ChatResourceText.source("$CHAT_SRC/AndroidChat.kt") }
    private val detailView by lazy { ChatResourceText.source("$CHAT_SRC/view/ChatDetailView.kt") }

    @Test
    fun `the label is its own Boolean and every mode reader still reads the stored mode`() {
        assertTrue(
            "ChatDetailView takes no tunnelPendingAccept Boolean",
            Regex("""tunnelPendingAccept:\s*Boolean""").containsMatchIn(detailView),
        )
        assertTrue("AndroidChat passes no tunnelPendingAccept", Regex("""tunnelPendingAccept\s*=""").containsMatchIn(androidChat))
        assertTrue("AndroidChat does not read the label from the predicate", "showsTunnelPendingAccept(" in androidChat)
        // The stored mode stays the one value every mode reader gets.
        assertTrue(
            "the header mode is no longer read from the store",
            "mutableStateOf(zchatPreferences.getConversationMode(peerAddress))" in androidChat,
        )
        assertTrue(
            "the open chat no longer re-reads the stored mode",
            "currentMode = zchatPreferences.getConversationMode(peerAddress)" in androidChat,
        )
        assertTrue("ChatDetailView no longer gets the stored mode", "conversationMode = currentMode," in androidChat)
        assertTrue("the mode picker no longer gets the stored mode", "current = currentMode," in androidChat)
        assertTrue(
            "the Accept banner gate no longer reads the stored mode",
            Regex("""viewModel\.isInboundKexAwaitingAccept\(peerAddress\)\s*&&\s*currentMode != """).containsMatchIn(androidChat),
        )
        assertTrue(
            "the send-button cost no longer reads the stored mode",
            Regex("""SendCostLabel\.text\(\s*conversationMode,""").containsMatchIn(detailView),
        )
        assertTrue("the payment-request cost no longer reads the stored mode", "paymentRequestSendCost(conversationMode)" in detailView)
        assertTrue("the Reconnect menu no longer reads the stored mode", "ReconnectMenu.visible(conversationMode)" in detailView)
        val assignsMode = Regex("""\b(currentMode|conversationMode)\s*=[^=]""")
        for ((name, src) in listOf("AndroidChat" to androidChat, "ChatDetailView" to detailView)) {
            val mixed =
                src.lines().filter { line ->
                    "tunnelPendingAccept" in line &&
                        (assignsMode.containsMatchIn(line) || "ConversationMode.TUNNEL else" in line)
                }
            assertTrue("$name turns the label into a mode value: $mixed", mixed.isEmpty())
        }
    }

    @Test
    fun `the open chat re-reads the label on every handshake tick`() {
        val effect =
            Regex("""LaunchedEffect\(peerAddress, handshakeTick\)\s*\{(.*?)\n\s*\}""", RegexOption.DOT_MATCHES_ALL)
                .find(androidChat)
                ?.groupValues
                ?.get(1)
                .orEmpty()
        assertTrue("fixture: the handshake-tick effect is not found", "currentMode" in effect)
        assertTrue(
            "the open chat does not re-read the Tunnel-pending label on a handshake tick: $effect",
            "showsTunnelPendingAccept" in effect,
        )
    }

    private fun helper(name: String): Method =
        Class
            .forName("co.electriccoin.zcash.ui.screen.chat.view.ChatDetailViewKt")
            .declaredMethods
            .firstOrNull { it.name == name && it.parameterCount == 2 && it.parameterTypes[1] == java.lang.Boolean.TYPE }
            ?.apply { isAccessible = true }
            ?: throw AssertionError("ChatDetailView has no $name(mode, tunnelPendingAccept)")

    private fun res(name: String): Int = ChatResourceText.stringId(name) ?: throw AssertionError("no string resource $name")

    @Test
    fun `the chip word, its icon, its accessibility text and its dialog all say Tunnel waiting for Accept`() {
        val shown = ConversationMode.DEFAULT
        assertEquals("the chip word", res("chat_header_mode_tunnel_pending"), helper("modeChipLabelRes").invoke(null, shown, true))
        assertEquals(
            "the chip's accessibility text",
            res("chat_a11y_mode_tunnel_pending"),
            helper("modeChipContentDescription").invoke(null, shown, true),
        )
        assertEquals("the chip icon is not Tunnel's", Icons.Default.SyncAlt, helper("modeChipIcon").invoke(null, shown, true))
        assertEquals("the chip dialog", res("chat_mode_dialog_tunnel_pending"), helper("modeChipDialogTextRes").invoke(null, shown, true))
        // Without the label each helper says what it says today.
        for (mode in ConversationMode.values()) {
            assertNotEquals(res("chat_header_mode_tunnel_pending"), helper("modeChipLabelRes").invoke(null, mode, false))
            assertNotEquals(res("chat_mode_dialog_tunnel_pending"), helper("modeChipDialogTextRes").invoke(null, mode, false))
        }
        assertTrue("the chip does not use the label helpers", "modeChipLabelRes(conversationMode, tunnelPendingAccept)" in detailView)
        assertTrue("the chip icon ignores the label", "modeChipIcon(conversationMode, tunnelPendingAccept)" in detailView)
        assertTrue(
            "the chip's accessibility text ignores the label",
            "modeChipContentDescription(conversationMode, tunnelPendingAccept)" in detailView,
        )
        assertTrue("the chip dialog ignores the label", "modeChipDialogTextRes(conversationMode, tunnelPendingAccept)" in detailView)
    }

    @Test
    fun `the chip word is short in English and Spanish and the sentence goes in the dialog`() {
        val en = ChatResourceText.strings("values")
        val es = ChatResourceText.strings("values-es")
        for ((lang, texts) in listOf("en" to en, "es" to es)) {
            val word = texts["chat_header_mode_tunnel_pending"] ?: throw AssertionError("$lang: no chat_header_mode_tunnel_pending")
            assertTrue("$lang chip word '$word' is longer than $CHIP_MAX characters (one line, 11 sp, no wrap)", word.length <= CHIP_MAX)
            assertTrue("$lang chip word '$word' does not name the Tunnel mode", word.startsWith("Tunnel"))
            assertNotEquals("$lang chip word is the plain Tunnel word", texts["chat_header_mode_tunnel"], word)
            val a11y = texts["chat_a11y_mode_tunnel_pending"] ?: throw AssertionError("$lang: no chat_a11y_mode_tunnel_pending")
            val dialog = texts["chat_mode_dialog_tunnel_pending"] ?: throw AssertionError("$lang: no chat_mode_dialog_tunnel_pending")
            val accept = texts["chat_request_accept"] ?: throw AssertionError("$lang: no chat_request_accept")
            for ((key, text) in listOf("a11y" to a11y, "dialog" to dialog)) {
                assertTrue("$lang $key '$text' does not name Tunnel", "Tunnel" in text)
                assertTrue("$lang $key '$text' does not name the Accept button ('$accept')", accept in text)
            }
        }
        assertTrue(
            "the English dialog does not say it waits for your Accept",
            "waiting for your Accept" in en.getValue("chat_mode_dialog_tunnel_pending"),
        )
        assertNotEquals("the Spanish dialog is English", en["chat_mode_dialog_tunnel_pending"], es["chat_mode_dialog_tunnel_pending"])
        assertNotEquals(
            "the Spanish accessibility text is English",
            en["chat_a11y_mode_tunnel_pending"],
            es["chat_a11y_mode_tunnel_pending"],
        )
    }

    private fun realStore(
        keys: ConversationIdStoreFixture.RecordingPrefs,
        modes: ConversationIdStoreFixture.RecordingPrefs,
        ticks: MutableStateFlow<Long>,
    ): ZchatPreferencesImpl {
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

        fun set(
            name: String,
            value: Any,
        ) = ZchatPreferencesImpl::class.java
            .getDeclaredField(name)
            .apply { isAccessible = true }
            .set(impl, value)
        set("e2ePrefs", keys)
        set("convMappingPrefs", ConversationIdStoreFixture.RecordingPrefs())
        set("modePrefs", modes)
        set("_e2eHandshakeTicks", ticks)
        return impl
    }

    private companion object {
        const val PREDICATE_CLASS = "co.electriccoin.zcash.ui.screen.chat.model.TunnelPendingAccept"
        const val PREDICATE = "showsTunnelPendingAccept"
        const val STORE_PEER = "usyntheticzc2805waitingpeer"
        const val HOLD_KEY = "c3ludGhldGljLXpjMjgwNS1ob2xk"
        const val CHAT_SRC = "ui-lib/src/main/java/co/electriccoin/zcash/ui/screen/chat"

        /** Today's longest chip word is "Shielded" (8); one more for a short Tunnel word. */
        const val CHIP_MAX = 9
    }
}
