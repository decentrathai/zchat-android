package co.electriccoin.zcash.ui.screen.chat.model

import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences

/**
 * ZC-2805 (owner test 24 Nov, O2; Fable lane-3-lite critique, required changes 1-3) — whether the chat header shows the
 * display-only "Tunnel, waiting for your Accept" label. It is never a mode value: the stored mode, routing, costs, the
 * Reconnect menu, the mode picker and the Accept banner gate keep reading the stored mode.
 *
 * True exactly for the chat Accept would turn into Tunnel, mirroring `adoptsTunnel` in ChatViewModel.routeIncomingBoot:
 * the Accept hold stands, the Accept slot ("acceptheldboot:", not a claim or pre-2.13 mark's slot) holds a ZBOOT, no claim
 * or legacy mark stands (those keep the ZBOOT held after Accept), the stored mode is unset, and our own ZBOOT was not
 * delivered (the contact's ZBOOT would then answer ours and the mode stays).
 */
object TunnelPendingAccept {
    @Suppress("LongParameterList")
    fun showsTunnelPendingAccept(
        holdStands: Boolean,
        acceptSlotBoot: String?,
        claimStands: Boolean,
        legacyMarkStands: Boolean,
        storedMode: ConversationMode?,
        ownBootSentPubkey: String?,
    ): Boolean =
        holdStands &&
            !claimStands &&
            !legacyMarkStands &&
            storedMode == null &&
            ownBootSentPubkey == null &&
            acceptSlotBoot != null &&
            ZBootMessage.parse(acceptSlotBoot) != null

    /** The same, read from [prefs]; false when the store cannot be read (the label is then not shown). */
    fun showsTunnelPendingAccept(
        prefs: ZchatPreferences,
        peerAddress: String,
    ): Boolean =
        runCatching {
            showsTunnelPendingAccept(
                holdStands = prefs.getInboundKexAwaitingAccept(peerAddress) != null,
                acceptSlotBoot = prefs.getAcceptWaitingBoot(peerAddress),
                claimStands = prefs.getKeyClaim(peerAddress) != null,
                legacyMarkStands = prefs.getLegacyKeyMark(peerAddress) != null,
                storedMode = prefs.getConversationModeOrNull(peerAddress),
                ownBootSentPubkey = prefs.getSentNostrBootPubkey(peerAddress),
            )
        }.getOrDefault(false)
}
