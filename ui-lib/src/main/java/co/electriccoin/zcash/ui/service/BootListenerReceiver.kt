package co.electriccoin.zcash.ui.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import co.electriccoin.zcash.preference.StandardPreferenceProvider
import co.electriccoin.zcash.ui.preference.StandardPreferenceKeys
import co.electriccoin.zcash.ui.screen.chat.datasource.storeFileIsThere
import co.electriccoin.zcash.ui.screen.chat.util.DestroyWipe
import co.electriccoin.zcash.ui.screen.chat.util.ResetWipe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/** ZC-2049: whether the message and call listener starts after a phone reboot. */
object BootListenerStart {
    fun shouldStart(
        backgroundSyncEnabled: Boolean,
        walletExists: Boolean,
    ): Boolean = backgroundSyncEnabled && walletExists
}

/**
 * ZC-2049: starts the listener (SyncForegroundService, which holds the relay inbox) after a reboot, so messages and
 * incoming calls are not missed until the user opens ZChat. BOOT_COMPLETED arrives after the first unlock. It starts
 * only with a wallet and with background sync on; the service promotes with its base type, which Android allows from
 * this broadcast.
 *
 * ZC-2100 (Fable review F1, F4): nothing happens while a cut-off Destroy All or a Reset holds background sync (either
 * can leave files behind). Right after a boot the phone's security system can fail or hang, so "a wallet exists" is
 * the phrase store's file on disk, read without opening it; the service opens the wallet itself once it runs.
 */
class BootListenerReceiver :
    BroadcastReceiver(),
    KoinComponent {
    private val standardPreferenceProvider: StandardPreferenceProvider by inject()

    @Suppress("TooGenericExceptionCaught")
    override fun onReceive(
        context: Context,
        intent: Intent?,
    ) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        if (DestroyWipe.backgroundSyncHeld || ResetWipe.resetRunning) return
        val appContext = context.applicationContext
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val walletExists = storeFileIsThere(appContext, PHRASE_STORE_NAME)
                val backgroundSyncEnabled =
                    StandardPreferenceKeys.IS_BACKGROUND_SYNC_ENABLED.getValue(standardPreferenceProvider())
                if (BootListenerStart.shouldStart(backgroundSyncEnabled, walletExists)) {
                    SyncForegroundService.start(appContext)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Listener not started after boot: ${e.javaClass.simpleName}")
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        const val TAG = "BootListenerReceiver"

        /** The phrase store's shared-preferences name (DestroyWipe.PHRASE_STORE_FILE without ".xml"). */
        const val PHRASE_STORE_NAME = "co.electriccoin.zcash.encrypted"
    }
}
