package co.electriccoin.zcash.ui.common.sendattempt

import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import org.junit.Test
import java.io.File
import kotlin.test.assertTrue

/**
 * ZC-1560 (Fable review of ZC-1554's fix, finding 2): the settings guard accepted any "3.0.0-nu7-zchat.N". Builds .1
 * and .2 (October, pre-release crates) know only the testnet NU7 height, sit in the same local Maven folder, and an
 * APK built on them signs NU6.3 transactions on mainnet while ChainTiming says NU7. The guard names the first build
 * with the mainnet height (.3) and refuses anything below it.
 *
 * At RED the guard only checks for the "-nu7-zchat." substring.
 *
 * ZC-4068 (NU8 hotfix on 2.13.1, work/nu8-hotfix): from mainnet block 3,685,000 every build below NU8 signs under NU7
 * and nodes refuse its sends. The 2.13.1 line takes exactly build 30 (.3 plus NU8 only): .4 to .7 also carry the ZIP
 * 2009 fee rule, the SDK's own Tor lightwalletd calls and own full fetch, which the 2.13.1 app was never changed or
 * tested for (its Kotlin fee estimate is 5,000 per action, as .3 and .30 charge). So on this line the guard refuses
 * every other build, above as well as below.
 */
class SdkPinRefusesTestnetOnlyNu7BuildsTest {
    @Test
    fun `the settings guard refuses our NU7 builds below the first with the mainnet height`() {
        val settings = File(ChatResourceText.repoRoot, "settings.gradle.kts").readText()
        assertTrue(
            Regex("""val\s+zchatSdkMinBuild\s*=\s*3\b""").containsMatchIn(settings),
            "settings.gradle.kts names no minimum NU7 build (3: the first with mainnet NU7 at 3,543,405)",
        )
        assertTrue(
            Regex("""-nu7-zchat\\\.\(\\d\+\)""").containsMatchIn(settings) &&
                "zchatSdkMinBuild" in
                settings.substringAfter("val zchatSdkMinBuild"),
            "the guard must parse the build number and compare it with zchatSdkMinBuild",
        )
    }

    @Test
    fun `the 2_13_1 hotfix line takes exactly SDK build 30`() {
        val settings = File(ChatResourceText.repoRoot, "settings.gradle.kts").readText()
        assertTrue(
            Regex("""val\s+zchatSdkRequiredBuild\s*=\s*30\b""").containsMatchIn(settings),
            "settings.gradle.kts must name build 30 (.3 plus NU8 only) as the one SDK build of the 2.13.1 line",
        )
        assertTrue(
            Regex("""zchatSdkBuild\s*!=\s*zchatSdkRequiredBuild""").containsMatchIn(settings),
            "the guard must refuse every build but zchatSdkRequiredBuild, above as well as below",
        )
        val properties = File(ChatResourceText.repoRoot, "gradle.properties").readText()
        assertTrue(
            Regex("""(?m)^ZCASH_SDK_VERSION=3\.0\.0-nu7-zchat\.30$""").containsMatchIn(properties),
            "gradle.properties must pin 3.0.0-nu7-zchat.30",
        )
    }
}
