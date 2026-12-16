package co.electriccoin.zcash.ui.qa

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ZC-2265 follow-up (19 Nov 2026): Google Play refused the API-36 bundle with "Version code 213010 has already been
 * used": the first upload of the Play app io.zchat took 213010, and Play never lets a version code be used twice.
 * Decision (orchestrator, stated to the owner): the Google Play build, zcashmainnetStoreRelease (package io.zchat),
 * gets its own digit in the ZC-2078 x10 scheme: base * 10 + 3 (213013 for 2.13.1). io.zchat is a separate package
 * from xyz.zsend.zchat.foss, so the foss APKs keep universal 0, armeabi-v7a 1, arm64-v8a 2 (213010 / 213011 /
 * 213012) and no GitHub, F-Droid or Obtainium update path changes.
 * ZC-2281 (19 Nov 2026): 213013 is now used on Play too, so the next Play upload moves to digit 4: base * 10 + 4
 * (213014 for 2.13.1). The foss codes stay 213010 / 213011 / 213012.
 * Gradle-free: reads gradle.properties and app/build.gradle.kts only.
 */
class PlayVersionCodeTest {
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

    private val playDigit: Int
        get() =
            Regex("""zchatPlayVersionDigit\s*=\s*(\d)""")
                .find(app)
                ?.groupValues
                ?.get(1)
                ?.toInt()
                ?: fail("app/build.gradle.kts has no zchatPlayVersionDigit: the Play bundle reuses the universal code")

    /** The onVariants code that picks each output's versionCode digit, up to the set call. */
    private val versionCodeBlock: String
        get() {
            val end = app.indexOf("output.versionCode.set(")
            assertTrue(end > 0, "app/build.gradle.kts sets no output.versionCode")
            val start = app.lastIndexOf("onVariants", end)
            assertTrue(start in 0 until end, "output.versionCode is not set inside onVariants")
            return app.substring(start, end)
        }

    @Test
    fun `the play digit is 4`() {
        assertEquals(4, playDigit, "ZC-2281: 213013 is used on Play; the next Play upload takes digit 4")
    }

    @Test
    fun `the play build's code is base times ten plus 4`() {
        assertEquals(base * 10 + 4, base * 10 + playDigit)
    }

    @Test
    fun `only the zcashmainnetStoreRelease variant takes the play digit`() {
        val block = versionCodeBlock
        assertTrue(block.contains("zchatPlayVersionDigit"), "the versionCode digit never uses zchatPlayVersionDigit")
        val playVariantNamed =
            Regex("""variant\.name\s*==\s*"zcashmainnetStoreRelease"""").containsMatchIn(block) ||
                Regex("""val\s+(\w+)\s*=\s*"zcashmainnetStoreRelease"""").find(app)?.groupValues?.get(1)?.let { name ->
                    Regex("""variant\.name\s*==\s*$name\b""").containsMatchIn(block)
                } == true
        assertTrue(playVariantNamed, "the play digit is not tied to variant.name == zcashmainnetStoreRelease")
    }

    @Test
    fun `the foss codes keep digits 0, 1 and 2`() {
        val text = app
        val abi =
            Regex(""""(armeabi-v7a|arm64-v8a)"\s+to\s+(\d)""").findAll(text).associate {
                it.groupValues[1] to it.groupValues[2].toInt()
            }
        assertEquals(mapOf("armeabi-v7a" to 1, "arm64-v8a" to 2), abi)
        assertTrue(Regex("""zchatUniversalVersionDigit\s*=\s*0\b""").containsMatchIn(text), "universal digit is not 0")
        assertTrue(
            Regex("""if\s*\(abi == null\)\s*zchatUniversalVersionDigit\s+else\s+zchatAbiVersionDigits""")
                .containsMatchIn(versionCodeBlock),
            "foss outputs no longer pick universal 0 / per-ABI 1, 2"
        )
        assertTrue(playDigit !in setOf(0, 1, 2), "the play digit collides with a foss digit")
    }

    @Test
    fun `the next version's universal apk is above this version's play build`() {
        assertTrue((base + 1) * 10 > base * 10 + playDigit, "next universal <= this version's Play code")
    }
}
