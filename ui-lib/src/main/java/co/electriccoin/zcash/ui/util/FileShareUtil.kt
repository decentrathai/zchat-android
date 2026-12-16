package co.electriccoin.zcash.ui.util

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.FileProvider
import cash.z.ecc.android.sdk.model.ZcashNetwork
import co.electriccoin.zcash.ui.common.model.DistributionDimension
import co.electriccoin.zcash.ui.common.model.VersionInfo
import co.electriccoin.zcash.ui.screen.chat.model.ZchatShareExclusions
import java.io.File

object FileShareUtil {
    const val SHARE_OUTSIDE_THE_APP_FLAGS = Intent.FLAG_ACTIVITY_NEW_TASK

    const val SHARE_CONTENT_PERMISSION_FLAGS = Intent.FLAG_GRANT_READ_URI_PERMISSION

    const val ZASHI_INTERNAL_DATA_MIME_TYPE = "application/octet-stream" // NON-NLS
    const val ZASHI_QR_CODE_MIME_TYPE = "image/png" // NON-NLS

    // ZC-2203: the mainnet store release is the Google Play build, io.zchat (W-186)
    const val ZASHI_INTERNAL_DATA_AUTHORITY = "io.zchat.provider" // NON-NLS
    const val ZASHI_INTERNAL_DATA_AUTHORITY_DEBUG = "xyz.zsend.zchat.debug.provider" // NON-NLS

    const val ZASHI_INTERNAL_DATA_FOSS_AUTHORITY = "xyz.zsend.zchat.foss.provider" // NON-NLS
    const val ZASHI_INTERNAL_DATA_FOSS_AUTHORITY_DEBUG = "xyz.zsend.zchat.foss.debug.provider" // NON-NLS

    const val ZASHI_INTERNAL_DATA_AUTHORITY_TESTNET = "xyz.zsend.zchat.testnet.provider" // NON-NLS
    const val ZASHI_INTERNAL_DATA_AUTHORITY_TESTNET_DEBUG = "xyz.zsend.zchat.testnet.debug.provider" // NON-NLS

    const val ZASHI_INTERNAL_DATA_FOSS_AUTHORITY_TESTNET = "xyz.zsend.zchat.testnet.foss.provider" // NON-NLS

    // NON-NLS
    const val ZASHI_INTERNAL_DATA_FOSS_AUTHORITY_TESTNET_DEBUG = "xyz.zsend.zchat.testnet.foss.debug.provider"

    /**
     * Returns a new share internal app data intent with necessary permission granted exclusively to the data file.
     *
     * @param dataFilePath The private data file path we want to share
     *
     * @return Intent for launching an app for sharing
     */
    @Suppress("LongParameterList")
    internal fun newShareContentIntent(
        context: Context,
        dataFilePath: String,
        fileType: String,
        shareText: String? = null,
        sharePickerText: String,
        versionInfo: VersionInfo,
    ): Intent =
        newShareContentIntent(
            context = context,
            file = File(dataFilePath),
            shareText = shareText,
            sharePickerText = sharePickerText,
            versionInfo = versionInfo,
            fileType = fileType,
        )

    internal fun newShareContentIntent(
        context: Context,
        file: File,
        shareText: String? = null,
        sharePickerText: String,
        versionInfo: VersionInfo,
        fileType: String = ZASHI_INTERNAL_DATA_MIME_TYPE,
    ): Intent {
        val fileUri =
            FileProvider.getUriForFile(
                // context =
                context,
                // authority =
                getAuthorityByVersionInfo(versionInfo),
                // file =
                file
            )

        val dataIntent: Intent =
            Intent().apply {
                action = Intent.ACTION_SEND
                putExtra(Intent.EXTRA_STREAM, fileUri)
                if (shareText != null) {
                    putExtra(Intent.EXTRA_TEXT, shareText)
                }
                type = fileType
            }

        val shareDataIntent =
            Intent
                .createChooser(
                    dataIntent,
                    sharePickerText
                ).apply {
                    addFlags(
                        SHARE_CONTENT_PERMISSION_FLAGS or
                            SHARE_OUTSIDE_THE_APP_FLAGS
                    )
                    // ZC-2799: ZChat refuses its own files, so the chooser never offers ZChat (any build) as a target.
                    val excluded = ZchatShareExclusions.excluded(context.packageName, shareTargets(context, dataIntent))
                    putExtra(
                        Intent.EXTRA_EXCLUDE_COMPONENTS,
                        excluded.map { (pkg, cls) -> ComponentName(pkg, cls) }.toTypedArray()
                    )
                }

        return shareDataIntent
    }

    /** The (package, class) pairs that resolve [send]; ZchatShareExclusions picks ZChat's own among them. */
    private fun shareTargets(
        context: Context,
        send: Intent,
    ): List<Pair<String, String>> =
        runCatching {
            context.packageManager
                .queryIntentActivities(send, PackageManager.MATCH_DEFAULT_ONLY)
                .mapNotNull { info -> info.activityInfo?.let { it.packageName to it.name } }
        }.getOrDefault(emptyList())

    private fun getAuthorityByVersionInfo(versionInfo: VersionInfo) =
        if (versionInfo.network == ZcashNetwork.Testnet) {
            if (versionInfo.distribution == DistributionDimension.FOSS) {
                getFossTestnetAuthority(versionInfo)
            } else {
                getStoreTestnetAuthority(versionInfo)
            }
        } else {
            if (versionInfo.distribution == DistributionDimension.FOSS) {
                getFossMainnetAuthority(versionInfo)
            } else {
                getStoreMainnetAuthority(versionInfo)
            }
        }

    private fun getStoreMainnetAuthority(versionInfo: VersionInfo) =
        if (versionInfo.isDebuggable) {
            ZASHI_INTERNAL_DATA_AUTHORITY_DEBUG
        } else {
            ZASHI_INTERNAL_DATA_AUTHORITY
        }

    private fun getFossMainnetAuthority(versionInfo: VersionInfo) =
        if (versionInfo.isDebuggable) {
            ZASHI_INTERNAL_DATA_FOSS_AUTHORITY_DEBUG
        } else {
            ZASHI_INTERNAL_DATA_FOSS_AUTHORITY
        }

    private fun getStoreTestnetAuthority(versionInfo: VersionInfo) =
        if (versionInfo.isDebuggable) {
            ZASHI_INTERNAL_DATA_AUTHORITY_TESTNET_DEBUG
        } else {
            ZASHI_INTERNAL_DATA_AUTHORITY_TESTNET
        }

    private fun getFossTestnetAuthority(versionInfo: VersionInfo) =
        if (versionInfo.isDebuggable) {
            ZASHI_INTERNAL_DATA_FOSS_AUTHORITY_TESTNET_DEBUG
        } else {
            ZASHI_INTERNAL_DATA_FOSS_AUTHORITY_TESTNET
        }
}
