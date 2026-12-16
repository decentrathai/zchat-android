package co.electriccoin.zcash.ui.call

import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

/**
 * ZC-1898 (b), Fable review of ZC-1893: TeamCallBlock.onePass keeps the Team identity in a ThreadLocal for its block.
 * The branches that end a pass early or inside another pass were untested: a block that throws, and a pass nested in
 * a pass. After either, the next plain [TeamCallBlock.isTeamPeer] must read the store again (a leaked pass would
 * answer later checks from an old alias map, so a new Team alias would go unseen). Synthetic addresses only.
 */
class Zc1898TeamPassEdgesTest {
    private companion object {
        const val TEAM = "usyntheticteamaddressforzc1898only"
        const val OLD_TEAM = "usyntheticoldteamstandinforzc1898"
        const val LIVE = "usyntheticliveteamaddressforzc1898"
        const val NEW_LIVE = "usyntheticnewliveteamaddresszc1898"
        const val NORMAL = "usyntheticnormalcontactforzc1898"

        fun sha256(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private val oldSha = sha256(OLD_TEAM)

    private class Boom : RuntimeException("synthetic failure inside a Team pass")

    private class CountingStore(
        val aliases: MutableMap<String, String>,
    ) {
        val aliasMapReads = AtomicInteger()

        val prefs: ZchatPreferences =
            Proxy.newProxyInstance(
                ZchatPreferences::class.java.classLoader,
                arrayOf(ZchatPreferences::class.java),
            ) { proxy, method, args ->
                when (method.name) {
                    "resolvePeerAddress" -> (args!![0] as String).let { aliases[it] ?: it }
                    "getPeerAddressAliases" -> {
                        aliasMapReads.incrementAndGet()
                        HashMap(aliases)
                    }
                    "toString" -> "Zc1898EdgePrefs"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args!![0]
                    else -> throw UnsupportedOperationException("unexpected ZchatPreferences call: ${method.name}")
                }
            } as ZchatPreferences
    }

    private fun store() = CountingStore(mutableMapOf(TEAM to LIVE))

    private fun isTeam(
        peer: String,
        prefs: ZchatPreferences,
    ): Boolean = TeamCallBlock.isTeamPeer(peer, prefs, teamAddress = TEAM, oldTeamSha256 = oldSha)

    private fun <T> pass(
        prefs: ZchatPreferences,
        block: () -> T,
    ): T = TeamCallBlock.onePass(prefs, teamAddress = TEAM, oldTeamSha256 = oldSha, block = block)

    @Test
    fun `a pass whose block throws rethrows it and ends - the next plain check reads the store again`() {
        val store = store()
        val boom = Boom()
        val thrown =
            runCatching {
                pass(store.prefs) {
                    assertTrue(isTeam(LIVE, store.prefs))
                    assertFalse(isTeam(NORMAL, store.prefs))
                    throw boom
                }
            }.exceptionOrNull()
        assertSame("the block's own exception comes out of onePass", boom, thrown)
        assertEquals("one read inside the pass", 1, store.aliasMapReads.get())

        store.aliases[TEAM] = NEW_LIVE
        assertTrue("the next plain check sees the new alias", isTeam(NEW_LIVE, store.prefs))
        assertEquals("the next plain check read the store again", 2, store.aliasMapReads.get())
        assertFalse("the old live address is no longer the Team", isTeam(LIVE, store.prefs))
        assertEquals(3, store.aliasMapReads.get())
    }

    @Test
    fun `a nested pass hands the outer pass back, and after both the next plain check reads the store again`() {
        val store = store()
        pass(store.prefs) {
            assertTrue(isTeam(LIVE, store.prefs))
            assertEquals("the outer pass read once", 1, store.aliasMapReads.get())
            pass(store.prefs) {
                assertTrue(isTeam(LIVE, store.prefs))
                assertFalse(isTeam(NORMAL, store.prefs))
            }
            assertEquals("the inner pass read once of its own", 2, store.aliasMapReads.get())
            assertTrue(isTeam(LIVE, store.prefs))
            assertFalse(isTeam(NORMAL, store.prefs))
            assertEquals("back in the outer pass: its one read is used again", 2, store.aliasMapReads.get())
        }

        store.aliases[TEAM] = NEW_LIVE
        assertTrue("the next plain check sees the new alias", isTeam(NEW_LIVE, store.prefs))
        assertEquals("the next plain check read the store again", 3, store.aliasMapReads.get())
    }

    @Test
    fun `a nested pass that throws hands the outer pass back, and after both the next plain check reads again`() {
        val store = store()
        pass(store.prefs) {
            assertTrue(isTeam(LIVE, store.prefs))
            val thrown = runCatching { pass(store.prefs) { isTeam(LIVE, store.prefs).also { throw Boom() } } }.exceptionOrNull()
            assertTrue("the inner block's exception comes out", thrown is Boom)
            val reads = store.aliasMapReads.get()
            assertTrue(isTeam(LIVE, store.prefs))
            assertEquals("back in the outer pass after the inner one threw", reads, store.aliasMapReads.get())
        }
        val afterBoth = store.aliasMapReads.get()
        isTeam(LIVE, store.prefs)
        assertEquals("the next plain check read the store again", afterBoth + 1, store.aliasMapReads.get())
    }
}
