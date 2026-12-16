package co.electriccoin.zcash.ui.screen.update

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import co.electriccoin.zcash.ui.MainActivity
import co.electriccoin.zcash.ui.R
import co.electriccoin.zcash.ui.common.model.VersionInfo

/**
 * ZC-2025: a required update reaches a user who does not open ZChat. "Required" means an update is published AND
 * the Zcash network refuses this build (the network upgrade guard); the server sends no extra signal (W-159). One
 * notification per published version, on its own channel; its action opens the app and the update dialog.
 *
 * The network guard remembers a refusal only inside a live process, so RequiredUpdateWorker.watchNetworkRefusals keeps
 * it with [rememberRefusal], with the build it was seen for and the time, in this check's own preferences file
 * [STAMP_PREFS_NAME]; a worker in a fresh process reads it back with [wasRefused]. ZC-2143: the refusal ends
 * ([forgetRefusal]) once this build syncs without a mismatch, and [cancelIfNoRefusal] takes a stale notice back.
 */
object RequiredUpdateNotification {
    const val CHANNEL_ID = "zchat_required_update"
    const val EXTRA_OPEN_UPDATE = "co.electriccoin.zcash.OPEN_REQUIRED_UPDATE"
    const val STAMP_PREFS_NAME = "zchat_required_update_stamp"

    private const val NOTIFICATION_ID = 0x2025
    private const val KEY_LAST_NOTIFIED_VERSION = "last_notified_version_code"
    private const val KEY_REFUSED_BUILD = "refused_build_version_code"
    private const val KEY_REFUSED_AT = "refused_at_millis"

    /** Required: a newer version is published and the network refuses this build. */
    fun isRequired(
        updateAvailable: Boolean,
        refusedByNetwork: Boolean,
    ): Boolean = updateAvailable && refusedByNetwork

    /** Once per version: only a required update newer than the last one notified (0 = never notified). */
    fun shouldNotify(
        requiredUpdateAvailable: Boolean,
        remoteVersionCode: Int,
        lastNotifiedVersionCode: Int,
    ): Boolean = requiredUpdateAvailable && remoteVersionCode > lastNotifiedVersionCode

    /** Keeps "the network refused this build" for a fresh process, with the build and the time it was seen. */
    fun rememberRefusal(
        prefs: SharedPreferences,
        installedVersionCode: Long,
        nowMillis: Long,
    ) {
        prefs
            .edit()
            .putLong(KEY_REFUSED_BUILD, installedVersionCode)
            .putLong(KEY_REFUSED_AT, nowMillis)
            .apply()
    }

    fun rememberRefusal(
        context: Context,
        installedVersionCode: Long,
    ) = rememberRefusal(stamp(context), installedVersionCode, System.currentTimeMillis())

    /** True while a refusal is kept for this very build (an updated build starts with none). */
    fun wasRefused(
        prefs: SharedPreferences,
        installedVersionCode: Long,
    ): Boolean = prefs.getLong(KEY_REFUSED_AT, 0L) > 0L && prefs.getLong(KEY_REFUSED_BUILD, 0L) == installedVersionCode

    /** ZC-2143: this build got past setup without a mismatch, so the network accepts it again; its refusal ends. */
    fun forgetRefusal(
        prefs: SharedPreferences,
        installedVersionCode: Long,
    ) {
        if (prefs.getLong(KEY_REFUSED_BUILD, 0L) != installedVersionCode) return
        prefs
            .edit()
            .remove(KEY_REFUSED_BUILD)
            .remove(KEY_REFUSED_AT)
            .apply()
    }

    fun forgetRefusal(
        context: Context,
        installedVersionCode: Long,
    ) = forgetRefusal(stamp(context), installedVersionCode)

    /**
     * The worker's first step: a store install never checks and writes nothing; a refusal seen now is kept and
     * checked; otherwise only a refusal kept for this build leads to a version request.
     */
    fun needsVersionCheck(
        prefs: SharedPreferences,
        selfUpdateAllowed: Boolean,
        refusedNow: Boolean,
        installedVersionCode: Long,
        nowMillis: Long,
    ): Boolean {
        if (!selfUpdateAllowed) return false
        if (refusedNow) {
            rememberRefusal(prefs, installedVersionCode, nowMillis)
            return true
        }
        return wasRefused(prefs, installedVersionCode)
    }

    /**
     * Posts through [post] only when a refusal holds for this build, an update is available and it is newer than the
     * last one notified; the last-notified stamp is written only when [post] answered true. Returns whether it posted.
     */
    fun notifyIfRequired(
        prefs: SharedPreferences,
        installedVersionCode: Long,
        updateAvailable: Boolean,
        remoteVersionCode: Int,
        remoteVersionName: String,
        post: (Int, String) -> Boolean,
    ): Boolean {
        val required = isRequired(updateAvailable, wasRefused(prefs, installedVersionCode))
        if (!shouldNotify(required, remoteVersionCode, lastNotifiedVersionCode(prefs))) return false
        if (!post(remoteVersionCode, remoteVersionName)) return false
        prefs.edit().putInt(KEY_LAST_NOTIFIED_VERSION, remoteVersionCode).apply()
        return true
    }

    fun lastNotifiedVersionCode(prefs: SharedPreferences): Int = prefs.getInt(KEY_LAST_NOTIFIED_VERSION, 0)

    /** A posted notice is taken back at app start when no refusal holds for this build or the install is a store's. */
    fun shouldCancelAtStart(
        prefs: SharedPreferences,
        selfUpdateAllowed: Boolean,
        installedVersionCode: Long,
    ): Boolean = !selfUpdateAllowed || !wasRefused(prefs, installedVersionCode)

    fun cancelIfNoRefusal(context: Context) {
        val installedVersionCode = VersionInfo.new(context).versionCode
        if (shouldCancelAtStart(stamp(context), UpdateInstallSource.isSelfUpdateAllowed(context), installedVersionCode)) {
            NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
        }
    }

    /** Posts the notification for [versionName]; returns false when Android does not let ZChat post it. */
    @SuppressLint("MissingPermission")
    fun post(
        context: Context,
        versionName: String,
    ): Boolean {
        if (!canPost(context)) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel =
                NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.update_notification_channel_name),
                    NotificationManager.IMPORTANCE_DEFAULT
                )
            context.getSystemService(NotificationManager::class.java)?.createNotificationChannels(listOf(channel))
        }
        val open =
            PendingIntent.getActivity(
                context,
                NOTIFICATION_ID,
                Intent(context, MainActivity::class.java).apply {
                    putExtra(EXTRA_OPEN_UPDATE, true)
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        val text = context.getString(R.string.update_notification_text, versionName)
        val notification =
            NotificationCompat
                .Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_zec_round_stroke)
                .setContentTitle(context.getString(R.string.update_notification_title))
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(open)
                .addAction(0, context.getString(R.string.update_notification_action), open)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .build()
        NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        return true
    }

    private fun canPost(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    /** This check's own preferences file (not the kept zchat_update_check; Destroy and Reset delete it). */
    fun stamp(context: Context): SharedPreferences =
        context.getSharedPreferences(STAMP_PREFS_NAME, Context.MODE_PRIVATE)
}
