package co.electriccoin.zcash.ui.screen.chat.datasource

import android.content.SharedPreferences
import co.electriccoin.zcash.ui.call.TeamCallBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.util.Collections

/**
 * ZC-1897: ZchatPreferencesImpl.getPeerAddressAliases on the real code over an in-memory conv-mapping store (the impl
 * is allocated without its constructor, which opens Android stores the JVM has not): aliases written by
 * setPeerAddressAlias come back as source -> canonical; the store's other keys (`peer:`, `conv:`), a non-String alias
 * value and a blank one are left out; clearPeerAddressAlias removes one; and the Team rule reads that store the same
 * way, in and out of a list pass. Synthetic addresses only.
 */
class Zc1897PeerAddressAliasesRealStoreTest {
    private companion object {
        const val TEAM = "usyntheticteamaddressforthistestonly"
        const val OLD_TEAM = "usyntheticoldteamaddressstandin"
        const val TEAM_LIVE = "usyntheticlivereceiveaddressofteam"
        const val OLD_LIVE = "usyntheticlivereceiveaddressofoldteam"
        const val STALE = "usyntheticstalerepresentationofapeer"
        const val LIVE = "usyntheticlivereceiveaddressofapeer"

        fun sha256(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private val mapping = MemoryPrefs()
    private val store: ZchatPreferencesImpl = realStore(mapping)

    private fun seedOtherKeys() {
        mapping
            .edit()
            .putString("peer:$LIVE", "conv-synthetic-1")
            .putString("conv:conv-synthetic-1", LIVE)
            .putInt("alias:usyntheticnonstringvalue", 7)
            .putString("alias:usyntheticblankvalue", "")
            .commit()
    }

    @Test
    fun `aliases round-trip and the store's other keys and values are left out`() {
        seedOtherKeys()
        store.setPeerAddressAlias(STALE, LIVE)
        store.setPeerAddressAlias(TEAM, TEAM_LIVE)
        assertEquals(mapOf(STALE to LIVE, TEAM to TEAM_LIVE), store.getPeerAddressAliases())
        assertEquals(LIVE, store.resolvePeerAddress(STALE))
        assertEquals(LIVE, store.resolvePeerAddress(LIVE))

        store.clearPeerAddressAlias(STALE)
        assertEquals(mapOf(TEAM to TEAM_LIVE), store.getPeerAddressAliases())
        assertEquals("the other keys are untouched", "conv-synthetic-1", mapping.getString("peer:$LIVE", null))
    }

    @Test
    fun `the Team rule reads the real store - reverse aliases blocked, a normal alias not`() {
        seedOtherKeys()
        store.setPeerAddressAlias(TEAM, TEAM_LIVE)
        store.setPeerAddressAlias(OLD_TEAM, OLD_LIVE)
        store.setPeerAddressAlias(STALE, LIVE)
        val oldSha = sha256(OLD_TEAM)
        val peers = listOf(TEAM, OLD_TEAM, TEAM_LIVE, OLD_LIVE, STALE, LIVE, "usyntheticnonstringvalue", "usyntheticblankvalue")
        val perChat = peers.associateWith { TeamCallBlock.isTeamPeer(it, store, TEAM, oldSha) }
        val inPass =
            TeamCallBlock.onePass(store, TEAM, oldSha) {
                peers.associateWith { TeamCallBlock.isTeamPeer(it, store, TEAM, oldSha) }
            }
        assertEquals(perChat, inPass)
        for (team in listOf(TEAM, OLD_TEAM, TEAM_LIVE, OLD_LIVE)) assertTrue("$team is the Team", inPass.getValue(team))
        for (other in listOf(STALE, LIVE, "usyntheticnonstringvalue", "usyntheticblankvalue")) {
            assertFalse("$other is not the Team", inPass.getValue(other))
        }
    }

    private fun realStore(convMapping: SharedPreferences): ZchatPreferencesImpl {
        val unsafe =
            Class
                .forName("sun.misc.Unsafe")
                .getDeclaredField("theUnsafe")
                .apply { isAccessible = true }
                .get(null)
        val impl =
            unsafe.javaClass
                .getMethod("allocateInstance", Class::class.java)
                .invoke(unsafe, ZchatPreferencesImpl::class.java) as ZchatPreferencesImpl
        ZchatPreferencesImpl::class.java
            .getDeclaredField("convMappingPrefs")
            .apply { isAccessible = true }
            .set(impl, convMapping)
        return impl
    }

    /** A plain in-memory SharedPreferences: edits apply at once on apply()/commit(); a wrong-type read throws. */
    private class MemoryPrefs : SharedPreferences {
        private val map = Collections.synchronizedMap(LinkedHashMap<String, Any?>())

        override fun getAll(): MutableMap<String, *> = synchronized(map) { LinkedHashMap(map) }

        override fun getString(
            key: String,
            defValue: String?,
        ): String? = map[key] as String? ?: defValue

        override fun getStringSet(
            key: String,
            defValues: MutableSet<String>?,
        ): MutableSet<String>? {
            @Suppress("UNCHECKED_CAST")
            return map[key] as MutableSet<String>? ?: defValues
        }

        override fun getInt(
            key: String,
            defValue: Int,
        ): Int = map[key] as Int? ?: defValue

        override fun getLong(
            key: String,
            defValue: Long,
        ): Long = map[key] as Long? ?: defValue

        override fun getFloat(
            key: String,
            defValue: Float,
        ): Float = map[key] as Float? ?: defValue

        override fun getBoolean(
            key: String,
            defValue: Boolean,
        ): Boolean = map[key] as Boolean? ?: defValue

        override fun contains(key: String): Boolean = map.containsKey(key)

        override fun edit(): SharedPreferences.Editor = MemoryEditor()

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private inner class MemoryEditor : SharedPreferences.Editor {
            private val puts = LinkedHashMap<String, Any?>()
            private val removes = mutableSetOf<String>()
            private var clear = false

            override fun putString(
                key: String,
                value: String?,
            ) = apply { puts[key] = value }

            override fun putStringSet(
                key: String,
                values: MutableSet<String>?,
            ) = apply { puts[key] = values }

            override fun putInt(
                key: String,
                value: Int,
            ) = apply { puts[key] = value }

            override fun putLong(
                key: String,
                value: Long,
            ) = apply { puts[key] = value }

            override fun putFloat(
                key: String,
                value: Float,
            ) = apply { puts[key] = value }

            override fun putBoolean(
                key: String,
                value: Boolean,
            ) = apply { puts[key] = value }

            override fun remove(key: String) = apply { removes += key }

            override fun clear() = apply { clear = true }

            override fun commit(): Boolean {
                synchronized(map) {
                    if (clear) map.clear()
                    removes.forEach { map.remove(it) }
                    map.putAll(puts)
                }
                return true
            }

            override fun apply() {
                commit()
            }
        }
    }
}
