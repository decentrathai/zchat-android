package co.electriccoin.zcash.ui.call

import co.electriccoin.zcash.ui.screen.chat.datasource.TeamContactMigration
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.onboarding.ZchatTeamConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.security.MessageDigest

/**
 * ZC-1884 / ZC-1885 / ZC-1886: one alias-aware Team identity rule for the receive gate (NostrChatBridge.dispatch), the
 * chat screen (Conversation.isTeamChat, set by ChatViewModel) and startCall. A peer is the Team when it is the Team or
 * old Team address, when it resolves to one (forward alias, ZC-1885's stale chat address), or when a Team or old-Team
 * address resolves to it (reverse alias, ZC-1884). The old Team is known only by its hash, so its alias sources are
 * found by hashing the stored alias keys. A store that cannot be read falls back to the direct match; normal contacts
 * are never the Team. Synthetic addresses only.
 */
class Zc1884TeamIdentityRulesTest {
    private companion object {
        const val TEAM = "usyntheticteamaddressforthistestonly"
        const val OLD_TEAM = "usyntheticoldteamaddressstandin"
        const val LIVE = "usyntheticlivereceiveaddressofteam"
        const val LIVE_OLD = "usyntheticlivereceiveaddressofoldteam"
        const val STALE = "usyntheticstalerepresentationofteam"
        const val OTHER = "usyntheticotheraddressforthistest"
        const val OTHER_LIVE = "usyntheticotherliveaddressforthistest"
        const val TEAM_KEY = "fedcba98fedcba98fedcba98fedcba98fedcba98fedcba98fedcba98fedcba98"
        const val OTHER_KEY = "0a0b0c0d0a0b0c0d0a0b0c0d0a0b0c0d0a0b0c0d0a0b0c0d0a0b0c0d0a0b0c0d"

        fun sha256(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private val oldSha = sha256(OLD_TEAM)

    /** A store with these `alias:` entries (source -> canonical); [readable] false makes every alias read throw. */
    private fun prefs(
        aliases: Map<String, String>,
        readable: Boolean = true,
    ): ZchatPreferences =
        Proxy.newProxyInstance(
            ZchatPreferences::class.java.classLoader,
            arrayOf(ZchatPreferences::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "resolvePeerAddress" ->
                    if (readable) (args!![0] as String).let { aliases[it] ?: it } else throw IllegalStateException("unreadable (test)")
                "getPeerAddressAliases" -> if (readable) aliases else throw IllegalStateException("unreadable (test)")
                "toString" -> "Zc1884IdentityPrefs"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args!![0]
                else -> throw UnsupportedOperationException("unexpected ZchatPreferences call: ${method.name}")
            }
        } as ZchatPreferences

    private fun isTeam(
        peer: String,
        store: ZchatPreferences,
    ): Boolean = TeamCallBlock.isTeamPeer(peer, store, teamAddress = TEAM, oldTeamSha256 = oldSha)

    @Test
    fun `direct - the Team and the old Team are the Team, another address is not`() {
        val store = prefs(emptyMap())
        assertTrue(isTeam(TEAM, store))
        assertTrue(isTeam(" ${TEAM.uppercase()} ", store))
        assertTrue(isTeam(OLD_TEAM, store))
        assertFalse(isTeam(OTHER, store))
        assertFalse(isTeam("", store))
    }

    @Test
    fun `ZC-1885 forward alias - a stale chat address that resolves to the Team is the Team`() {
        assertTrue(isTeam(STALE, prefs(mapOf(STALE to TEAM))))
    }

    @Test
    fun `ZC-1884 reverse alias - the live address the Team resolves to is the Team`() {
        assertTrue(isTeam(LIVE, prefs(mapOf(TEAM to LIVE))))
        assertTrue("case and spaces do not matter", isTeam(" ${LIVE.uppercase()}", prefs(mapOf(TEAM to LIVE))))
    }

    @Test
    fun `ZC-1884 reverse alias - the live address the old Team resolves to is the Team, found by the hash`() {
        assertTrue(isTeam(LIVE_OLD, prefs(mapOf(OLD_TEAM to LIVE_OLD))))
        assertTrue("an upper-case stored old-Team alias key", isTeam(LIVE_OLD, prefs(mapOf(OLD_TEAM.uppercase() to LIVE_OLD))))
    }

    @Test
    fun `normal contacts - an alias between two other addresses is not the Team`() {
        val store = prefs(mapOf(OTHER to OTHER_LIVE, TEAM to LIVE))
        assertFalse(isTeam(OTHER, store))
        assertFalse(isTeam(OTHER_LIVE, store))
    }

    @Test
    fun `an unreadable store falls back to the direct match`() {
        val store = prefs(mapOf(TEAM to LIVE), readable = false)
        assertTrue(isTeam(TEAM, store))
        assertTrue(isTeam(OLD_TEAM, store))
        assertFalse(isTeam(LIVE, store))
        assertFalse(isTeam(OTHER, store))
    }

    @Test
    fun `receive gate - by alias-aware peer or by the configured Team relay key`() {
        val store = prefs(mapOf(TEAM to LIVE))
        assertTrue(TeamCallBlock.isTeamSender(LIVE, OTHER_KEY, store, teamAddress = TEAM, teamPubkeyHex = "", oldTeamSha256 = oldSha))
        assertTrue(TeamCallBlock.isTeamSender(OTHER, TEAM_KEY, store, teamAddress = TEAM, teamPubkeyHex = TEAM_KEY, oldTeamSha256 = oldSha))
        assertFalse(
            TeamCallBlock.isTeamSender(OTHER, OTHER_KEY, store, teamAddress = TEAM, teamPubkeyHex = TEAM_KEY, oldTeamSha256 = oldSha),
        )
        assertFalse(TeamCallBlock.isTeamSender(OTHER, TEAM_KEY, store, teamAddress = TEAM, teamPubkeyHex = "", oldTeamSha256 = oldSha))
    }

    @Test
    fun `ZC-1886 - one old-Team matcher, one constant`() {
        assertEquals(TeamContactMigration.OLD_TEAM_ADDRESS_SHA256, ZchatTeamConstants.OLD_TEAM_ADDRESS_SHA256)
        assertTrue(TeamContactMigration.isOldTeamAddress("  ${OLD_TEAM.uppercase()} ", oldSha))
        assertFalse(TeamContactMigration.isOldTeamAddress(" ", sha256("")))
        assertFalse(TeamContactMigration.isOldTeamAddress(OTHER, oldSha))
        for (address in listOf(OLD_TEAM, OLD_TEAM.uppercase(), OTHER, "", " ")) {
            assertEquals(
                "ZchatTeamConstants and the migration agree on \"$address\"",
                TeamContactMigration.isOldTeamAddress(address, oldSha),
                ZchatTeamConstants.isOldTeamAddress(address, oldSha),
            )
        }
    }
}
