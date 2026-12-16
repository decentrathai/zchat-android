package co.electriccoin.zcash.ui.qa

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ZC-2224 (Fable review of fix/2131-play 33fa16635, after W-186 and W-187):
 * - the Play publish task uploads the store release under ZCHAT_PLAY_PACKAGE_NAME (io.zchat), not the base
 *   package xyz.zsend.zchat, and the inherited deploy workflow cannot publish anything: no push trigger, and its
 *   build-and-deploy job is switched off;
 * - the crash-report opt-in (its two screens, routes, home message and texts, one of which said "We use Firebase
 *   Crashlytics") is gone: no build has Firebase and no code path could reach it;
 * - the updater's FileProvider authority comes from context.packageName, not a hard-coded base;
 * - AdvancedSettingsVM keeps no unused versionInfo.
 * Gradle-free: reads build scripts, the workflow and the sources only.
 */
class PlayBuildLeftoversAreGoneTest {
    private val root: File =
        listOf(File(".."), File("."))
            .map { it.canonicalFile }
            .firstOrNull { File(it, "settings.gradle.kts").isFile && File(it, "ui-lib").isDirectory }
            ?: fail("repo root not found from ${File(".").absolutePath}")

    private fun file(path: String) = File(root, path)

    private fun read(path: String) = file(path).takeIf(File::isFile)?.readText() ?: fail("$path not found")

    private val ui = "ui-lib/src/main/java/co/electriccoin/zcash/ui"

    private fun isValuesFolder(dir: File?) = dir != null && dir.name.startsWith("values")

    @Test
    fun `the play publish task uses the play package`() {
        val publish = read("build-conventions-secant/src/main/kotlin/publish/secant.publish-conventions.gradle.kts")
        val runPublish = publish.substringAfter("private fun runPublish(").substringBefore("val apkFile")
        assertTrue(
            Regex("""project\.property\("ZCHAT_PLAY_PACKAGE_NAME"\)""").containsMatchIn(runPublish),
            "runPublish must upload under ZCHAT_PLAY_PACKAGE_NAME"
        )
        assertFalse("ZCASH_RELEASE_PACKAGE_NAME" in runPublish, "runPublish still uses the base package")
    }

    @Test
    fun `the inherited deploy workflow cannot publish`() {
        val deploy = read(".github/workflows/deploy.yml")
        val on = deploy.substringAfter("\non:").substringBefore("\nconcurrency:")
        assertFalse(Regex("""(?m)^\s+push:""").containsMatchIn(on), "deploy.yml still runs on push")
        val job = deploy.substringAfter("\n  build_and_deploy:").substringBefore("\n    steps:")
        assertTrue(Regex("""(?m)^\s+if:\s*false\s*$""").containsMatchIn(job), "build_and_deploy is not switched off")
    }

    @Test
    fun `the crash report opt in is gone`() {
        val gone =
            listOf(
                "$ui/screen/crashreporting",
                "$ui/screen/home/reporting/CrashReportOptInViewModel.kt",
                "$ui/screen/home/reporting/AndroidCrashReportOptIn.kt",
                "$ui/screen/home/reporting/CrashReportOptInView.kt",
                "$ui/screen/home/reporting/CrashReportOptInState.kt",
                "$ui/screen/home/reporting/CrashReportMessage.kt",
                "ui-lib/src/main/res/ui/crash_reporting_opt_in",
            ).filter { file(it).exists() }
        assertEquals(emptyList(), gone, "crash opt-in files left")
        assertFalse("CRASH_REPORTING_OPT_IN" in read("$ui/NavigationExt.kt"), "the opt-in route constant is left")
        assertFalse("CrashReport" in read("$ui/WalletNavGraph.kt"), "WalletNavGraph still routes to a crash opt-in")
        val home = read("$ui/common/usecase/GetHomeMessageUseCase.kt")
        assertFalse("crashReportingStorageProvider" in home, "the home message still checks crash reporting")
        assertFalse(
            "CrashReport" in read("$ui/common/repository/HomeMessageCacheRepository.kt"),
            "the crash-report home message is left"
        )
    }

    @Test
    fun `no text mentions crash report opt in or firebase`() {
        val key = Regex("""name="(?:crash_report_detail_|crash_reporting_opt_in_|home_message_crash_reporting_)""")
        val hits =
            file("ui-lib/src/main/res")
                .walkTopDown()
                .filter { it.isFile && it.name.endsWith(".xml") && isValuesFolder(it.parentFile) }
                .filter { key.containsMatchIn(it.readText()) || "Firebase" in it.readText() }
                .map { it.relativeTo(root).path }
                .toList()
        assertEquals(emptyList(), hits, "crash opt-in or Firebase texts left")
    }

    @Test
    fun `the updater derives its provider authority from the package name`() {
        val checker = read("$ui/screen/update/UpdateChecker.kt")
        val authority = checker.substringAfter("fun getFileProviderAuthority(").substringBefore("\n}\n")
        assertTrue("context.packageName" in authority, "the authority is not derived from context.packageName")
        assertFalse("xyz.zsend.zchat" in authority, "the authority still hard-codes the base package")
    }

    @Test
    fun `advanced settings keeps no unused version info`() {
        assertFalse(
            Regex("""\bversionInfo\b""").containsMatchIn(read("$ui/screen/advancedsettings/AdvancedSettingsVM.kt")),
            "AdvancedSettingsVM still has an unused versionInfo"
        )
    }
}
