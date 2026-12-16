package co.electriccoin.zcash.ui.call

import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

/**
 * ZC-1893: the chat list re-emits every second (the sync countdown) and ChatViewModel.withLiveStatus set
 * Conversation.isTeamChat with TeamCallBlock.isTeamPeer for every chat on each emission: per chat a full copy of the
 * conv-mapping store (getPeerAddressAliases), two resolves and old-Team hashes, on the main thread. The Team identity
 * (the alias map, the reverse-alias targets) is now read once per list pass ([TeamCallBlock.onePass], like `drafts`),
 * and every chat in the pass is answered from it with the same result the per-chat rule gives. Synthetic addresses only.
 */
class Zc1893TeamCheckOncePerPassTest {
    private companion object {
        const val TEAM = "usyntheticteamaddressforthistestonly"
        const val OLD_TEAM = "usyntheticoldteamaddressstandin"
        const val LIVE = "usyntheticlivereceiveaddressofteam"
        const val LIVE_OLD = "usyntheticlivereceiveaddressofoldteam"
        const val STALE = "usyntheticstalerepresentationofteam"
        const val CHATS = 40

        fun sha256(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private val oldSha = sha256(OLD_TEAM)

    private class CountingStore(
        val aliases: MutableMap<String, String>,
    ) {
        val aliasMapReads = AtomicInteger()
        val resolves = AtomicInteger()

        val prefs: ZchatPreferences =
            Proxy.newProxyInstance(
                ZchatPreferences::class.java.classLoader,
                arrayOf(ZchatPreferences::class.java),
            ) { proxy, method, args ->
                when (method.name) {
                    "resolvePeerAddress" -> {
                        resolves.incrementAndGet()
                        (args!![0] as String).let { aliases[it] ?: it }
                    }
                    "getPeerAddressAliases" -> {
                        aliasMapReads.incrementAndGet()
                        HashMap(aliases)
                    }
                    "toString" -> "Zc1893CountingPrefs"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args!![0]
                    else -> throw UnsupportedOperationException("unexpected ZchatPreferences call: ${method.name}")
                }
            } as ZchatPreferences
    }

    /** [CHATS] normal chats (half with an alias of their own), plus every Team shape. */
    private fun store(): CountingStore {
        val aliases = mutableMapOf(TEAM to LIVE, OLD_TEAM.uppercase() to LIVE_OLD, STALE to TEAM)
        for (i in 0 until CHATS) if (i % 2 == 0) aliases["usyntheticnormalstale$i"] = "usyntheticnormallive$i"
        return CountingStore(aliases)
    }

    private fun peers(): List<String> =
        listOf(TEAM, OLD_TEAM, LIVE, LIVE_OLD, STALE, "", " ") +
            (0 until CHATS).map { "usyntheticnormallive$it" } +
            (0 until CHATS step 2).map { "usyntheticnormalstale$it" }

    private fun isTeam(
        peer: String,
        prefs: ZchatPreferences,
    ): Boolean = TeamCallBlock.isTeamPeer(peer, prefs, teamAddress = TEAM, oldTeamSha256 = oldSha)

    private val onePass: Method? by lazy {
        TeamCallBlock::class.java.methods.firstOrNull { m ->
            m.name == "onePass" &&
                m.parameterTypes.toList() ==
                listOf(ZchatPreferences::class.java, String::class.java, String::class.java, Function0::class.java)
        }
    }

    /** Runs [block] inside TeamCallBlock.onePass(prefs, TEAM, oldSha) { … } (looked up so this test compiles before it). */
    private fun <T> inOnePass(
        prefs: ZchatPreferences,
        block: () -> T,
    ): T {
        val method = onePass ?: throw AssertionError("TeamCallBlock.onePass(prefs, teamAddress, oldTeamSha256, block) is missing")
        @Suppress("UNCHECKED_CAST")
        return try {
            method.invoke(TeamCallBlock, prefs, TEAM, oldSha, block) as T
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    @Test
    fun `one list pass reads the alias store once, not once per chat`() {
        val store = store()
        val peers = peers()
        inOnePass(store.prefs) { peers.forEach { isTeam(it, store.prefs) } }
        assertTrue("alias-map copies for ${peers.size} chats: ${store.aliasMapReads.get()}", store.aliasMapReads.get() <= 1)
        assertTrue("single resolves for ${peers.size} chats: ${store.resolves.get()}", store.resolves.get() <= 1)
    }

    @Test
    fun `inside a pass every chat gets the per-chat rule's answer - Team shapes blocked, normal contacts not`() {
        val peers = peers()
        val perChat = peers.associateWith { isTeam(it, store().prefs) }
        val store = store()
        val inPass = inOnePass(store.prefs) { peers.associateWith { isTeam(it, store.prefs) } }
        assertEquals(perChat, inPass)
        for (team in listOf(TEAM, OLD_TEAM, LIVE, LIVE_OLD, STALE)) assertTrue("$team is the Team", inPass.getValue(team))
        assertEquals("normal contacts are never the Team", 0, inPass.count { (peer, team) -> "normal" in peer && team })
    }

    @Test
    fun `a pass ends with its block - the next read sees a new alias`() {
        val store = store()
        inOnePass(store.prefs) { isTeam("usyntheticnewlive", store.prefs) }
        store.aliases[TEAM] = "usyntheticnewlive"
        assertTrue(isTeam("usyntheticnewlive", store.prefs))
        assertTrue("a new pass sees it too", inOnePass(store.prefs) { isTeam("usyntheticnewlive", store.prefs) })
    }

    @Test
    fun `a pass for another store is not used for this one`() {
        val other = store()
        val mine = CountingStore(mutableMapOf(TEAM to "usyntheticminelive"))
        inOnePass(other.prefs) {
            assertTrue(isTeam("usyntheticminelive", mine.prefs))
            assertEquals(false, isTeam(LIVE, mine.prefs))
        }
    }

    /**
     * ZC-1898: that the per-chat map runs inside one Team pass is now proven on behaviour (Zc1898ChatListTeamPassTest
     * drives ChatViewModel.conversationsWithLiveStatus over a counting store); this pins that the list's combine
     * hands its chats to that step.
     */
    @Test
    fun `the chat list hands its per-chat map to the one-Team-pass step`() {
        val vm = source("screen/chat/viewmodel/ChatViewModel.kt")
        val wiring =
            Regex(
                """val conversationsWithStatus\s*=\s*conversationsWithLiveStatus\(\s*conversations,\s*drafts,\s*readMarkerMap,\s*nowMs\s*\)""",
            )
        assertTrue(
            "the list must call `conversationsWithLiveStatus(conversations, drafts, readMarkerMap, nowMs)`",
            wiring.containsMatchIn(vm),
        )
        val step =
            Regex(
                """private fun conversationsWithLiveStatus\([^)]*\)\s*:\s*List<Conversation>\s*=\s*TeamCallBlock\.onePass\(zchatPreferences\)\s*\{\s*conversations\.map \{ conversation ->""",
            )
        assertTrue(
            "the step's `conversations.map` must run inside `TeamCallBlock.onePass(zchatPreferences) {`",
            step.containsMatchIn(vm),
        )
    }

    private fun source(path: String): String {
        val start = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var dir: File? = start
        repeat(8) {
            val current = dir ?: return@repeat
            for (module in listOf(current, current.resolve("ui-lib"))) {
                val file = module.resolve("src/main/java/co/electriccoin/zcash/ui").resolve(path)
                if (file.isFile) return file.readText()
            }
            dir = current.parentFile
        }
        throw AssertionError("could not locate $path from ${start.path}")
    }
}
