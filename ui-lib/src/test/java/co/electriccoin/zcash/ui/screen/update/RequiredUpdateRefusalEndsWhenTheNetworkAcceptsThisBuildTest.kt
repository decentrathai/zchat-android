package co.electriccoin.zcash.ui.screen.update

import android.content.SharedPreferences
import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import co.electriccoin.zcash.ui.screen.chat.view.SourceScan
import org.junit.Test
import java.io.File
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * ZC-2025 follow-up (Fable review of 56e362d9a, findings F1 and F5, 17 Nov 2026).
 *
 * At 56e362d9a RequiredUpdateNotification keeps `refused_build_version_code` / `refused_at_millis` once the network
 * refused this build and never clears them. When the network accepts this build again (the user switched away from a
 * lagging server: NetworkUpgradeGuard.onSynchronizerStarted clears the in-memory latch and the synchronizer gets past
 * setup), the stamp still says "refused", so the next ORDINARY update posts the "can't send on the upgraded network"
 * notification, and a 0x2025 notification already in the shade is never taken back.
 *
 * Wanted (names the implementer must use; reached by reflection so this file compiles before they exist):
 *  object RequiredUpdateNotification, pure over the stamp's SharedPreferences:
 *   - `rememberRefusal(prefs: SharedPreferences, installedVersionCode: Long, nowMillis: Long)`
 *   - `wasRefused(prefs: SharedPreferences, installedVersionCode: Long): Boolean`  (per build)
 *   - `forgetRefusal(prefs: SharedPreferences, installedVersionCode: Long)`  (this build got past setup without a
 *     mismatch); production calls a `RequiredUpdateNotification.forgetRefusal(` overload from outside
 *     RequiredUpdateNotification.kt (the synchronizer path).
 *   - `needsVersionCheck(prefs: SharedPreferences, selfUpdateAllowed: Boolean, refusedNow: Boolean,
 *      installedVersionCode: Long, nowMillis: Long): Boolean`  (the worker's first step: store install -> false and
 *      writes nothing; refusedNow -> remembers the refusal and true; else wasRefused)
 *   - `notifyIfRequired(prefs: SharedPreferences, installedVersionCode: Long, updateAvailable: Boolean,
 *      remoteVersionCode: Int, remoteVersionName: String, post: (Int, String) -> Boolean): Boolean`  (posts only when
 *      a refusal holds for this build, an update is available and it is newer than the last notified one; the
 *      last-notified stamp is written only when [post] answered true; returns whether it posted)
 *   - `lastNotifiedVersionCode(prefs: SharedPreferences): Int`
 *   - `shouldCancelAtStart(prefs: SharedPreferences, selfUpdateAllowed: Boolean, installedVersionCode: Long): Boolean`
 *     (true when no refusal holds for this build or the install forbids self-update)
 *   - `fun cancelIfNoRefusal(context: Context)` that asks shouldCancelAtStart and cancels NOTIFICATION_ID; MainActivity
 *     calls `RequiredUpdateNotification.cancelIfNoRefusal(` at app start.
 *  RequiredUpdateWorker.doWork calls `needsVersionCheck(` before `fetchLatestVersion(` and `notifyIfRequired(` after.
 *
 * Everything is synthetic (version codes only).
 */
class RequiredUpdateRefusalEndsWhenTheNetworkAcceptsThisBuildTest {
    private val notice: Class<*> by lazy { Class.forName(NOTICE_CLASS) }
    private val instance: Any? by lazy { notice.getField("INSTANCE").get(null) }

    private fun method(
        name: String,
        vararg params: Class<*>,
    ): Method =
        runCatching { notice.getMethod(name, *params) }
            .getOrElse {
                throw AssertionError(
                    "RequiredUpdateNotification has no $name(${params.joinToString { it.simpleName }}): " +
                        "the refusal stamp has no SharedPreferences seam",
                )
            }

    private fun call(
        name: String,
        params: Array<Class<*>>,
        vararg args: Any?,
    ): Any? = method(name, *params).invoke(instance, *args)

