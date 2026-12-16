package co.electriccoin.zcash.ui.qa

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ZC-2265 (19 Nov 2026): Google Play refuses the 2.13.1 release bundle because it targets API 35; Play requires apps
 * to target API level 36 (Android 16). Every module takes its targetSdk and compileSdk from gradle.properties
 * (ANDROID_TARGET_SDK_VERSION, ANDROID_COMPILE_SDK_VERSION, read in build-conventions-secant), so the bundle's
 * targetSdk is the property's value.
 *
 * Must hold: the target is at least 36; the compile SDK is at least the target (AGP needs the platform it targets);
 * the min SDK is unchanged at 27, so no existing install is dropped. Gradle-free: reads gradle.properties only.
 */
class PlayTargetsApi36Test {
    private val properties: String
        get() =
            listOf("../gradle.properties", "gradle.properties").map(::File).firstOrNull { it.isFile }?.readText()
                ?: fail("gradle.properties not found from ${File(".").absolutePath}")

    private fun intProperty(key: String): Int =
        Regex("""(?m)^$key=(\d+)\s*$""")
            .find(properties)
            ?.groupValues
            ?.get(1)
            ?.toInt()
            ?: fail("gradle.properties has no $key")

    @Test
    fun `the target sdk is at least api 36 as google play requires`() {
        val target = intProperty("ANDROID_TARGET_SDK_VERSION")
        assertTrue(target >= 36, "ANDROID_TARGET_SDK_VERSION=$target: Google Play refuses bundles below API 36")
    }

    @Test
    fun `the compile sdk is at least the target sdk`() {
        val target = intProperty("ANDROID_TARGET_SDK_VERSION")
        val compile = intProperty("ANDROID_COMPILE_SDK_VERSION")
        assertTrue(compile >= target, "ANDROID_COMPILE_SDK_VERSION=$compile is below the target $target")
        assertTrue(compile >= 36, "ANDROID_COMPILE_SDK_VERSION=$compile: compile against API 36 to target it")
    }

    @Test
    fun `the min sdk stays at 27 so no install is dropped`() {
        val min = intProperty("ANDROID_MIN_SDK_VERSION")
        assertTrue(min == 27, "ANDROID_MIN_SDK_VERSION=$min changed: phones on API 27 would lose updates")
    }
}
