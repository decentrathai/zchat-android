package co.electriccoin.zcash.ui.service

import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import java.io.File
import java.lang.reflect.InvocationTargetException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ZC-2049 (medium; Fable critique of the Play plan, 17 Nov 2026): after a phone reboot the message and call listener
 * (SyncForegroundService, which holds the relay inbox) stays off until the user opens ZChat. No manifest declares
 * RECEIVE_BOOT_COMPLETED or a BOOT_COMPLETED receiver, so messages and incoming calls are missed after every reboot.
 *
 * Wanted:
 *  - a source manifest (merged into the APK) declares android.permission.RECEIVE_BOOT_COMPLETED and a receiver with an
 *    intent filter for android.intent.action.BOOT_COMPLETED whose android:name resolves to a real BroadcastReceiver
 *    (relative names resolve against ui-lib's namespace co.electriccoin.zcash.ui);
 *  - no LOCKED_BOOT_COMPLETED: no component is directBootAware and the listener needs the wallet's credential-protected
 *    storage, which is readable only after the first unlock (BOOT_COMPLETED is sent then);
 *  - the decision `object BootListenerStart { fun shouldStart(backgroundSyncEnabled: Boolean, walletExists: Boolean):
 *    Boolean }` starts only with a wallet and with background sync (StandardPreferenceKeys.IS_BACKGROUND_SYNC_ENABLED)
 *    on; the receiver reads that setting, asks the decision and only then calls SyncForegroundService.start;
 *  - the start promotes with SyncServiceTypes.base only (remoteMessaging from API 34): an app targeting 35 may not
 *    start a dataSync, microphone or camera foreground service from BOOT_COMPLETED on Android 15+; the call types
 *    are added by applyCallForegroundType when a call starts, never by the boot path.
 *
 * At RED there is no boot permission, no boot receiver and no BootListenerStart.
 *
 * Fable review, 17 Nov 2026: F4, right after a boot the Keystore can fail or hang (StartupStorageCheck), so the
 * receiver decides on a file check only (storeFileIsThere for "co.electriccoin.zcash.encrypted"), never asks
 * getPersistableWallet or opens the encrypted store, and always finishes the PendingResult from goAsync in a finally;
 * F6, the receiver stays android:exported="false" and any other action does nothing. F1 (the wipe hold) is pinned in
 * StartPassHoldsBackgroundSyncTest.
 */
class Zc2049ListenerStartsAfterRebootTest {
    private val dataSync = 1 // ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
    private val camera = 64 // ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
    private val microphone = 128 // ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
    private val remoteMessaging = 512 // ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING (API 34)

    private fun manifests(): String = MANIFESTS.joinToString("\n") { ChatResourceText.source(it) }

    /** The `<receiver …>…</receiver>` blocks of every source manifest that listen for [action]. */
    private fun receiversFor(action: String): List<String> =
        Regex("""<receiver\b.*?(?:/>|</receiver>)""", RegexOption.DOT_MATCHES_ALL)
            .findAll(manifests())
            .map { it.value }
            .filter { "<action android:name=\"$action\"" in it }
            .toList()

    private fun className(receiverBlock: String): String {
        val name =
            Regex("""android:name="([^"]+)"""").find(receiverBlock)?.groupValues?.get(1)
                ?: fail("ZC-2049: the boot receiver has no android:name")
        return if (name.startsWith(".")) UI_NAMESPACE + name else name
    }

    private fun shouldStart(
        backgroundSyncEnabled: Boolean,
        walletExists: Boolean,
    ): Boolean {
        val k =
            runCatching { Class.forName(DECISION) }
                .getOrElse { fail("ZC-2049: no $DECISION (the boot start decision)") }
        val m =
            runCatching {
                k.getMethod("shouldStart", Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
            }.getOrElse { fail("ZC-2049: $DECISION has no shouldStart(Boolean, Boolean)") }
        return try {
            m.invoke(k.getField("INSTANCE").get(null), backgroundSyncEnabled, walletExists) as Boolean
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    @Test
    fun `the manifest asks for the boot broadcast`() {
        assertTrue(
            "<uses-permission android:name=\"android.permission.RECEIVE_BOOT_COMPLETED\" />" in manifests(),
            "ZC-2049: no RECEIVE_BOOT_COMPLETED permission: the listener stays off after a reboot",
        )
    }

    @Test
    fun `a declared receiver listens for BOOT_COMPLETED and resolves to a real receiver class`() {
        val boot = receiversFor("android.intent.action.BOOT_COMPLETED")
        assertEquals(1, boot.size, "ZC-2049: wanted exactly one receiver for BOOT_COMPLETED, found ${boot.size}")
        val name = className(boot.single())
        val k =
            runCatching { Class.forName(name, false, javaClass.classLoader) }
                .getOrElse { fail("ZC-2049: the boot receiver $name does not exist (check the namespace)") }
        assertTrue(
            android.content.BroadcastReceiver::class.java.isAssignableFrom(k),
            "ZC-2049: $name is not a BroadcastReceiver",
        )
    }

    @Test
    fun `no locked-boot start, the listener needs the unlocked wallet storage`() {
        val text = manifests()
        assertTrue(
            "LOCKED_BOOT_COMPLETED" !in text,
            "ZC-2049: LOCKED_BOOT_COMPLETED arrives before the first unlock; the wallet storage is not readable then",
        )
        assertTrue("directBootAware=\"true\"" !in text, "no component is direct-boot aware")
    }

    @Test
    fun `the boot start needs a wallet and background sync on`() {
        assertTrue(shouldStart(backgroundSyncEnabled = true, walletExists = true), "ZC-2049: wallet + sync on: start")
        assertEquals(
            false,
            shouldStart(backgroundSyncEnabled = false, walletExists = true),
            "ZC-2049: the user turned background sync off: no start at boot",
        )
        assertEquals(false, shouldStart(backgroundSyncEnabled = true, walletExists = false), "no wallet: no start")
        assertEquals(false, shouldStart(backgroundSyncEnabled = false, walletExists = false), "neither: no start")
    }

    @Test
    fun `the receiver asks the decision with the background sync setting before it starts the service`() {
        val boot = receiversFor("android.intent.action.BOOT_COMPLETED")
        if (boot.isEmpty()) fail("ZC-2049: no BOOT_COMPLETED receiver in any source manifest")
        val name = className(boot.single())
        val file =
            File(ChatResourceText.repoRoot, "ui-lib/src/main/java/" + name.replace('.', '/') + ".kt")
        assertTrue(file.isFile, "ZC-2049: no source file for the boot receiver $name")
        val src = file.readText()
        assertTrue("BootListenerStart.shouldStart(" in src, "ZC-2049: the receiver must ask BootListenerStart")
        assertTrue(
            "IS_BACKGROUND_SYNC_ENABLED" in src,
            "ZC-2049: the receiver must read the user's background sync setting",
        )
        val decide = src.indexOf("BootListenerStart.shouldStart(")
        val start = src.indexOf("SyncForegroundService.start(")
        assertTrue(start > decide, "ZC-2049: SyncForegroundService.start comes after the decision")
        assertTrue(
            "forCall(" !in src && "applyCallForegroundType" !in src && "FOREGROUND_SERVICE_TYPE_" !in src,
            "ZC-2049: the boot path never sets a call or data-sync type itself",
        )
    }

    @Test
    fun `the start type is allowed from BOOT_COMPLETED on Android 15 and later`() {
        listOf(34, 35, 36).forEach { sdk ->
            val type = SyncServiceTypes.base(sdk)
            assertEquals(remoteMessaging, type, "API $sdk: the boot-time type is remoteMessaging")
            assertEquals(0, type and (dataSync or microphone or camera), "API $sdk: no dataSync, mic or camera at boot")
        }
        val service = ChatResourceText.source(SERVICE)
        val promote = service.substringAfter("private fun promoteToForeground(").substringBefore("private fun ")
        assertTrue(
            "SyncServiceTypes.base(Build.VERSION.SDK_INT)" in promote && "forCall(" !in promote,
            "the start promotion uses the base type only; call types come with a call",
        )
    }

    // ---------------------------------------------------------------- Fable review 17 Nov 2026: F4 and F6

    private fun receiverCode(): String =
        co.electriccoin.zcash.ui.screen.chat.view.SourceScan
            .stripComments(ChatResourceText.source(RECEIVER))

    @Test
    fun `F4 - the receiver decides on a file check only, never on the Keystore or the encrypted store`() {
        val code = receiverCode()
        val onReceive = code.substringAfter("override fun onReceive(", "")
        assertTrue(onReceive.isNotEmpty(), "fixture: BootListenerReceiver.onReceive")
        // Right after a boot the Keystore can fail or hang (StartupStorageCheck): opening the wallet there can throw
        // (no start) or hang the broadcast until Android kills the process.
        listOf(
            "getPersistableWallet",
            "PersistableWalletProvider",
            "EncryptedSharedPreferences",
            "EncryptedStoreOpener",
            "LazyEncryptedStore",
            "MasterKey",
            "KeyStore",
        ).forEach { name ->
            assertTrue(name !in code, "ZC-2049 F4: the boot receiver must not use $name (Keystore after boot)")
        }
        assertTrue(
            "storeFileIsThere(" in onReceive && "\"co.electriccoin.zcash.encrypted\"" in code,
            "ZC-2049 F4: the receiver decides with storeFileIsThere(context, \"co.electriccoin.zcash.encrypted\")",
        )
        assertTrue(
            onReceive.indexOf("storeFileIsThere(") < onReceive.indexOf("BootListenerStart.shouldStart("),
            "ZC-2049 F4: the file check feeds the decision",
        )
    }

    @Test
    fun `F4 - the PendingResult from goAsync is always finished`() {
        val onReceive = receiverCode().substringAfter("override fun onReceive(", "")
        val pending =
            Regex("""val (\w+) = goAsync\(\)""").find(onReceive)?.groupValues?.get(1)
                ?: fail("ZC-2049 F4: the receiver takes a PendingResult with goAsync()")
        val afterAsync = onReceive.substringAfter("goAsync()")
        assertTrue(
            Regex("""\.launch\s*\{\s*try\s*\{""").containsMatchIn(afterAsync),
            "ZC-2049 F4: all the work after goAsync runs inside one try",
        )
        assertTrue(
            Regex("""finally\s*\{\s*$pending\.finish\(\)\s*\}""").containsMatchIn(afterAsync),
            "ZC-2049 F4: $pending.finish() is called in a finally block",
        )
        assertEquals(
            1,
            Regex("""\b$pending\.finish\(\)""").findAll(onReceive).count(),
            "ZC-2049 F4: the PendingResult is finished in one place, the finally",
        )
    }

    @Test
    fun `F6 - the receiver is not exported`() {
        val boot = receiversFor("android.intent.action.BOOT_COMPLETED")
        assertEquals(1, boot.size, "ZC-2049: exactly one BOOT_COMPLETED receiver")
        val receiver = boot.single()
        assertTrue(
            "android:exported=\"false\"" in receiver && "android:exported=\"true\"" !in receiver,
            "ZC-2049 F6: the boot receiver is declared android:exported=\"false\"",
        )
    }

    @Test
    fun `F6 - any action other than BOOT_COMPLETED does nothing`() {
        val asked = mutableListOf<String>()
        val context =
            object : android.content.ContextWrapper(null) {
                override fun getApplicationContext(): android.content.Context? {
                    asked += "getApplicationContext"
                    return null
                }

                override fun getApplicationInfo(): android.content.pm.ApplicationInfo {
                    asked += "getApplicationInfo"
                    return android.content.pm.ApplicationInfo()
                }

                override fun startService(service: android.content.Intent?): android.content.ComponentName? {
                    asked += "startService"
                    return null
                }

                override fun startForegroundService(service: android.content.Intent?): android.content.ComponentName? {
                    asked += "startForegroundService"
                    return null
                }
            }
        val others =
            listOf(
                null,
                "android.intent.action.LOCKED_BOOT_COMPLETED",
                "android.intent.action.MY_PACKAGE_REPLACED",
                "android.intent.action.QUICKBOOT_POWERON",
                "co.electriccoin.zcash.ui.SOMETHING",
            )
        others.forEach { action ->
            val intent =
                object : android.content.Intent() {
                    override fun getAction(): String? = action
                }
            BootListenerReceiver().onReceive(context, intent)
        }
        BootListenerReceiver().onReceive(context, null)
        assertEquals(emptyList<String>(), asked, "ZC-2049 F6: only BOOT_COMPLETED makes the receiver act")
    }

    private companion object {
        const val RECEIVER = "ui-lib/src/main/java/co/electriccoin/zcash/ui/service/BootListenerReceiver.kt"
        val MANIFESTS = listOf("ui-lib/src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml")
        const val UI_NAMESPACE = "co.electriccoin.zcash.ui"
        const val DECISION = "co.electriccoin.zcash.ui.service.BootListenerStart"
        const val SERVICE = "ui-lib/src/main/java/co/electriccoin/zcash/ui/service/SyncForegroundService.kt"
    }
}