    private fun remember(
        prefs: SharedPreferences,
        build: Long,
    ) {
        call("rememberRefusal", arrayOf(SP, LONG, LONG), prefs, build, NOW)
    }

    private fun wasRefused(
        prefs: SharedPreferences,
        build: Long,
    ) = call("wasRefused", arrayOf(SP, LONG), prefs, build) as Boolean

    private fun forget(
        prefs: SharedPreferences,
        build: Long,
    ) {
        call("forgetRefusal", arrayOf(SP, LONG), prefs, build)
    }

    private fun needsCheck(
        prefs: SharedPreferences,
        selfUpdateAllowed: Boolean,
        refusedNow: Boolean,
        build: Long,
    ) = call("needsVersionCheck", arrayOf(SP, BOOL, BOOL, LONG, LONG), prefs, selfUpdateAllowed, refusedNow, build, NOW)
        as Boolean

    private fun notifyIfRequired(
        prefs: SharedPreferences,
        build: Long,
        updateAvailable: Boolean,
        remote: Int,
        post: (Int, String) -> Boolean,
    ) = call(
        "notifyIfRequired",
        arrayOf(SP, LONG, BOOL, INT, String::class.java, Function2::class.java),
        prefs,
        build,
        updateAvailable,
        remote,
        "synthetic-$remote",
        post,
    ) as Boolean

    private fun lastNotified(prefs: SharedPreferences) = call("lastNotifiedVersionCode", arrayOf(SP), prefs) as Int

    private fun shouldCancelAtStart(
        prefs: SharedPreferences,
        selfUpdateAllowed: Boolean,
        build: Long,
    ) = call("shouldCancelAtStart", arrayOf(SP, BOOL, LONG), prefs, selfUpdateAllowed, build) as Boolean

    @Test
    fun a_refusal_is_kept_per_build() {
        val prefs = memoryPrefs()
        assertFalse(wasRefused(prefs, BUILD), "nothing was refused yet")
        remember(prefs, BUILD)
        assertTrue(wasRefused(prefs, BUILD), "the refusal of this build is kept for a fresh process")
        assertFalse(wasRefused(prefs, NEXT_BUILD), "a refusal of the older build does not hold for the updated one")
    }

    @Test
    fun the_refusal_ends_when_this_build_gets_past_setup_without_a_mismatch() {
        val prefs = memoryPrefs()
        remember(prefs, BUILD)
        forget(prefs, BUILD)
        assertFalse(wasRefused(prefs, BUILD), "the network accepted this build again, but the stamp still says refused")
    }

    @Test
    fun after_the_network_accepts_this_build_again_an_ordinary_update_posts_nothing() {
        val prefs = memoryPrefs()
        // A lagging server refused this build; the user switched servers and sync got past setup.
        assertTrue(needsCheck(prefs, selfUpdateAllowed = true, refusedNow = true, build = BUILD))
        forget(prefs, BUILD)
        // Later, in a fresh process (guard latch empty), an ordinary update is published.
        assertFalse(
            needsCheck(prefs, selfUpdateAllowed = true, refusedNow = false, build = BUILD),
            "the worker still checks as if the network refused this build",
        )
        var posts = 0
        val posted =
            notifyIfRequired(prefs, BUILD, updateAvailable = true, remote = 21301) { _, _ ->
                posts++
                true
            }
        assertFalse(posted, "an ordinary update posted the \"can't send\" notification")
        assertEquals(0, posts)
    }

    @Test
    fun the_worker_order_store_install_is_off_and_writes_nothing() {
        val prefs = memoryPrefs()
        assertFalse(needsCheck(prefs, selfUpdateAllowed = false, refusedNow = true, build = BUILD), "store install")
        assertFalse(wasRefused(prefs, BUILD), "a store install stamped a refusal")
        assertTrue((prefs as MemoryPrefsHandle).memory.isEmpty(), "a store install wrote the stamp file")
    }

