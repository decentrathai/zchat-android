package co.electriccoin.zcash.ui.screen.update

import android.content.Context
import android.os.Build
import android.util.Log
import co.electriccoin.zcash.ui.BuildConfig

/** ZC-2104: what an update entry (bar button, About, chat-list menu) offers on this install. */
enum class UpdateEntry {
    /** The built-in updater: a FOSS build installed from GitHub, the website, Obtainium or adb. */
    SELF_UPDATE,

    /** A store installed this FOSS build: the entry says to update in that store. */
    FROM_STORE,

    /** A store flavor: no update entry at all. */
    NONE,
}

/**
 * W-167.2 "Off for store installs": one APK; when a store client installed ZChat, that store delivers the updates and
 * the built-in updater stays off (no version check, no prompt, no download). GitHub, website, Obtainium and adb
 * installs keep the built-in updater.
 */
object UpdateInstallSource {
    private const val TAG = "UpdateInstallSource"

    /** Installer package names of store clients (checked 17 Nov 2026). */
    private val STORE_INSTALLERS =
        setOf(
            "org.fdroid.fdroid", // F-Droid
            "org.fdroid.fdroid.privileged", // F-Droid Privileged Extension
            "org.fdroid.basic", // F-Droid Basic
            "com.looker.droidify", // Droid-ify
            "com.machiav3lli.fdroid", // Neo Store
            "in.sunilpaulmathew.izzyondroid", // IzzyOnDroid client
            "com.aurora.store", // Aurora Store
            "dev.zapstore.app", // Zapstore
            "com.uptodown", // Uptodown
            "com.apkpure.aegon", // APKPure
            "cm.aptoide.pt", // Aptoide
            "com.android.vending", // Google Play
            "com.amazon.venezia", // Amazon Appstore
            "com.huawei.appmarket", // Huawei AppGallery
            "com.sec.android.app.samsungapps", // Samsung Galaxy Store
            "com.xiaomi.market", // Xiaomi app store (China ROMs)
            "com.xiaomi.mipicks", // Xiaomi GetApps (global ROMs)
            "com.heytap.market", // OPPO / realme App Market
            "com.oppo.market", // OPPO App Market (older ColorOS)
            "com.bbk.appstore", // vivo App Store (China)
            "com.vivo.appstore", // vivo V-Appstore (global)
            "com.hihonor.appmarket", // HONOR App Market
        )

    /** False when [installerPackageName] is a store client; true otherwise (unknown, adb, a browser, Obtainium). */
    fun isSelfUpdateAllowed(installerPackageName: String?): Boolean = installerPackageName !in STORE_INSTALLERS

    /**
     * ZC-2196: false when either the installer of record ([installing]) or the app that started the install
     * ([initiating], API 30+) is a store client. A store that hands the APK to the system package installer leaves the
     * system installer as the installer of record and shows only as the initiating package.
     */
    fun isSelfUpdateAllowed(
        installing: String?,
        initiating: String?,
    ): Boolean = isSelfUpdateAllowed(installing) && isSelfUpdateAllowed(initiating)

    fun updateEntry(
        selfUpdateEnabled: Boolean,
        selfUpdateAllowed: Boolean,
    ): UpdateEntry =
        when {
            !selfUpdateEnabled -> UpdateEntry.NONE
            selfUpdateAllowed -> UpdateEntry.SELF_UPDATE
            else -> UpdateEntry.FROM_STORE
        }

    /** [updateEntry] for this build as installed on the phone. */
    fun updateEntry(context: Context): UpdateEntry =
        updateEntry(BuildConfig.IS_SELF_UPDATE_ENABLED, BuildConfig.IS_SELF_UPDATE_ENABLED && isSelfUpdateAllowed(context))

    /** [isSelfUpdateAllowed] for this app as installed on the phone. */
    fun isSelfUpdateAllowed(context: Context): Boolean {
        val (installing, initiating) = installerOf(context)
        return isSelfUpdateAllowed(installing, initiating)
    }

    /** The installer of record and, on API 30+, the app that started the install (ZC-2196). */
    @Suppress("TooGenericExceptionCaught")
    private fun installerOf(context: Context): Pair<String?, String?> =
        try {
            val packageManager = context.packageManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val info = packageManager.getInstallSourceInfo(context.packageName)
                info.installingPackageName to info.initiatingPackageName
            } else {
                @Suppress("DEPRECATION")
                packageManager.getInstallerPackageName(context.packageName) to null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Installer not readable: ${e.javaClass.simpleName}")
            null to null
        }
}
