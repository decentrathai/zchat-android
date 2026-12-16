package co.electriccoin.zcash.ui.screen.chat.viewmodel

import android.util.Log
import co.electriccoin.zcash.ui.screen.chat.model.AdminPolicy
import co.electriccoin.zcash.ui.screen.chat.model.AnnounceState
import co.electriccoin.zcash.ui.screen.chat.model.GroupInfo
import co.electriccoin.zcash.ui.screen.chat.model.KeptAdminChange
import org.json.JSONArray
import org.json.JSONObject

/**
 * ZC-691 (spec draft 4, section 4; skill compat-2124 rule 1) — the stored group records of the two released builds
 * that a 2.13.1 phone reads in place, modelled with frozen code, not HEAD:
 *
 * [Frozen2124Record], verbatim from tag `v2.12.4` (`a1fb4136f`):
 * - `ZMSGGroupProtocol.kt@v2.12.4:681-692`: `serializeGroupInfo` (2.12.4 wrote no `creator_pub`);
 * - `ZMSGGroupProtocol.kt@v2.12.4:697-714`: `deserializeGroupInfo` (`TAG` is line 32).
 *
 * [Frozen2130Record], verbatim from tag `v2.13.0` (`479a084d3`):
 * - `ZMSGGroupProtocol.kt@v2.13.0:1358-1379`: `serializeGroupInfo`;
 * - `ZMSGGroupProtocol.kt@v2.13.0:1384-1409`: `deserializeGroupInfo` (`TAG` is line 35);
 * - `GroupMemberAnnounce.kt@v2.13.0:593-642`: `announceStateToJson`, with its helper `keptAdminChangesToJson`
 *   (lines 644-664). A first join on 2.13.0 recorded the invite's id in `used_invite_ids` in its own commit
 *   (`ChatViewModel.kt@v2.13.0:27561`, `recordUsedInvite(groupId, inviteId)`) and left `self_join_n` at 0.
 *
 * The frozen functions take today's data classes (their fields of that day are unchanged); a field added after the
 * tag is not written by them, as the released build does not write it.
 */
@Suppress(
    "ktlint:standard:multiline-expression-wrapping",
    "ktlint:standard:function-signature",
    "ktlint:standard:trailing-comma-on-call-site",
    "ktlint:standard:trailing-comma-on-declaration-site",
    "ktlint:standard:function-expression-body",
    "ktlint:standard:chain-method-continuation",
    "TooGenericExceptionCaught",
)
internal object Frozen2124Record {
    // ZMSGGroupProtocol.kt@v2.12.4:32
    private const val TAG = "ZMSG_GROUP"

    // ---- ZMSGGroupProtocol.kt@v2.12.4:681-692

    fun serializeGroupInfo(info: GroupInfo): String {
        return JSONObject().apply {
            put("group_id", info.groupId)
            put("name", info.name)
            put("creator", info.creatorAddress)
            put("created_at", info.createdAt.toEpochMilli())
            put("admin_policy", info.adminPolicy.name)
            put("current_epoch", info.currentEpoch)
            info.groupKey?.let { put("group_key", it) }
            put("is_active", info.isActive)
        }.toString()
    }

    // ---- ZMSGGroupProtocol.kt@v2.12.4:697-714

    fun deserializeGroupInfo(json: String): GroupInfo? {
        return try {
            val obj = JSONObject(json)
            GroupInfo(
                groupId = obj.getString("group_id"),
                name = obj.getString("name"),
                creatorAddress = obj.getString("creator"),
                createdAt = java.time.Instant.ofEpochMilli(obj.getLong("created_at")),
                adminPolicy = AdminPolicy.valueOf(obj.optString("admin_policy", "CREATOR_ONLY")),
                currentEpoch = obj.optInt("current_epoch", 0),
                groupKey = if (obj.has("group_key")) obj.getString("group_key") else null,
                isActive = obj.optBoolean("is_active", true)
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to deserialize GroupInfo", e)
            null
        }
    }
}

/** See [Frozen2124Record] for the tag, the files and the lines. */
@Suppress(
    "ktlint:standard:multiline-expression-wrapping",
    "ktlint:standard:function-signature",
    "ktlint:standard:trailing-comma-on-call-site",
    "ktlint:standard:trailing-comma-on-declaration-site",
    "ktlint:standard:function-expression-body",
    "ktlint:standard:chain-method-continuation",
    "TooGenericExceptionCaught",
)
internal object Frozen2130Record {
    // ZMSGGroupProtocol.kt@v2.13.0:35
    private const val TAG = "ZMSG_GROUP"

    // ---- ZMSGGroupProtocol.kt@v2.13.0:1358-1379

    fun serializeGroupInfo(info: GroupInfo): String {
        return JSONObject().apply {
            put("group_id", info.groupId)
            put("name", info.name)
            put("creator", info.creatorAddress)
            put("created_at", info.createdAt.toEpochMilli())
            put("admin_policy", info.adminPolicy.name)
            put("current_epoch", info.currentEpoch)
            info.groupKey?.let { put("group_key", it) }
            put("is_active", info.isActive)
            // #187 [7]: emitted ONLY when captured, so a legacy/un-healed group serializes
            // byte-identically to today (no wire change until a key is actually captured).
            info.creatorPublicKey?.let { put("creator_pub", it) }
            // Round 8 P6: emitted only for a group we were removed from, so every other group serializes as before.
            if (info.removedByAdmin) put("removed", true)
            // Round 8 MA1: emitted only for a group this phone rebuilt from its own sent invite.
            if (info.announcerRebuilt) put("announcer_rebuilt", true)
            // ZC-757: emitted only for a rebuilt group past its new key / past a member reached.
            if (info.rekeyedAfterRebuild) put("rekeyed_after_rebuild", true)
            if (info.rebuiltKeyReachedMember) put("rebuilt_key_reached_member", true)
        }.toString()
    }

