package co.electriccoin.zcash.ui.screen.update

import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import co.electriccoin.zcash.ui.screen.chat.view.SourceScan
import org.junit.Test
import java.io.File
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * ZC-2025 (update test 2.12.4 -> 2.13.0 on the Fold, 17 Nov 2026): the update is offered only by a dialog that the
 * update overlay raises when the app is opened (UpdateCheckOverlay's LaunchedEffect). A user who does not open ZChat
 * never learns that a required update is waiting. At b3dc89166 2.13.x has no background check and no notification.
 *
 * Wanted (W-160, W-159):
 *  - a background check (a WorkManager CoroutineWorker in screen/update/, FOSS only like the overlay) that asks the
 *    update server through the same bare version request the overlay uses: no query, no header, no identifier;
 *  - when that check finds a required update, one system notification on the update's own channel, with an action
 *    that opens the update dialog;
 *  - once per version: the same version never notifies twice, a newer one notifies again;
 *  - the notification's texts are update-screen string resources in English and Spanish.
 *
 * The decision lives in `RequiredUpdateNotification` (an object in this package) and is reached by name, so this
 * file compiles before it exists:
 *  - `shouldNotify(requiredUpdateAvailable: Boolean, remoteVersionCode: Int, lastNotifiedVersionCode: Int): Boolean`
 *    (0 = never notified);
 *  - `const val CHANNEL_ID: String`, `const val EXTRA_OPEN_UPDATE: String`.
 *
 * Orchestrator decisions, 17 Nov 2026:
 *  (a) "required" means exactly: an update is available (`isUpdateAvailable`) AND `NetworkUpgradeGuard` says the
 *      network refuses this build. No other trigger, no new field from the server, no change to what the app sends
 *      (W-159). Pinned by `RequiredUpdateNotification.isRequired(updateAvailable: Boolean, refusedByNetwork: Boolean)`
 *      and by the worker asking both.
 *  (b) Destroy All and Reset handle the new channel, job and stamp the same way as every other ZChat channel, job and
 *      preference: the worker `RequiredUpdateWorker` (file RequiredUpdateWorker.kt) is enqueued as unique periodic work
 *      under its own `const val UNIQUE_NAME` (cancelled with all work by both); the "last notified" stamp lives in its
 *      own preferences file `RequiredUpdateNotification.STAMP_PREFS_NAME` (not the kept zchat_update_check), so both
 *      delete it by listing; the channel goes with every channel. The rows are in DestroyInventoryTest and
 *      ResetInventoryTest.
 */
class RequiredUpdateNotifiesInTheBackgroundTest {
    private val notice: Class<*> by lazy {
        runCatching { Class.forName(NOTICE_CLASS) }.getOrElse { throw AssertionError("$NOTICE_CLASS does not exist") }
    }

    private fun constant(name: String): String =
        runCatching { notice.getField(name).get(null) as String }
            .getOrElse { throw AssertionError("$NOTICE_CLASS has no const $name") }

    private fun shouldNotify(
        required: Boolean,
        remote: Int,
        lastNotified: Int,
    ): Boolean {
        val method: Method =
            runCatching {
                notice.getMethod(
                    "shouldNotify",
                    Boolean::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                )
            }.getOrElse { throw AssertionError("$NOTICE_CLASS has no shouldNotify(Boolean, Int, Int)") }
        return method.invoke(notice.getField("INSTANCE").get(null), required, remote, lastNotified) as Boolean
    }

    private val updateSources: String by lazy {
        File(ChatResourceText.repoRoot, UPDATE_DIR)
            .listFiles { f -> f.extension == "kt" }
            .orEmpty()
            .sortedBy { it.name }
            .joinToString("\n") { SourceScan.stripComments(it.readText()) }
    }

    private val otherMainSources: List<Pair<File, String>> by lazy {
        File(ChatResourceText.repoRoot, MAIN_JAVA)
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" && !it.path.contains("/screen/update/") }
            .map { it to SourceScan.stripComments(it.readText()) }
            .toList()
    }

    @Test
    fun a_required_update_notifies_once_per_version() {
        assertTrue(shouldNotify(required = true, remote = 21301, lastNotified = 0), "first required update")
        assertFalse(shouldNotify(required = true, remote = 21301, lastNotified = 21301), "same version twice")
        assertTrue(shouldNotify(required = true, remote = 21400, lastNotified = 21301), "a newer required version")
        assertFalse(shouldNotify(required = true, remote = 21300, lastNotified = 21301), "an older version")
    }

    @Test
    fun an_update_that_is_not_required_posts_no_notification() {
        assertFalse(shouldNotify(required = false, remote = 21301, lastNotified = 0))
    }

    @Test
    fun the_notification_has_its_own_channel() {
        val channel = constant("CHANNEL_ID")
        assertTrue(channel.isNotBlank())
        assertTrue("NotificationChannel(" in updateSources, "screen/update/ creates no notification channel")
        val reused = otherMainSources.filter { (_, src) -> "\"$channel\"" in src }.map { it.first.name }
        assertEquals(emptyList(), reused, "the update channel id \"$channel\" is also used by $reused")
    }

    @Test
    fun the_notification_action_opens_the_update_dialog() {
        val extra = constant("EXTRA_OPEN_UPDATE")
        assertTrue("addAction(" in updateSources, "the update notification has no action")
        assertTrue("PendingIntent.getActivity(" in updateSources, "the action does not open the app")
        val readers =
            (otherMainSources.map { it.second } + updateSources).filter { src ->
                ("EXTRA_OPEN_UPDATE" in src || "\"$extra\"" in src) &&
                    Regex("""get\w*Extra\(|hasExtra\(""").containsMatchIn(src) &&
                    "UpdateCheckTrigger.trigger()" in src
            }
        assertTrue(readers.isNotEmpty(), "nothing reads $extra and opens the update dialog (UpdateCheckTrigger)")
    }

    @Test
    fun the_check_runs_in_the_background_in_foss_builds_only() {
        assertTrue(": CoroutineWorker(" in updateSources, "screen/update/ has no background worker")
        val worker = SourceScan.braceBlock(updateSources, ": CoroutineWorker(")
        assertTrue("IS_SELF_UPDATE_ENABLED" in worker, "the background check is not FOSS-only:\n$worker")
        // W-167.2 "Off for store installs": the background check asks the same installer seam as the overlay,
        // before it fetches anything.
        val gate = worker.indexOf("isSelfUpdateAllowed(")
        assertTrue(gate >= 0, "the background check does not ask UpdateInstallSource.isSelfUpdateAllowed")
        val fetch = worker.indexOf("fetchLatestVersion(")
        assertTrue(fetch < 0 || gate < fetch, "the background check fetches before it asks isSelfUpdateAllowed")
        assertTrue("RequiredUpdateNotification" in worker, "the worker does not use the once-per-version rule")
        val enqueue = Regex("""enqueue\w*\(""")
        val enqueuedElsewhere =
            otherMainSources.any { (_, src) ->
                enqueue.containsMatchIn(src) && "Update" in src && "Worker" in src
            }
        val enqueued = enqueuedElsewhere || enqueue.containsMatchIn(updateSources)
        assertTrue(enqueued, "the update worker is never scheduled")
    }

    @Test
    fun the_background_check_sends_no_ip_derived_or_device_identifier() {
        // W-159: the phone sends nothing but the bare GET; the server's bucket is its own business.
        val worker = SourceScan.braceBlock(updateSources, ": CoroutineWorker(")
        assertTrue("fetchLatestVersion()" in worker, "the worker does not use the overlay's bare version request")
        assertTrue(
            "private const val VERSION_URL = \"https://api.zsend.xyz/app/version\"" in updateSources,
            "the version URL changed (a query would carry a signal)",
        )
        for (sent in listOf("header(", "parameter(", "userAgent(", "setRequestProperty(", "?channel", "ANDROID_ID")) {
            assertFalse(sent in updateSources, "screen/update/ sends $sent with the update check")
        }
    }

    @Test
    fun the_notification_texts_are_update_strings_in_english_and_spanish() {
        val en = updateStrings("values").filterKeys { it.startsWith("update_notification_") }
        val es = updateStrings("values-es").filterKeys { it.startsWith("update_notification_") }
        assertTrue(en.isNotEmpty(), "no update_notification_* text in ui/update/values")
        assertEquals(en.keys, es.keys, "update_notification_* keys differ between English and Spanish")
        for (key in en.keys) {
            assertTrue("R.string.$key" in updateSources, "$key is not used by screen/update/")
        }
    }

    @Test
    fun decision_a_required_means_an_available_update_that_the_network_refuses_this_build_for() {
        val method: Method =
            runCatching {
                notice.getMethod("isRequired", Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
            }.getOrElse { throw AssertionError("$NOTICE_CLASS has no isRequired(Boolean, Boolean)") }
        val instance = notice.getField("INSTANCE").get(null)

        fun required(
            available: Boolean,
            refused: Boolean,
        ) = method.invoke(instance, available, refused) as Boolean
        assertTrue(required(available = true, refused = true), "available and refused by the network")
        assertFalse(required(available = true, refused = false), "an ordinary update is not required")
        assertFalse(required(available = false, refused = true), "refused but nothing newer is published")
        assertFalse(required(available = false, refused = false), "nothing")
    }

    @Test
    fun decision_a_the_worker_asks_the_network_guard_and_nothing_new_from_the_server() {
        val worker = SourceScan.braceBlock(updateSources, ": CoroutineWorker(")
        assertTrue("NetworkUpgradeGuard." in worker, "the worker does not ask NetworkUpgradeGuard:\n$worker")
        assertTrue("isUpdateAvailable(" in worker, "the worker does not ask isUpdateAvailable:\n$worker")
        assertTrue("isRequired(" in worker, "the worker does not decide through RequiredUpdateNotification.isRequired")
        val fields =
            Class
                .forName("co.electriccoin.zcash.ui.screen.update.AppVersionResponse")
                .declaredFields
                .filterNot { Modifier.isStatic(it.modifiers) }
                .map { it.name }
                .toSet()
        assertEquals(
            setOf("versionCode", "versionName", "downloadUrl", "changelog"),
            fields,
            "the version document gained a field: no server signal decides 'required'",
        )
    }

    @Test
    fun decision_b_the_job_has_its_own_unique_name() {
        val workerClass =
            runCatching { Class.forName(WORKER_CLASS) }.getOrElse { throw AssertionError("$WORKER_CLASS does not exist") }
        val name =
            runCatching { workerClass.getField("UNIQUE_NAME").get(null) as String }
                .getOrElse { throw AssertionError("$WORKER_CLASS has no const UNIQUE_NAME") }
        assertTrue(name.isNotBlank())
        val workerFile = File(ChatResourceText.repoRoot, "$UPDATE_DIR/RequiredUpdateWorker.kt")
        assertTrue(workerFile.isFile, "the worker is not in screen/update/RequiredUpdateWorker.kt")
        val src = SourceScan.stripComments(workerFile.readText())
        assertTrue(
            Regex("""enqueueUniquePeriodicWork\(\s*UNIQUE_NAME\b""").containsMatchIn(src),
            "the worker is not enqueued as unique periodic work under UNIQUE_NAME",
        )
        val reused = otherMainSources.filter { (_, s) -> "\"$name\"" in s }.map { it.first.name }
        assertEquals(emptyList(), reused, "the update job name \"$name\" is also used by $reused")
    }

    @Test
    fun decision_b_the_stamp_is_its_own_file_that_no_reset_keeps() {
        val stamp = constant("STAMP_PREFS_NAME")
        assertTrue(stamp.isNotBlank())
        assertFalse(stamp == "zchat_update_check", "the stamp shares the update check's file, which a Reset keeps")
        assertTrue(
            Regex("""getSharedPreferences\(\s*STAMP_PREFS_NAME\b""").containsMatchIn(updateSources),
            "the stamp is not opened through STAMP_PREFS_NAME",
        )
        val resetWipe = Class.forName("co.electriccoin.zcash.ui.screen.chat.util.ResetWipe")
        val kept =
            (resetWipe.getMethod("getKEPT_WITHOUT_KEEP").invoke(resetWipe.getField("INSTANCE").get(null)) as List<*>)
                .map { it!!.javaClass.getMethod("getPath").invoke(it) as String }
        assertFalse("shared_prefs/$stamp.xml" in kept, "a Reset keeps the stamp file")
    }

    private fun updateStrings(dir: String): Map<String, String> =
        File(ChatResourceText.repoRoot, "$UPDATE_RES/$dir")
            .listFiles { f -> f.extension == "xml" }
            .orEmpty()
            .fold(emptyMap()) { acc, f ->
                acc +
                    Regex("""<string name="([^"]+)"[^>]*>(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
                        .findAll(f.readText())
                        .associate { it.groupValues[1] to it.groupValues[2] }
            }

    private companion object {
        const val NOTICE_CLASS = "co.electriccoin.zcash.ui.screen.update.RequiredUpdateNotification"
        const val WORKER_CLASS = "co.electriccoin.zcash.ui.screen.update.RequiredUpdateWorker"
        const val MAIN_JAVA = "ui-lib/src/main/java"
        const val UPDATE_DIR = "$MAIN_JAVA/co/electriccoin/zcash/ui/screen/update"
        const val UPDATE_RES = "ui-lib/src/main/res/ui/update"
    }
}
