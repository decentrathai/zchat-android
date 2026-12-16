package co.electriccoin.zcash.ui.screen.update

import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import co.electriccoin.zcash.ui.screen.chat.view.SourceScan
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ZC-2196 (W-167.2 "Off for store installs", W-183.1 F-Droid). A store client that installs through the system
 * package installer (the legacy installer modes of Droid-ify, Neo Store and Aurora, older F-Droid clients) leaves
 * the system installer as the installer of record (`installingPackageName` = com.google.android.packageinstaller),
 * while `InstallSourceInfo.initiatingPackageName` (API 30+) names the store. UpdateInstallSource read only the
 * installer of record, so such a store install kept the built-in updater: version checks, prompts and downloads.
 *
 * Wanted: `UpdateInstallSource.isSelfUpdateAllowed(installing: String?, initiating: String?)`, false when either
 * names a store client, and the phone's reading passes initiatingPackageName on API 30+.
 *
 * Reached by reflection, so this RED compiles before the two-argument seam exists.
 */
class UpdaterOffWhenAStoreHandsTheApkToTheSystemInstallerTest {
    private fun allowed(
        installing: String?,
        initiating: String?,
    ): Boolean {
        val cls = Class.forName("co.electriccoin.zcash.ui.screen.update.UpdateInstallSource")
        val instance = cls.getField("INSTANCE").get(null)
        val m =
            try {
                cls.getMethod("isSelfUpdateAllowed", String::class.java, String::class.java)
            } catch (e: NoSuchMethodException) {
                fail("ZC-2196: no isSelfUpdateAllowed(installing, initiating): the initiating store is never read: $e")
            }
        return m.invoke(instance, installing, initiating) as Boolean
    }

    @Test
    fun a_store_that_starts_the_system_installer_turns_the_updater_off() {
        for (store in listOf("org.fdroid.fdroid", "com.looker.droidify", "com.machiav3lli.fdroid", "com.aurora.store")) {
            for (system in SYSTEM_INSTALLERS) {
                assertEquals(
                    false,
                    allowed(system, store),
                    "$store started the install through $system: the store updates ZChat, the updater must stay off",
                )
            }
        }
    }

    @Test
    fun a_store_as_installer_of_record_still_turns_it_off() {
        assertEquals(false, allowed("org.fdroid.fdroid", "org.fdroid.fdroid"))
        assertEquals(false, allowed("org.fdroid.fdroid", null))
    }

    @Test
    fun github_website_obtainium_and_adb_installs_keep_the_updater() {
        val keep =
            listOf(
                null to null, // unknown
                "com.android.shell" to "com.android.shell", // adb
                "com.google.android.packageinstaller" to "com.android.chrome", // APK from GitHub/website in a browser
                "com.google.android.packageinstaller" to "com.google.android.documentsui", // from a file manager
                "dev.imranr.obtainium" to "dev.imranr.obtainium", // Obtainium tracks GitHub releases
                "xyz.zsend.zchat.foss" to "xyz.zsend.zchat.foss", // our own updater installing the next release
            )
        for ((installing, initiating) in keep) {
            assertEquals(true, allowed(installing, initiating), "installed by $installing, started by $initiating")
        }
    }

    @Test
    fun the_phone_reading_passes_the_initiating_package_on_api_30_and_later() {
        val seam = SourceScan.stripComments(ChatResourceText.source("$UPDATE_DIR/UpdateInstallSource.kt"))
        assertTrue(
            "initiatingPackageName" in seam,
            "UpdateInstallSource never reads InstallSourceInfo.initiatingPackageName",
        )
    }

    private companion object {
        const val UPDATE_DIR = "ui-lib/src/main/java/co/electriccoin/zcash/ui/screen/update"
        val SYSTEM_INSTALLERS = listOf("com.google.android.packageinstaller", "com.android.packageinstaller")
    }
}
