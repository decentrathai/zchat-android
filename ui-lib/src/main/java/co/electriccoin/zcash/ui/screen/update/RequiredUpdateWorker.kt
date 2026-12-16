package co.electriccoin.zcash.ui.screen.update

import android.content.Context
import androidx.annotation.Keep
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import cash.z.ecc.android.sdk.Synchronizer
import co.electriccoin.zcash.ui.BuildConfig
import co.electriccoin.zcash.ui.common.model.NetworkUpgradeGuard
import co.electriccoin.zcash.ui.common.model.VersionInfo
import co.electriccoin.zcash.ui.screen.whatsnew.upgrade.PostUpgradeRules
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ZC-2025: the background check for a REQUIRED update, FOSS builds only like the update overlay, and never for a
 * store install (W-167.2). It sends the overlay's bare version request and nothing else (W-159), and only when the
 * network has refused this build; otherwise it sends nothing at all.
 */
@Keep
class RequiredUpdateWorker(
    context: Context,
    workerParameters: WorkerParameters
) : CoroutineWorker(context, workerParameters) {
    override suspend fun doWork(): Result {
        if (!BuildConfig.IS_SELF_UPDATE_ENABLED) return Result.success()
        val context = applicationContext
        val selfUpdateAllowed = UpdateInstallSource.isSelfUpdateAllowed(context)
        val installed = VersionInfo.new(context)
        if (selfUpdateAllowed) watchNetworkRefusals(context, installed.versionCode)
        val prefs = RequiredUpdateNotification.stamp(context)
        val refusedNow = NetworkUpgradeGuard.state.value != null
        val check =
            RequiredUpdateNotification.needsVersionCheck(
                prefs,
                selfUpdateAllowed,
                refusedNow,
                installed.versionCode,
                System.currentTimeMillis()
            )
        if (!check) return Result.success()

        val remote = fetchLatestVersion() ?: return Result.success()
        val updateAvailable =
            isUpdateAvailable(
                installedVersionName = installed.versionName,
                installedVersionCode = installed.versionCode,
                publishedVersionName = remote.versionName,
                publishedVersionCode = remote.versionCode
            )
        // needsVersionCheck answered true, so a refusal holds for this build.
        if (!RequiredUpdateNotification.isRequired(updateAvailable, refusedByNetwork = true)) return Result.success()
        RequiredUpdateNotification.notifyIfRequired(
            prefs,
            installed.versionCode,
            updateAvailable,
            remote.versionCode,
            remote.versionName
        ) { _, versionName -> RequiredUpdateNotification.post(context, versionName) }
        return Result.success()
    }

    companion object {
        const val UNIQUE_NAME = "zchat_required_update_check"
        private const val PERIOD_HOURS = 12L

        private val watching = AtomicBoolean(false)
        private val sawSyncing = AtomicBoolean(false)
        private val accepted = AtomicBoolean(false)
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /** Keeps every refusal this process's NetworkUpgradeGuard sees, for [installedVersionCode]. Once per process. */
        fun watchNetworkRefusals(
            context: Context,
            installedVersionCode: Long,
        ) {
            if (!watching.compareAndSet(false, true)) return
            val appContext = context.applicationContext
            scope.launch {
                NetworkUpgradeGuard.state.filterNotNull().collect {
                    RequiredUpdateNotification.rememberRefusal(appContext, installedVersionCode)
                }
            }
        }

        /**
         * ZC-2143: a wallet snapshot of the running app. Once this build's sync passes through SYNCING to fully scanned
         * while the guard holds no refusal, the network accepts this build: its kept refusal ends and a posted notice
         * is taken back. Once per process.
         */
        fun onWalletSnapshot(
            context: Context,
            status: Synchronizer.Status,
            progressFraction: Float,
        ) {
            if (status == Synchronizer.Status.SYNCING) sawSyncing.set(true)
            if (!PostUpgradeRules.isFullyScanned(status, progressFraction, sawSyncing.get())) return
            if (NetworkUpgradeGuard.state.value != null) return
            if (!accepted.compareAndSet(false, true)) return
            val appContext = context.applicationContext
            RequiredUpdateNotification.forgetRefusal(appContext, VersionInfo.new(appContext).versionCode)
            RequiredUpdateNotification.cancelIfNoRefusal(appContext)
        }

        /** Called at every app start: Destroy All and Reset cancel all work, and KEEP leaves a scheduled job alone. */
        fun schedule(context: Context) {
            if (!BuildConfig.IS_SELF_UPDATE_ENABLED || !UpdateInstallSource.isSelfUpdateAllowed(context)) return
            val request =
                PeriodicWorkRequestBuilder<RequiredUpdateWorker>(PERIOD_HOURS, TimeUnit.HOURS)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .build()
            WorkManager
                .getInstance(context)
                .enqueueUniquePeriodicWork(UNIQUE_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
