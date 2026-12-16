package co.electriccoin.zcash.ui.screen.update

import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import co.electriccoin.zcash.ui.screen.chat.view.SourceScan
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Owner W-167.2 (17 Nov 2026), verbatim: "Off for store installs". Reading: one APK; when a store (F-Droid,
 * IzzyOnDroid, others) installed ZChat, the built-in updater stays off; GitHub, website, Obtainium and adb installs
 * keep today's updater.
 *
 * Wanted: a pure seam `UpdateInstallSource.isSelfUpdateAllowed(installerPackageName: String?): Boolean` (the
 * installer comes from PackageManager.getInstallSourceInfo, or getInstallerPackageName before API 30), false for a
 * store installer, true otherwise; and UpdateCheckOverlay consults it before any version fetch or APK download, so
 * a store install never checks, prompts or downloads.
 *
 * The seam is reached by reflection, so this RED compiles before the seam exists and fails for the reason above.
 */
class UpdaterOffForStoreInstallsTest {
    private fun allowed(installer: String?): Boolean {
        val cls =
            try {
                Class.forName("co.electriccoin.zcash.ui.screen.update.UpdateInstallSource")
            } catch (e: ClassNotFoundException) {
                fail("W-167.2: no UpdateInstallSource seam (installer package name -> updater allowed): $e")
            }
        val instance = cls.getField("INSTANCE").get(null)
        val m = cls.getMethod("isSelfUpdateAllowed", String::class.java)
        return m.invoke(instance, installer) as Boolean
    }

    @Test
    fun a_store_install_turns_the_updater_off() {
        for (store in STORES) {
            assertEquals(false, allowed(store), "installed by the store $store: the built-in updater must stay off")
        }
    }

    @Test
    fun github_website_obtainium_and_adb_installs_keep_the_updater() {
        for (installer in NOT_STORES) {
            assertEquals(true, allowed(installer), "installed by $installer: the built-in updater must stay on")
        }
    }

    @Test
    fun the_overlay_asks_the_seam_before_any_network_call() {
        val src =
            SourceScan.stripComments(
                ChatResourceText.source("$UPDATE_DIR/UpdateChecker.kt")
            )
        val start = src.indexOf("fun UpdateCheckOverlay(")
        assertTrue(start >= 0, "UpdateCheckOverlay not found")
        val body = src.substring(start)
        val gate = body.indexOf("isSelfUpdateAllowed(")
        assertTrue(gate >= 0, "UpdateCheckOverlay never asks UpdateInstallSource.isSelfUpdateAllowed")
        for (call in listOf("fetchLatestVersion(", "fetchVersionDocument(", "downloadApk(")) {
            val at = body.indexOf(call)
            if (at >= 0) assertTrue(gate < at, "UpdateCheckOverlay calls $call before it asks isSelfUpdateAllowed")
        }
        val seam = SourceScan.stripComments(ChatResourceText.source("$UPDATE_DIR/UpdateInstallSource.kt"))
        assertTrue(
            "getInstallSourceInfo" in seam && "getInstallerPackageName" in seam,
            "the installer is not read with getInstallSourceInfo (API 30+) and getInstallerPackageName (older)"
        )
    }

    private companion object {
        const val UPDATE_DIR = "ui-lib/src/main/java/co/electriccoin/zcash/ui/screen/update"
        val STORES =
            listOf(
                "org.fdroid.fdroid", // F-Droid
                "org.fdroid.basic", // F-Droid Basic
                "com.looker.droidify", // Droid-ify
                "com.machiav3lli.fdroid", // Neo Store
                "in.sunilpaulmathew.izzyondroid", // IzzyOnDroid client
                "com.aurora.store", // Aurora Store
                "com.android.vending", // Google Play
                "com.huawei.appmarket", // Huawei AppGallery
                "com.sec.android.app.samsungapps", // Samsung Galaxy Store
                "com.xiaomi.market", // Xiaomi GetApps
                "com.heytap.market", // OPPO / realme App Market
                "com.bbk.appstore", // vivo App Store
                "com.hihonor.appmarket", // HONOR App Market
            )
        val NOT_STORES =
            listOf(
                null, // adb install on older Android, or unknown
                "com.android.shell", // adb install on newer Android
                "com.android.packageinstaller", // APK opened from a browser or file manager (GitHub, website)
                "com.google.android.packageinstaller",
                "dev.imranr.obtainium", // Obtainium tracks GitHub releases: not a store
                "dev.imranr.obtainium.fdroid", // Obtainium's F-Droid build is still Obtainium
                "xyz.zsend.zchat.foss", // our own in-app updater installing the next release
            )
    }
}
