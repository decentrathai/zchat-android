package co.electriccoin.zcash.ui.nostr

import co.electriccoin.zcash.ui.BuildConfig
import co.electriccoin.zcash.ui.call.CallSignalEnvelope
import co.electriccoin.zcash.ui.call.CallSignalType
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * ZC-1884 (GPT gpt-zc1883-r2 and Fable review of ZC-1883): the reverse alias. A verified signal taught the app that the
 * Team address `T` (the build input `BuildConfig.ZCHAT_TEAM_ADDRESS`) is an older representation of a live address `L`
 * (`alias:T -> L`, ZchatPreferences.setPeerAddressAlias), and the Team's relay key is bound to `L`. A call signal from that
 * key then has peer = L and resolvePeerAddress(L) = L; neither is `T`, and the Team relay key build value is blank, so
 * before the fix it rang. Driven through [NostrChatBridge.dispatch] with the build's defaults; synthetic addresses only.
 * A normal contact still rings in every mode (ZC-1880 rule), also when the alias list cannot be read.
 */
class Zc1884TeamReverseAliasCallNeverRingsTest {
    private companion object {
        const val LIVE_PUBKEY = "7e7e7e7e7e7e7e7e7e7e7e7e7e7e7e7e7e7e7e7e7e7e7e7e7e7e7e7e7e7e7e7e"
        const val LIVE_ADDRESS = "usyntheticliveteamaddressforthistest"
        const val FRIEND_PUBKEY = "0a0b0c0d0a0b0c0d0a0b0c0d0a0b0c0d0a0b0c0d0a0b0c0d0a0b0c0d0a0b0c0d"
        const val FRIEND_ADDRESS = "usyntheticfriendaddressnotours"
        val MODES = listOf(ConversationMode.VAULT, ConversationMode.TUNNEL, ConversationMode.OPEN)
        const val CALL_ID = "0123456789abcdef0123456789abcdef"
    }

    private val teamAddress: String = BuildConfig.ZCHAT_TEAM_ADDRESS

    private val seen = mutableListOf<String>()

    private fun prefs(
        mode: ConversationMode,
        aliasListReadable: Boolean = true,
    ): ZchatPreferences {
        val keyOf = mapOf(LIVE_ADDRESS to LIVE_PUBKEY, FRIEND_ADDRESS to FRIEND_PUBKEY)
        val peerOf = keyOf.entries.associate { (address, key) -> key to address }
        // The reverse alias: the Team address is an older representation of LIVE_ADDRESS.
        val aliasOf = mapOf(teamAddress to LIVE_ADDRESS)
        return Proxy.newProxyInstance(
            ZchatPreferences::class.java.classLoader,
            arrayOf(ZchatPreferences::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "findPeerByNostrPubkey" -> peerOf[args!![0] as String]
                "getPeerNostrPubkey" -> keyOf[args!![0] as String]
                "getConversationMode" -> mode
                "getConversationModeOrNull" -> mode
                "hasSeenNostrEvent" -> false
                "isNostrPubkeyBlocked" -> false
                "isSelfAddress" -> false
                "markNostrEventSeen" -> {
                    seen += args!![0] as String
                    null
                }
                "resolvePeerAddress" -> (args!![0] as String).let { aliasOf[it] ?: it }
                "getPeerAddressAliases" ->
                    if (aliasListReadable) aliasOf else throw IllegalStateException("alias list unreadable (test)")
                "toString" -> "Zc1884Prefs"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args!![0]
                else -> throw UnsupportedOperationException("unexpected ZchatPreferences call: ${method.name}")
            }
        } as ZchatPreferences
    }

    private fun delivered(
        prefs: ZchatPreferences,
        sender: String,
        type: CallSignalType,
        eventId: String,
    ): Int {
        var count = 0
        NostrChatBridge.registerCallSignalHandler { _, _ -> count++ }
        NostrChatBridge.dispatch(
            NostrInboxManager.InboundDm(
                senderPubkeyHex = sender,
                content = CallSignalEnvelope(CALL_ID, type, "audio").serialize(),
                createdAtSec = System.currentTimeMillis() / 1000,
                eventId = eventId,
                rumorId = "r-$eventId",
            ),
            prefs,
        )
        return count
    }

    @After
    fun tearDown() {
        NostrChatBridge.unregisterCallSignalHandler()
    }

    @Test
    fun `fixture - the build has a Team address and the live address is not it`() {
        assertTrue("BuildConfig.ZCHAT_TEAM_ADDRESS is blank in this unit-test build", teamAddress.isNotBlank())
        assertTrue(!teamAddress.equals(LIVE_ADDRESS, ignoreCase = true))
    }

    @Test
    fun `a call signal from the live address the Team address resolves to never rings, in Shielded, Tunnel and Open`() {
        for (mode in MODES) {
            for (type in CallSignalType.entries) {
                val eventId = "e-zc1884-live-$mode-${type.code}"
                assertEquals(
                    "$type from the address the Team aliases to, in $mode, must never reach the call handler",
                    0,
                    delivered(prefs(mode), LIVE_PUBKEY, type, eventId),
                )
                assertTrue("a dropped Team signal is marked seen ($eventId)", eventId in seen)
            }
        }
    }

    @Test
    fun `control - a normal contact still rings, in Shielded, Tunnel and Open`() {
        for (mode in MODES) {
            val eventId = "e-zc1884-friend-$mode"
            assertEquals(
                "a RING from a normal contact in $mode must ring",
                1,
                delivered(prefs(mode), FRIEND_PUBKEY, CallSignalType.RING, eventId),
            )
        }
    }

    @Test
    fun `control - a normal contact still rings when the alias list cannot be read`() {
        for (mode in MODES) {
            val eventId = "e-zc1884-friend-unreadable-$mode"
            assertEquals(
                "a RING from a normal contact in $mode must ring even if the alias list throws",
                1,
                delivered(prefs(mode, aliasListReadable = false), FRIEND_PUBKEY, CallSignalType.RING, eventId),
            )
        }
    }
}
