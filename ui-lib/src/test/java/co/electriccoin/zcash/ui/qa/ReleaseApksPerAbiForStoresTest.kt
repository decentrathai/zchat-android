package co.electriccoin.zcash.ui.qa

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ZC-2058 (F-Droid audit blocker B2; owner W-167.4): IzzyOnDroid's limit is about 30 MB per APK and the universal
 * release APK is about 110 MB. A release build must also produce one APK per phone ABI (arm64-v8a, armeabi-v7a), each
 * with its own versionCode in F-Droid's usual scheme (base * 10 + ABI digit), while the universal APK keeps its file
 * name for the website and GitHub. Its versionCode follows the same x10 scheme (ZC-2078,
 * VersionCodeSchemeTimesTenTest).
 * Gradle-free: reads app/build.gradle.kts only.
 */
class ReleaseApksPerAbiForStoresTest {
    private val app: String
        get() =
            listOf("../app/build.gradle.kts", "app/build.gradle.kts")
                .map(::File)
                .firstOrNull { it.isFile }
                ?.readText()
                ?: fail("app/build.gradle.kts not found from ${File(".").absolutePath}")

    @Test
    fun `release builds split by abi and keep the universal apk`() {
        val text = app
        val splits = text.indexOf("splits {")
        if (splits < 0) fail("app/build.gradle.kts has no splits block")
        val block = text.substring(splits, minOf(text.length, splits + 1500))
        assertTrue(block.contains("abi {"), "no abi split")
        assertTrue(
            block.contains("\"arm64-v8a\"") && block.contains("\"armeabi-v7a\""),
            "arm64-v8a and armeabi-v7a are not both split"
        )
        assertTrue(
            Regex("""isUniversalApk\s*=\s*true""").containsMatchIn(block),
            "the universal APK is no longer built"
        )
    }

    @Test
    fun `each abi apk has its own version code base times ten plus a digit`() {
        val text = app
        assertTrue(
            Regex(""""armeabi-v7a"\s+to\s+1""").containsMatchIn(text) &&
                Regex(""""arm64-v8a"\s+to\s+2""").containsMatchIn(text),
            "the ABI digits are not armeabi-v7a = 1, arm64-v8a = 2"
        )
        assertTrue(Regex("""\*\s*10\s*\+""").containsMatchIn(text), "the per-ABI versionCode is not base * 10 + digit")
        assertTrue(
            text.contains("FilterConfiguration.FilterType.ABI"),
            "the per-ABI versionCode is not tied to the ABI filter"
        )
    }

    @Test
    fun `the universal apk keeps its file name and split apks carry the abi`() {
        val text = app
        val universal = "\"zchat-v\${versionName}-\${variantName}.apk\""
        val perAbi = "\"zchat-v\${versionName}-\${variantName}-\$abi.apk\""
        assertTrue(text.contains(universal), "the universal APK file name changed")
        assertTrue(text.contains(perAbi), "split APKs do not carry their ABI in the file name")
    }
}
