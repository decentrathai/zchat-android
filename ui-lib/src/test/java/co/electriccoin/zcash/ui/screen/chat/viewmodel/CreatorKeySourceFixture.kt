package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.crypto.E2EKeyPair
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.AnnounceState
import co.electriccoin.zcash.ui.screen.chat.model.GroupInfo
import co.electriccoin.zcash.ui.screen.chat.model.GroupMember
import co.electriccoin.zcash.ui.screen.chat.model.MemberStatus
import co.electriccoin.zcash.ui.screen.chat.model.ZMSGGroupProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.security.MessageDigest
import java.time.Instant
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * ZC-691 (KI-408; spec draft 4, approved W-197) — one member's phone for the group admin source tests: an
 * [AdminCheckPhone] ([p]) behind a wrapper ([prefs]) that also models the two marks a contact key can carry and the
 * verified tap's write, which [AnnouncePhone] does not model:
 * - `getLegacyKeyMark(address)`: [legacyMarks] (the W-72 pre-update mark; a restore marks every restored key);
 * - `getKeyClaim(address)`: [claims] (the ZC-634 claim mark);
 * - `releaseLegacyKeyWithBoot(address, verified)`: removes the pre-update mark, sets the verified flag when asked, and
 *   hands back "" (no held ZBOOT); while [releaseRefused] it removes nothing and answers null, as a refused commit or a
 *   kill before the commit leaves it;
 * - `releaseKeyClaim(address, verified)`: the same for the claim mark;
 * - `getLegacyProbe(address)`: [probes];
 * - `setE2EVerified(address, verified)`: [AdminCheckPhone.verified] (the "Mark as verified" flag on disk).
 * Every other call goes to [AdminCheckPhone.prefs] unchanged. [order] holds the name of every call made through the
 * wrapper, in call order.
 *
 * All addresses, keys, ids and times are synthetic.
 */
internal class SourcePhone(
    val p: AdminCheckPhone = AdminCheckPhone(),
) {
    val legacyMarks = ConcurrentHashMap<String, String>()
    val claims = ConcurrentHashMap<String, String>()
    val probes = ConcurrentHashMap<String, String>()

    @Volatile var releaseRefused: Boolean = false

    val order: MutableList<String> = Collections.synchronizedList(mutableListOf())

    val prefs: ZchatPreferences =
        Proxy.newProxyInstance(
            ZchatPreferences::class.java.classLoader,
            arrayOf(ZchatPreferences::class.java),
        ) { proxy, method, args ->
            val a = args ?: emptyArray()
            when (method.name) {
                "toString" -> "SourcePhone(${p.self})"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === a.getOrNull(0)
                else -> {
                    order += method.name
                    when (method.name) {
                        "getLegacyKeyMark" -> legacyMarks[a[0] as String]
                        "getKeyClaim" -> claims[a[0] as String]
                        "getLegacyProbe" -> probes[a[0] as String]
                        "releaseLegacyKeyWithBoot" -> release(legacyMarks, a[0] as String, a[1] as Boolean)
                        "releaseKeyClaim" -> release(claims, a[0] as String, a[1] as Boolean)
                        "releaseLegacyKey" -> release(legacyMarks, a[0] as String, a[1] as Boolean) != null
                        "setE2EVerified" -> {
                            if (a[1] as Boolean) p.verified += a[0] as String else p.verified -= a[0] as String
                            null
                        }
                        else ->
                            try {
                                method.invoke(p.prefs, *a)
                            } catch (e: InvocationTargetException) {
                                throw e.targetException
                            }
                    }
                }
            }
        } as ZchatPreferences

    private fun release(
        marks: MutableMap<String, String>,
        address: String,
        verified: Boolean,
    ): String? {
        if (releaseRefused || marks[address] == null) return null
        marks.remove(address)
        probes.remove(address)
        if (verified) p.verified += address
        return ""
    }

    /** The phone's stores ([AdminCheckPhone.base]). */
    val base: AnnouncePhone get() = p.base

    /** The group records as the store holds them, by group id. */
    val infos: MutableMap<String, String> get() = p.base.infos

    /** The index in [order] of the first call named one of [names], or -1. */
    fun firstCall(vararg names: String): Int = order.indexOfFirst { it in names }
}

