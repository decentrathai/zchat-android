package co.electriccoin.zcash.ui.qa

import co.electriccoin.zcash.ui.screen.chat.model.ZchatShareExclusions
import co.electriccoin.zcash.ui.util.FileShareUtil
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ZC-2203 (owner W-186, 18 Nov 2026): the Google Play build (zcashmainnetStoreRelease) uses the application id
 * io.zchat. Every other build keeps its id: the FOSS release xyz.zsend.zchat.foss (GitHub, Obtainium, Zapstore,
 * F-Droid) and every debug and testnet build.
 *
 * Must hold for io.zchat: the Play build declares its share FileProvider under io.zchat.provider (camera capture,
 * file and AI-image shares derive the authority from the package name; the wallet-data export uses
 * FileShareUtil's store authority), the provider paths include io.zchat's no_backup folder (wallet-data export),
 * and another ZChat build's "Ask them to update" share sheet treats io.zchat as ZChat.
 * Gradle-free: reads gradle.properties, app/build.gradle.kts and the manifests only.
 */
class PlayPackageIoZchatTest {
    private fun read(vararg candidates: String): String =
        candidates.map(::File).firstOrNull { it.isFile }?.readText()
            ?: fail("none of ${candidates.toList()} found from ${File(".").absolutePath}")

    private fun repo(path: String) = read("../$path", path)

    private fun property(name: String): String =
        Regex("""(?m)^$name=(\S+)\s*$""")
            .find(repo("gradle.properties"))
            ?.groupValues
            ?.get(1)
            ?: fail("gradle.properties has no $name")

    @Test
    fun `the play package is io zchat and the base package stays xyz zsend zchat`() {
        assertEquals("io.zchat", property("ZCHAT_PLAY_PACKAGE_NAME"))
        assertEquals("xyz.zsend.zchat", property("ZCASH_RELEASE_PACKAGE_NAME"))
    }

    @Test
    fun `only the mainnet store release variant takes the play package`() {
        val app = repo("app/build.gradle.kts")
        assertTrue(
            Regex(
                """variant\.name\s*==\s*"zcashmainnetStoreRelease"[\s\S]{0,200}?""" +
                    """variant\.applicationId\.set\(\s*zchatPlayPackageName\s*\)"""
            ).containsMatchIn(app),
            "app/build.gradle.kts must set applicationId to ZCHAT_PLAY_PACKAGE_NAME for zcashmainnetStoreRelease only"
        )
        assertEquals(
            1,
            Regex("""applicationId\.set\(""").findAll(app).count(),
            "no other variant may change its applicationId"
        )
        // FOSS, debug and testnet keep their suffixes on the base package.
        assertTrue(Regex("""applicationIdSuffix = "\.foss"""").containsMatchIn(app))
        assertTrue(Regex("""applicationIdSuffix = "\.debug"""").containsMatchIn(app))
        assertTrue(Regex("""applicationIdSuffix = "\.testnet"""").containsMatchIn(app))
    }

    @Test
    fun `the play build declares its share provider under its own package`() {
        val manifest = repo("app/src/zcashmainnetStoreRelease/AndroidManifest.xml")
        assertTrue(
            Regex("""android:authorities="io\.zchat\.provider"""").containsMatchIn(manifest),
            "the Play build's ShareFileProvider must be io.zchat.provider (packageName + \".provider\")"
        )
        assertTrue(manifest.contains("tools:replace=\"android:authorities\""))
        assertEquals("io.zchat.provider", FileShareUtil.ZASHI_INTERNAL_DATA_AUTHORITY)
    }

    @Test
    fun `the foss release provider is unchanged`() {
        val manifest = repo("app/src/zcashmainnetFossRelease/AndroidManifest.xml")
        assertTrue(manifest.contains("android:authorities=\"xyz.zsend.zchat.foss.provider\""))
        assertEquals("xyz.zsend.zchat.foss.provider", FileShareUtil.ZASHI_INTERNAL_DATA_FOSS_AUTHORITY)
    }

    @Test
    fun `the provider paths include io zchat no_backup for the wallet data export`() {
        val paths = repo("ui-lib/src/main/res/ui/export_data/xml/share_file_provider_paths.xml")
        assertTrue(paths.contains("path=\"/data/data/io.zchat/no_backup\""))
    }

    @Test
    fun `another zchat build treats io zchat as zchat in the share exclusions`() {
        val excluded =
            ZchatShareExclusions.excluded(
                ownPackage = "xyz.zsend.zchat.foss",
                resolvedTargets = listOf("io.zchat" to "x.Share", "io.zchatter" to "x.Share")
            )
        assertTrue("io.zchat" to "x.Share" in excluded, "io.zchat must be excluded: $excluded")
        assertTrue("io.zchatter" to "x.Share" !in excluded, "only io.zchat and its suffixes are ZChat: $excluded")
    }
}