    @Test
    fun the_worker_order_no_refusal_means_no_version_check() {
        val prefs = memoryPrefs()
        assertFalse(needsCheck(prefs, selfUpdateAllowed = true, refusedNow = false, build = BUILD))
    }

    @Test
    fun the_worker_order_a_refusal_and_a_newer_version_post_once() {
        val prefs = memoryPrefs()
        assertTrue(needsCheck(prefs, selfUpdateAllowed = true, refusedNow = true, build = BUILD), "refused now")
        assertTrue(needsCheck(prefs, selfUpdateAllowed = true, refusedNow = false, build = BUILD), "kept refusal")
        val seen = mutableListOf<Int>()
        val post: (Int, String) -> Boolean = { code, _ ->
            seen += code
            true
        }
        assertTrue(notifyIfRequired(prefs, BUILD, updateAvailable = true, remote = 21301, post = post))
        assertFalse(notifyIfRequired(prefs, BUILD, updateAvailable = true, remote = 21301, post = post), "twice")
        assertFalse(notifyIfRequired(prefs, BUILD, updateAvailable = false, remote = 21400, post = post), "none")
        assertEquals(listOf(21301), seen)
        assertEquals(21301, lastNotified(prefs))
    }

    @Test
    fun the_last_notified_stamp_is_written_only_after_a_successful_post() {
        val prefs = memoryPrefs()
        remember(prefs, BUILD)
        assertFalse(notifyIfRequired(prefs, BUILD, updateAvailable = true, remote = 21301) { _, _ -> false })
        assertEquals(0, lastNotified(prefs), "a post Android refused was stamped as notified")
        var posts = 0
        assertTrue(
            notifyIfRequired(prefs, BUILD, updateAvailable = true, remote = 21301) { _, _ ->
                posts++
                true
            },
            "after notifications are allowed, the same version must still be posted",
        )
        assertEquals(1, posts)
        assertEquals(21301, lastNotified(prefs))
    }

    @Test
    fun a_posted_notification_is_cancelled_at_app_start_when_no_refusal_holds() {
        val prefs = memoryPrefs()
        assertTrue(shouldCancelAtStart(prefs, selfUpdateAllowed = true, build = BUILD), "no refusal")
        remember(prefs, BUILD)
        assertFalse(shouldCancelAtStart(prefs, selfUpdateAllowed = true, build = BUILD), "the refusal still holds")
        assertTrue(shouldCancelAtStart(prefs, selfUpdateAllowed = false, build = BUILD), "store install")
        assertTrue(shouldCancelAtStart(prefs, selfUpdateAllowed = true, build = NEXT_BUILD), "the user updated")
        forget(prefs, BUILD)
        assertTrue(shouldCancelAtStart(prefs, selfUpdateAllowed = true, build = BUILD), "the network accepts it again")

        val src = SourceScan.stripComments(ChatResourceText.source("$UPDATE_DIR/RequiredUpdateNotification.kt"))
        val cancel = SourceScan.braceBlock(src, "fun cancelIfNoRefusal(")
        assertTrue("shouldCancelAtStart(" in cancel, "cancelIfNoRefusal does not ask shouldCancelAtStart:\n$cancel")
        assertTrue(Regex("""\.cancel\(\s*NOTIFICATION_ID\s*\)""").containsMatchIn(cancel), "nothing cancels 0x2025")
        val main = SourceScan.stripComments(ChatResourceText.source("$MAIN_JAVA/co/electriccoin/zcash/ui/MainActivity.kt"))
        assertTrue("RequiredUpdateNotification.cancelIfNoRefusal(" in main, "the app start never cancels a stale notice")
    }