/**
 * ZC-691 (spec draft 4, sections 2 and 4) — the phones, the stored source and the seams of the admin source tests.
 *
 * **The stored source** is read and written through the store's JSON only (spec section 4), so the tests do not name
 * the fix's Kotlin field: the group record gains `creator_pub_src`, `<letter>:<first 16 hex of SHA-256(creator_pub)>`,
 * emitted only when set; a hash that does not match reads as absent. Letters: `j` (joined on 2.13 through the chat at
 * the admin's address), `p` (the chat at the admin's address was proven), `c` (the Confirm tap). Chosen here, where
 * the spec gives no detail: the SHA-256 is taken over the UTF-8 bytes of the stored `creator_pub` string, and the hex
 * is lowercase ([hash16]).
 *
 * **The state** a stored key with no trusted letter reads is `AdminKeyState.UNPROVEN` (spec 2.1), compared by name
 * ([UNPROVEN]); `needsConfirmation` is true for it.
 *
 * **A history pass** is the real one ([startPasses]: `conversationRenderFlow` through [AdminCheck.collectHistory]),
 * so the sweep before the pass loop is reached wherever the fix puts it, and a raised pass signal begins one more pass.
 *
 * The phones (creator address [A] unless a case says otherwise):
 * - [adminAtAddress]: a finished chat at [A] whose key is the stored creator key, no letter, roster [A admin, this
 *   phone, M ACTIVE], key epoch 1, created at [AdminCheck.T];
 * - [planted]: the stored creator key is the key of the chat at [Z] (planted while the phone ran 2.12.4), no letter;
 *   [A] holds no key on this phone.
 *
 * All addresses, keys, ids and times are synthetic.
 */
@Suppress("TooManyFunctions")
internal object Src {
    const val GID = AdminCheck.GID

    /** The group's creator address: the admin's address as the record stores it. */
    const val A = "usyntheticzc691admin00000001"

    /** A contact who planted its own key as the group's creator key while the phone ran 2.12.4. */
    const val Z = "usyntheticzc691planter000001"

    /** Someone a planted announce would add as a reader. */
    const val R = "usyntheticzc691reader0000001"

    /** A member of the group. */
    const val M = AdminCheck.M

    /** The relay key of [A]'s chat; synthetic. */
    val A_NOSTR = "a6".repeat(32)

    const val SRC_KEY = "creator_pub_src"
    const val UNPROVEN = "UNPROVEN"
    const val OK = "OK"

    /** The id of the invite a 2.13 join used (synthetic). */
    const val INVITE_ID = "zinv_zc691synthetic0001"

    // ------------------------------------------------------------------ the source

