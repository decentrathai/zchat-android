package co.electriccoin.zcash.ui.qa

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ZC-2078 (coordinator decision, 17 Nov 2026): every APK of a release uses one x10 versionCode scheme so that no
 * install can be stranded: universal = base * 10 + 0, armeabi-v7a = base * 10 + 1, arm64-v8a = base * 10 + 2, where
 * base is ZCASH_VERSION_CODE (21301 for 2.13.1: 213010 / 213011 / 213012). With the universal APK left at the bare
 * base, a phone on a per-ABI APK (6 digits) could never take a later universal APK (5 digits) as an update.
 *
 * Must hold: the app build script gives every output, universal included, base * 10 + its digit; the digits are 0, 1,
 * 2; every code of this version is above 2.13.0's 21300, the last release on the old scheme (its phones must update,
 * and 2.12.4's prompt needs a code above 21204); the next version's universal APK is above this version's arm64 APK.
 * Gradle-free: reads gradle.properties and app/build.gradle.kts only.
 */
class VersionCodeSchemeTimesTenTest {
    private fun read(vararg candidates: String): String =
        candidates.map(::File).firstOrNull { it.isFile }?.readText()
            ?: fail("none of ${candidates.toList()} found from ${File(".").absolutePath}")

    private val app get() = read("../app/build.gradle.kts", "app/build.gradle.kts")

    private val base: Int
        get() =
            Regex("""(?m)^ZCASH_VERSION_CODE=(\d+)\s*$""")
                .find(read("../gradle.properties", "gradle.properties"))
                ?.groupValues
                ?.get(1)
                ?.toInt()
                ?: fail("gradle.properties has no ZCASH_VERSION_CODE")

    private fun digits(): Map<String, Int> {
        val text = app
        val abi =
            Regex(""""(armeabi-v7a|arm64-v8a)"\s+to\s+(\d)""").findAll(text).associate {
                it.groupValues[1] to it.groupValues[2].toInt()
            }
        val universal =
            Regex("""zchatUniversalVersionDigit\s*=\s*(\d)""")
                .find(text)
                ?.groupValues
                ?.get(1)
                ?.toInt()
                ?: fail("app/build.gradle.kts has no zchatUniversalVersionDigit")
        return abi + ("universal" to universal)
    }

    private fun code(digit: Int, versionBase: Int = base) = versionBase * 10 + digit

    @Test
    fun `the digits are universal 0, armeabi-v7a 1, arm64-v8a 2`() {
        assertEquals(mapOf("armeabi-v7a" to 1, "arm64-v8a" to 2, "universal" to 0), digits())
    }

    @Test
    fun `the universal apk gets base times ten plus its digit too`() {
        assertTrue(
            Regex("""base\s*\*\s*10\s*\+\s*zchatUniversalVersionDigit""").containsMatchIn(app) ||
                Regex("""if\s*\(abi == null\)\s*zchatUniversalVersionDigit""").containsMatchIn(app),
            "the universal APK keeps the bare ZCASH_VERSION_CODE: a per-ABI install could never update to it"
        )
    }

    @Test
    fun `every code of this version is above the previous release's highest`() {
        val previousReleaseHighest = 21300 // 2.13.0, the last release on the old scheme (one universal APK)
        for ((name, digit) in digits()) {
            assertTrue(code(digit) > previousReleaseHighest, "$name ${code(digit)} <= 2.13.0's $previousReleaseHighest")
            assertTrue(code(digit) > 21204, "$name ${code(digit)} would not prompt 2.12.4 (21204)")
        }
    }

    @Test
    fun `the next version's universal apk is above this version's highest apk`() {
        val d = digits()
        val highestThis = d.values.maxOf { code(it) }
        assertTrue(code(d.getValue("universal"), base + 1) > highestThis, "next universal <= this version's arm64")
    }
}