    @Test
    fun the_worker_and_the_synchronizer_path_use_the_stamp_rules() {
        val worker =
            SourceScan.braceBlock(
                SourceScan.stripComments(ChatResourceText.source("$UPDATE_DIR/RequiredUpdateWorker.kt")),
                "override suspend fun doWork(",
            )
        val check = worker.indexOf("needsVersionCheck(")
        val fetch = worker.indexOf("fetchLatestVersion(")
        val notify = worker.indexOf("notifyIfRequired(")
        assertTrue(check >= 0 && fetch > check, "doWork does not ask needsVersionCheck before it fetches:\n$worker")
        assertTrue(notify > fetch, "doWork does not post through notifyIfRequired after the fetch:\n$worker")

        val callers =
            File(ChatResourceText.repoRoot, MAIN_JAVA)
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" && it.name != "RequiredUpdateNotification.kt" }
                .filter { "RequiredUpdateNotification.forgetRefusal(" in SourceScan.stripComments(it.readText()) }
                .map { it.name }
                .toList()
        assertTrue(callers.isNotEmpty(), "nothing clears the refusal when this build gets past setup")
    }

    /** Marker so a test can look at what was written. */
    private interface MemoryPrefsHandle {
        val memory: Map<String, Any?>
    }

    /** In-memory SharedPreferences (commit and apply write at once); also a [MemoryPrefsHandle]. */
    private fun memoryPrefs(): SharedPreferences {
        val memory = HashMap<String, Any?>()
        val handler =
            InvocationHandler { _, m, args ->
                when (m.name) {
                    "getMemory" -> memory
                    "getAll" -> HashMap(memory)
                    "contains" -> memory.containsKey(args!![0])
                    "getString", "getStringSet", "getInt", "getLong", "getFloat", "getBoolean" ->
                        memory[args!![0] as String] ?: args[1]
                    "edit" -> editor(memory)
                    "registerOnSharedPreferenceChangeListener", "unregisterOnSharedPreferenceChangeListener" -> null
                    "hashCode" -> System.identityHashCode(memory)
                    "equals" -> false
                    "toString" -> "memoryPrefs"
                    else -> throw UnsupportedOperationException(m.name)
                }
            }
        val interfaces = arrayOf(SharedPreferences::class.java, MemoryPrefsHandle::class.java)
        return Proxy.newProxyInstance(javaClass.classLoader, interfaces, handler) as SharedPreferences
    }

    private fun editor(memory: HashMap<String, Any?>): SharedPreferences.Editor {
        val changes = LinkedHashMap<String, Any?>()
        val removals = HashSet<String>()
        var clear = false
        lateinit var editor: SharedPreferences.Editor
        editor =
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences.Editor::class.java)) { _, m, args ->
                fun flush() {
                    if (clear) memory.clear()
                    removals.forEach { memory.remove(it) }
                    changes.forEach { (k, v) -> if (v == null) memory.remove(k) else memory[k] = v }
                }
                when (m.name) {
                    "putString", "putStringSet", "putInt", "putLong", "putFloat", "putBoolean" -> {
                        changes[args!![0] as String] = args[1]
                        editor
                    }
                    "remove" -> {
                        removals += args!![0] as String
                        editor
                    }
                    "clear" -> {
                        clear = true
                        editor
                    }
                    "commit" -> {
                        flush()
                        true
                    }
                    "apply" -> {
                        flush()
                        null
                    }
                    "hashCode" -> System.identityHashCode(changes)
                    "equals" -> false
                    "toString" -> "memoryEditor"
                    else -> throw UnsupportedOperationException(m.name)
                }
            } as SharedPreferences.Editor
        return editor
    }

    private companion object {
        const val NOTICE_CLASS = "co.electriccoin.zcash.ui.screen.update.RequiredUpdateNotification"
        const val MAIN_JAVA = "ui-lib/src/main/java"
        const val UPDATE_DIR = "$MAIN_JAVA/co/electriccoin/zcash/ui/screen/update"
        const val BUILD = 21300L
        const val NEXT_BUILD = 21301L
        const val NOW = 1_800_000_000_000L
        val SP: Class<*> = SharedPreferences::class.java
        val LONG: Class<*> = Long::class.javaPrimitiveType!!
        val INT: Class<*> = Int::class.javaPrimitiveType!!
        val BOOL: Class<*> = Boolean::class.javaPrimitiveType!!
    }
}
