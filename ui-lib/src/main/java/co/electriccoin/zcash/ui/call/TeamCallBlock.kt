package co.electriccoin.zcash.ui.call

import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.onboarding.TeamNostrKey
import co.electriccoin.zcash.ui.screen.onboarding.ZchatTeamConstants

/**
 * ZC-1883 (owner W-146, "Block Team calls"): whether a peer is the built-in ZChat Team contact or the old Team contact,
 * so the receive gate drops its call signals in every mode and its chat shows no Call buttons and no "calls locked"
 * banner. The Team is matched by [ZchatTeamConstants.isTeamAddress], or, when a Team relay key is configured
 * ([TeamNostrKey.isConfigured]), by the sender's relay key.
 *
 * ZC-1884 / ZC-1885: one alias-aware rule ([isTeamPeer]) for the receive gate, the chat screen (Conversation.isTeamChat)
 * and startCall. A peer is the Team when it is a Team address, when it resolves to one (a stale representation), or when
 * a Team address resolves to it (the reverse alias, `alias:Team -> live`). The old Team is known only by its hash, so its
 * alias sources are found by hashing the stored alias keys ([ZchatPreferences.getPeerAddressAliases]). Reads only; a
 * store that cannot be read falls back to the direct match, so a normal contact is never taken for the Team.
 *
 * ZC-1893: the chat list asks this for every chat on every emission (once a second, on the main thread). Inside
 * [onePass] the alias store is read once for the whole pass instead of once per chat; the answers are the same.
 */
object TeamCallBlock {
    /** The receive gate: [peer] is the Team by [isTeamPeer], or the sender's relay key is the configured Team key. */
    fun isTeamSender(
        peer: String,
        senderPubkeyHex: String,
        prefs: ZchatPreferences,
        teamAddress: String = ZchatTeamConstants.ADDRESS,
        teamPubkeyHex: String = ZchatTeamConstants.NOSTR_PUBKEY,
        oldTeamSha256: String = ZchatTeamConstants.OLD_TEAM_ADDRESS_SHA256,
    ): Boolean = isTeamPeer(peer, prefs, teamAddress, oldTeamSha256) || isTeamKey(senderPubkeyHex, teamPubkeyHex)

    /** Alias-aware: [peer] is a Team address, resolves to one, or is what a Team address resolves to. */
    fun isTeamPeer(
        peer: String,
        prefs: ZchatPreferences,
        teamAddress: String = ZchatTeamConstants.ADDRESS,
        oldTeamSha256: String = ZchatTeamConstants.OLD_TEAM_ADDRESS_SHA256,
    ): Boolean {
        if (peer.isBlank()) return false
        if (ZchatTeamConstants.isTeamAddress(peer, teamAddress, oldTeamSha256)) return true
        val identity =
            currentPass.get()?.takeIf { it.isFor(prefs, teamAddress, oldTeamSha256) }
                ?: TeamIdentity(prefs, teamAddress, oldTeamSha256)
        return identity.isAliasOfTeam(peer)
    }

    /**
     * ZC-1893: runs [block] with one read of the Team identity in [prefs] (the alias map and the addresses the Team and
     * old Team resolve to), taken when the first chat needs it, like the list's `drafts`. Every [isTeamPeer] call for
     * the same store on this thread inside [block] uses it; it ends with [block], so a later call reads the store again.
     * Keep it non-inline: the pass lives in a ThreadLocal, and an inlined block could suspend or hop threads (ZC-1898).
     */
    fun <T> onePass(
        prefs: ZchatPreferences,
        teamAddress: String = ZchatTeamConstants.ADDRESS,
        oldTeamSha256: String = ZchatTeamConstants.OLD_TEAM_ADDRESS_SHA256,
        block: () -> T,
    ): T {
        val previous = currentPass.get()
        currentPass.set(TeamIdentity(prefs, teamAddress, oldTeamSha256))
        try {
            return block()
        } finally {
            if (previous == null) currentPass.remove() else currentPass.set(previous)
        }
    }

    private val currentPass = ThreadLocal<TeamIdentity?>()

    /**
     * One read of the store's Team aliases. [aliases] null = the alias map could not be read; then each peer is resolved
     * on its own, as before ZC-1893, and the reverse aliases come from the Team address's own resolve only.
     */
    private class TeamIdentity(
        private val prefs: ZchatPreferences,
        private val teamAddress: String,
        private val oldTeamSha256: String,
    ) {
        private val aliases: Map<String, String>? by lazy(LazyThreadSafetyMode.NONE) {
            runCatching { prefs.getPeerAddressAliases() }.getOrNull()
        }

        /** The live addresses a Team or old-Team address resolves to (reverse aliases); empty when none or unreadable. */
        private val targets: Set<String> by lazy(LazyThreadSafetyMode.NONE) {
            buildSet {
                if (teamAddress.isNotBlank()) {
                    val target: String? = resolve(teamAddress)
                    if (target != null && target.isNotBlank()) add(target)
                }
                aliases?.forEach { (source, target) ->
                    if (target.isNotBlank() && ZchatTeamConstants.isTeamAddress(source, teamAddress, oldTeamSha256)) add(target)
                }
            }
        }

        fun isFor(
            prefs: ZchatPreferences,
            teamAddress: String,
            oldTeamSha256: String,
        ): Boolean = this.prefs === prefs && this.teamAddress == teamAddress && this.oldTeamSha256 == oldTeamSha256

        /** [peer] (not itself a Team address) resolves to a Team address, or a Team address resolves to it. */
        fun isAliasOfTeam(peer: String): Boolean {
            val resolved: String? = resolve(peer)
            // ZC-1893: a peer with no alias resolves to itself, already tested by the caller; no second hash.
            if (resolved != null && resolved != peer && ZchatTeamConstants.isTeamAddress(resolved, teamAddress, oldTeamSha256)) {
                return true
            }
            return targets.any { target ->
                ZchatTeamConstants.matchesTeamAddress(peer, target) ||
                    (resolved != null && ZchatTeamConstants.matchesTeamAddress(resolved, target))
            }
        }

        /**
         * [ZchatPreferences.resolvePeerAddress] answered from the one alias read (one hop, a self-alias resolves to
         * itself); the store's own resolve when the alias map could not be read; null when that fails too.
         */
        private fun resolve(address: String): String? {
            val map = aliases ?: return runCatching { prefs.resolvePeerAddress(address) }.getOrNull()
            if (address.isBlank()) return address
            return map[address] ?: address
        }
    }

    private fun isTeamKey(
        senderPubkeyHex: String,
        teamPubkeyHex: String,
    ): Boolean = TeamNostrKey.isConfigured(teamPubkeyHex) && senderPubkeyHex.equals(teamPubkeyHex, ignoreCase = true)
}