    /** The first 16 lowercase hex digits of SHA-256 over the UTF-8 bytes of [key]. */
    fun hash16(key: String): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(key.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(16)

    /** The stored `creator_pub_src` of [groupId] as the store's JSON holds it, or null. */
    fun rawSource(
        sp: SourcePhone,
        groupId: String = GID,
    ): String? =
        sp.infos[groupId]
            ?.let { JSONObject(it) }
            ?.takeIf { it.has(SRC_KEY) }
            ?.getString(SRC_KEY)

    /** The trusted letter of [groupId]: the stored source's letter when its hash is the stored key's, else null. */
    fun letter(
        sp: SourcePhone,
        groupId: String = GID,
    ): String? {
        val json = sp.infos[groupId]?.let { JSONObject(it) } ?: return null
        val key = json.optString("creator_pub", "").ifEmpty { return null }
        val src = json.optString(SRC_KEY, "").ifEmpty { return null }
        val letter = src.substringBefore(':', "")
        return letter.takeIf { src == "$letter:${hash16(key)}" && letter in setOf("j", "p", "c") }
    }

    /** Writes [letter] for [groupId]'s stored key (or for [forKey], to forge a mismatch) into the store's JSON. */
    fun putSource(
        sp: SourcePhone,
        letter: String,
        forKey: String? = null,
        groupId: String = GID,
    ) {
        val json = JSONObject(sp.infos.getValue(groupId))
        val key = forKey ?: json.getString("creator_pub")
        sp.infos[groupId] = json.put(SRC_KEY, "$letter:${hash16(key)}").toString()
    }

    // ------------------------------------------------------------------ phones

    private fun roster(
        self: String,
        admin: String,
    ): List<GroupMember> =
        listOf(
            GroupMember(address = admin, joinedAt = Instant.ofEpochMilli(AdminCheck.T), status = MemberStatus.ACTIVE, isAdmin = true),
            GroupMember(address = self, joinedAt = Instant.ofEpochMilli(AdminCheck.T), status = MemberStatus.ACTIVE),
            GroupMember(address = M, joinedAt = Instant.ofEpochMilli(AdminCheck.T), status = MemberStatus.ACTIVE),
        )

    /** A group created by [creator] with [creatorKey] stored and no source, on [sp]. */
    fun putGroup(
        sp: SourcePhone,
        creator: String,
        creatorKey: String?,
        active: Boolean = true,
        groupId: String = GID,
    ) {
        sp.base.putGroup(
            GroupInfo(
                groupId = groupId,
                name = AdminCheck.GROUP_NAME,
                creatorAddress = creator,
                createdAt = Instant.ofEpochMilli(AdminCheck.T),
                isActive = active,
                creatorPublicKey = creatorKey,
            ),
            roster(sp.p.self, creator),
            1,
            AnnounceDriver.newGroupKey(),
        )
    }

    /** A finished chat at [A] that holds the stored creator key; no source is stored. */
    fun adminAtAddress(active: Boolean = true): SourcePhone {
        val sp = SourcePhone()
        val admin = sp.base.link(A)
        sp.p.adminKeys = admin
        sp.base.nostrKeys[A] = A_NOSTR
        putGroup(sp, A, admin.publicKey, active)
        return sp
    }

    /** The key of the chat at [Z] is stored as the creator key of [A]'s group; [A] holds no key here. */
    fun planted(): Pair<SourcePhone, E2EKeyPair> {
        val sp = SourcePhone()
        val planter = sp.base.link(Z)
        putGroup(sp, A, planter.publicKey)
        return sp to planter
    }

    /** The announce state 2.13 leaves after a first join with [inviteId]: the id used, no re-join. */
    fun joinedOn213(
        sp: SourcePhone,
        inviteId: String = INVITE_ID,
        groupId: String = GID,
    ) {
        sp.base.states[groupId] = sp.base.state(groupId).copy(usedInviteIds = setOf(inviteId), selfJoinN = 0)
    }

    // ------------------------------------------------------------------ view models

    /** A real ChatViewModel over [sp] (the wrapper), with [sp]'s saved contacts and wallet history. */
    suspend fun chatVm(
        sp: SourcePhone,
        seam: HandshakeSeam = HandshakeSeam(A),
    ): ChatViewModel =
        HandshakeHarness.chatViewModelWith(sp.prefs, seam).also { vm ->
            AutoSpendVm.wireBootstrapFields(vm)
            AutoSpendVm.setField(vm, "_currentUserAddress", MutableStateFlow<String?>(sp.p.self))
            AutoSpendVm.setField(vm, "contactBook", sp.p.contactBook)
            AutoSpendVm.setField(vm, "transactionRepository", sp.p.history)
        }

    /** The group screen's GroupViewModel over [sp] (the wrapper). */
    suspend fun groupVm(
        sp: SourcePhone,
        f: GroupPaidOnceFixture,
    ): GroupViewModel {
        val vm = AdminCheck.groupVm(sp.p, f)
        GroupViewModel::class.java
            .getDeclaredField("zchatPreferences")
            .apply { isAccessible = true }
            .set(vm, sp.prefs)
        return vm
    }

    /**
     * Starts [vm]'s real history passes in [scope] (a `runTest` backgroundScope): one pass now, and one more each time
     * the history changes or the pass signal is raised, run with `runCurrent()`. The caller cancels the job.
     */
    fun startPasses(
        vm: ChatViewModel,
        scope: CoroutineScope,
    ): Job = AdminCheck.collectHistory(vm, scope)

    /** The value of the process-wide pass signal, or null on a build without it. */
    fun passSignal(): Long? = runCatching { AdminCheck.passSignal().value }.getOrNull()

    // ------------------------------------------------------------------ the admin's changes

    /** A signed removal of [kicked] to [epoch] naming [naming], signed by [signer], its key wrapped for [wrapFor]. */
    @Suppress("LongParameterList")
    fun kick(
        sp: SourcePhone,
        signer: E2EKeyPair,
        naming: String,
        wrapFor: String = naming,
        kicked: String = M,
        epoch: Int = 2,
        newKey: String? = AnnounceDriver.newGroupKey(),
    ): String = AdminCheck.kickNaming(sp.p, naming, kicked, epoch, newKey, signer, wrapFor)

    /** [memo] as the scan hands it over: a mined transaction number [n]. */
    fun onChain(
        vm: ChatViewModel,
        memo: String,
        n: Int = 6,
    ) = AnnounceDriver.receive(
        vm,
        memo,
        Instant.ofEpochMilli(AdminCheck.T + 60_000L + n),
        AnnounceDriver.txId(n),
        minedHeight = AdminCheck.HEIGHT + n,
    )

    /** The state the build reads for [groupId], by name. */
    fun state(
        vm: Any,
        groupId: String = GID,
    ): String = AdminCheck.keyState(vm, groupId)

    /** The announce state of [groupId]. */
    fun announce(
        sp: SourcePhone,
        groupId: String = GID,
    ): AnnounceState = sp.base.state(groupId)

    /** The group record of [groupId] as the store holds it, through this build's reader. */
    fun info(
        sp: SourcePhone,
        groupId: String = GID,
    ): GroupInfo = ZMSGGroupProtocol.deserializeGroupInfo(sp.infos.getValue(groupId))!!
}
