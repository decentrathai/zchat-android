package co.electriccoin.zcash.ui.qa

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ZC-2218 (play2131 lane, 18 Nov 2026): ZC-2058 turned the ABI splits on for every requested task whose name contains
 * "Release", so `bundleZcashmainnetStoreRelease` failed in buildZcashmainnetStoreReleasePreBundle with "Sequence
 * contains more than one matching element" (an app bundle carries every ABI itself and cannot be built from split
 * outputs). The Play AAB built only with -PZCHAT_ABI_SPLITS=false.
 *
 * Must hold: with no ZCHAT_ABI_SPLITS given, a requested bundle task (bundle..., or the bundle-derived
 * package...UniversalApk) keeps the splits off; a release APK task still turns them on, and the property still wins.
 * Gradle-free: reads app/build.gradle.kts only (as ReleaseApksPerAbiForStoresTest); the store AAB built without the
 * property is the device-free proof.
 */
class AbiSplitsOffForBundlesTest {
    private val definition: String by lazy {
        val app =
            listOf("../app/build.gradle.kts", "app/build.gradle.kts")
                .map(::File)
                .firstOrNull { it.isFile }
                ?.readText()
                ?: fail("app/build.gradle.kts not found from ${File(".").absolutePath}")
        val start = app.indexOf("val zchatAbiSplitsEnabled")
        if (start < 0) fail("app/build.gradle.kts has no zchatAbiSplitsEnabled")
        app.substring(start).substringBefore("\n\n")
    }

    @Test
    fun `the property still overrides`() {
        val override = Regex("""findProperty\("ZCHAT_ABI_SPLITS"\)\?\.toString\(\)\?\.toBoolean\(\)\s*\?:""")
        assertTrue(
            override.containsMatchIn(definition),
            "-PZCHAT_ABI_SPLITS no longer decides first: $definition"
        )
    }

    @Test
    fun `release apk tasks still turn the splits on`() {
        assertTrue(
            Regex("""any\s*\{\s*it\.contains\("Release",\s*ignoreCase\s*=\s*true\)\s*}""").containsMatchIn(definition),
            "a release task no longer turns the splits on: $definition"
        )
    }

    @Test
    fun `a requested bundle task keeps the splits off`() {
        for (word in listOf("bundle", "UniversalApk")) {
            val keepsOff = Regex("""none\s*\{\s*it\.contains\("$word",\s*ignoreCase\s*=\s*true\)\s*}""")
            assertTrue(
                keepsOff.containsMatchIn(definition),
                "a requested task containing \"$word\" does not keep the splits off: $definition"
            )
        }
    }
}