    // ---- ZMSGGroupProtocol.kt@v2.13.0:1384-1409

    fun deserializeGroupInfo(json: String): GroupInfo? {
        return try {
            val obj = JSONObject(json)
            GroupInfo(
                groupId = obj.getString("group_id"),
                name = obj.getString("name"),
                creatorAddress = obj.getString("creator"),
                createdAt = java.time.Instant.ofEpochMilli(obj.getLong("created_at")),
                adminPolicy = AdminPolicy.valueOf(obj.optString("admin_policy", "CREATOR_ONLY")),
                currentEpoch = obj.optInt("current_epoch", 0),
                groupKey = if (obj.has("group_key")) obj.getString("group_key") else null,
                isActive = obj.optBoolean("is_active", true),
                // #187 [7]: absent on legacy stored JSON → null (loads unchanged, no migration).
                creatorPublicKey = obj.optString("creator_pub", "").ifEmpty { null },
                // Round 8 P6: absent on every group we were not removed from.
                removedByAdmin = obj.optBoolean("removed", false),
                // Round 8 MA1: absent on every group that was not rebuilt.
                announcerRebuilt = obj.optBoolean("announcer_rebuilt", false),
                rekeyedAfterRebuild = obj.optBoolean("rekeyed_after_rebuild", false),
                rebuiltKeyReachedMember = obj.optBoolean("rebuilt_key_reached_member", false),
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to deserialize GroupInfo", e)
            null
        }
    }

    // ---- GroupMemberAnnounce.kt@v2.13.0:593-642

    fun announceStateToJson(state: AnnounceState): String {
        val members = JSONObject()
        for ((address, e) in state.members) {
            members.put(
                address,
                JSONObject().apply {
                    put("n", e.n)
                    e.op?.let { put("o", it.name) }
                    put("e", e.epoch)
                    put("activated_at", e.activatedAtMs)
                    e.activatedBy?.let { put("activated_by", it.name) }
                    put("left_at", e.leftAtMs)
                    put("removed_at_epoch", e.removedAtEpoch)
                    e.annForm?.let { put("ann_form", it) }
                    e.leftBy?.let { put("left_by", it.name) }
                    if (e.invitedByUs) put("invited_by_us", true)
                },
            )
        }
        return JSONObject()
            .apply {
                put("hw", state.hw)
                put("roster_announced", state.rosterAnnounced)
                put("self_join_n", state.selfJoinN)
                put("self_join_epoch", state.selfJoinEpoch)
                state.inactiveSince?.let { put("inactive_since", it) }
                put("used_invite_ids", JSONArray(state.usedInviteIds.sorted()))
                put("members", members)
                if (state.adoptedAcceptAtMs.isNotEmpty()) put("adopted_accept_at", JSONObject(state.adoptedAcceptAtMs))
                if (state.rosterNoticeShown) put("roster_notice_shown", true)
                if (state.introduceHidden.isNotEmpty()) put("introduce_hidden", JSONArray(state.introduceHidden.sorted()))
                if (state.rosterQueryAtMs != 0L) put("roster_query_at", state.rosterQueryAtMs)
                if (state.rosterQueryEpoch != 0) put("roster_query_epoch", state.rosterQueryEpoch)
                if (state.plainKeyJoin) put("plain_key_join", true)
                if (state.seenActiveInviteIds.isNotEmpty()) put("seen_active_invite_ids", JSONArray(state.seenActiveInviteIds.sorted()))
                state.pendingReinvite?.let { kept ->
                    put(
                        "pending_reinvite",
                        JSONObject().apply {
                            put("id", kept.inviteId)
                            put("source_ms", kept.sourceMs)
                            put("invite", kept.inviteJson)
                            kept.sealSender?.let { put("sender", it) }
                        },
                    )
                }
                if (state.keptAdminChanges.isNotEmpty()) put("kept_admin_changes", keptAdminChangesToJson(state.keptAdminChanges))
            }.toString()
    }

    // ---- GroupMemberAnnounce.kt@v2.13.0:644-664

    /** ZC-704 (KI-25 R19) — the stored form of the kept admin changes; `h`, `f` and `acc` are written only when set. */
    private fun keptAdminChangesToJson(kept: List<KeptAdminChange>): JSONArray {
        val array = JSONArray()
        for (e in kept) {
            array.put(
                JSONObject().apply {
                    put("id", e.id)
                    put("t", e.kind)
                    put("e", e.epoch)
                    put("p", e.payload)
                    put("from", e.from)
                    put("by", e.by)
                    put("at", e.at)
                    put("kept", e.kept)
                    e.height?.let { put("h", it) }
                    if (e.failedRuns != 0) put("f", e.failedRuns)
                    if (e.accepted) put("acc", true)
                },
            )
        }
        return array
    }
}
