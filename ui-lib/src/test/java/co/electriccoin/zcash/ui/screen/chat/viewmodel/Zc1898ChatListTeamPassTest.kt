package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.call.TeamCallBlock
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.Conversation
import co.electriccoin.zcash.ui.screen.chat.model.UserStatus
import co.electriccoin.zcash.ui.screen.onboarding.ZchatTeamConstants
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger

/**
 * ZC-1898 (a), Fable review of ZC-1893: the chat list's one-Team-pass wiring was pinned only by source text. This
 * drives the REAL per-chat map of the chat list (ChatViewModel.conversationsWithLiveStatus, the step the list's combine
 * runs on every emission: withLiveStatus for each chat inside one TeamCallBlock.onePass) over a counting store, and
 * asserts at most one alias-map read for [CHATS] chats. If the map stops running inside onePass, every chat reads the
 * alias map again and the count fails. The seam is looked up by name, so this file compiles before it exists.
 * Synthetic addresses only.
 */
class Zc1898ChatListTeamPassTest {
    private companion object {
        const val CHATS = 30
        const val STALE_TEAM = "usyntheticstaleteamrepresentation1898"
        const val SEAM = "conversationsWithLiveStatus"

        fun peer(i: Int) = "usyntheticchatlistpeer1898n$i"
    }

    private class CountingStore(
        val aliases: Map<String, String>,
    ) {
        val aliasMapReads = AtomicInteger()
        val resolves = AtomicInteger()

        val prefs: ZchatPreferences =
            Proxy.newProxyInstance(
                ZchatPreferences::class.java.classLoader,
                arrayOf(ZchatPreferences::class.java),
            ) { proxy, method, args ->
                when (method.name) {
                    "getPeerAddressAliases" -> {
                        aliasMapReads.incrementAndGet()
                        HashMap(aliases)
                    }
                    "resolvePeerAddress" -> {
                        resolves.incrementAndGet()
                        (args!![0] as String).let { aliases[it] ?: it }
                    }
                    "toString" -> "Zc1898CountingPrefs"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args!![0]
                    else ->
                        when (method.returnType) {
                            java.lang.Boolean.TYPE -> false
                            Integer.TYPE -> 0
                            java.lang.Long.TYPE -> 0L
                            else -> null
                        }
                }
            } as ZchatPreferences
    }

    /** Half the chats have an alias of their own; one stale representation resolves to the Team (when the build has one). */
    private fun store(): CountingStore {
        val aliases = mutableMapOf<String, String>()
        for (i in 0 until CHATS step 2) aliases["usyntheticolderrep1898n$i"] = peer(i)
        if (ZchatTeamConstants.ADDRESS.isNotBlank()) aliases[STALE_TEAM] = ZchatTeamConstants.ADDRESS
        return CountingStore(aliases)
    }

    private fun chats(): List<Conversation> =
        (0 until CHATS).map { Conversation(peerAddress = peer(it), messages = emptyList(), lastMessage = null) } +
            Conversation(peerAddress = STALE_TEAM, messages = emptyList(), lastMessage = null)

    private fun listViewModel(prefs: ZchatPreferences): ChatViewModel {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val vm = unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, ChatViewModel::class.java) as ChatViewModel
        setField(vm, "zchatPreferences", prefs)
        setField(vm, "peerStatuses", MutableStateFlow<Map<String, UserStatus>>(emptyMap()))
        return vm
    }

    private fun setField(
        vm: ChatViewModel,
        name: String,
        value: Any,
    ) {
        ChatViewModel::class.java
            .getDeclaredField(name)
            .apply { isAccessible = true }
            .set(vm, value)
    }

    private val seam: Method by lazy {
        ChatViewModel::class.java.declaredMethods
            .firstOrNull { it.name == SEAM && it.parameterCount == 4 }
            ?.apply { isAccessible = true }
            ?: throw AssertionError(
                "ChatViewModel.$SEAM(conversations, drafts, readMarkers, nowMs) is missing: the chat list's per-chat map " +
                    "cannot be driven without the source text",
            )
    }

    /** The chat list's per-chat step, as its combine runs it. */
    @Suppress("UNCHECKED_CAST")
    private fun listPass(
        vm: ChatViewModel,
        conversations: List<Conversation>,
    ): List<Conversation> =
        try {
            seam.invoke(vm, conversations, emptyMap<String, String>(), emptyMap<String, Long>(), 0L) as List<Conversation>
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }

    @Test
    fun `control - outside a pass every chat reads the alias map, so the count below is not vacuous`() {
        val store = store()
        val chats = chats()
        chats.forEach { TeamCallBlock.isTeamPeer(it.peerAddress, store.prefs) }
        assertTrue(
            "per-chat reads for ${chats.size} chats: ${store.aliasMapReads.get()}",
            store.aliasMapReads.get() >= chats.size,
        )
    }

    @Test
    fun `the chat list's per-chat map reads the alias store at most once for all chats`() {
        val store = store()
        val chats = chats()
        val listed = listPass(listViewModel(store.prefs), chats)
        assertEquals("every chat comes back, in order", chats.map { it.peerAddress }, listed.map { it.peerAddress })
        assertTrue("alias-map reads for ${chats.size} chats in one list pass: ${store.aliasMapReads.get()}", store.aliasMapReads.get() <= 1)
        assertTrue("single resolves for ${chats.size} chats in one list pass: ${store.resolves.get()}", store.resolves.get() <= 1)
    }

    @Test
    fun `the list pass gives each chat the per-chat Team answer`() {
        val chats = chats()
        val perChat = chats.associate { it.peerAddress to TeamCallBlock.isTeamPeer(it.peerAddress, store().prefs) }
        val listed = listPass(listViewModel(store().prefs), chats).associate { it.peerAddress to it.isTeamChat }
        assertEquals(perChat, listed)
        assertFalse("a normal chat is never the Team", listed.filterKeys { it != STALE_TEAM }.values.any { it })
        if (ZchatTeamConstants.ADDRESS.isNotBlank()) assertTrue("the stale Team representation is the Team", listed.getValue(STALE_TEAM))
    }

    @Test
    fun `the pass ends with the list step - the next plain Team check reads the store again`() {
        val store = store()
        listPass(listViewModel(store.prefs), chats())
        val afterPass = store.aliasMapReads.get()
        TeamCallBlock.isTeamPeer(peer(1), store.prefs)
        assertEquals("a plain check after the list pass", afterPass + 1, store.aliasMapReads.get())
    }
}
