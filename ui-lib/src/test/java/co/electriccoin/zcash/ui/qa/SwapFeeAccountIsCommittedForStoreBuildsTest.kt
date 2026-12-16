package co.electriccoin.zcash.ui.qa

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ZC-2058 (F-Droid audit must-change 4; owner W-167.3, superseding W-112 for this one value): F-Droid and IzzyOnDroid
 * build from a clean clone with no local.properties and no environment. The release build refused to run without
 * ZCHAT_SWAP_FEE_ACCOUNT from one of those, so a store build could never succeed.
 *
 * Must hold: the public NEAR swap-fee account is committed in gradle.properties as a valid account; ui-lib's build
 * script falls back to that Gradle property; local.properties and the environment still override it (they are read
 * first). Gradle-free: reads the files only. The account value is never put into a failure message.
 */
class SwapFeeAccountIsCommittedForStoreBuildsTest {
    private fun file(vararg candidates: String): File =
        candidates.map(::File).firstOrNull { it.isFile }
            ?: fail("none of ${candidates.toList()} found from ${File(".").absolutePath}")

    private fun accountCode(): String {
        val text = file("build.gradle.kts", "ui-lib/build.gradle.kts").readText()
        val start = text.indexOf("val zchatSwapFeeAccount: String")
        if (start < 0) fail("ui-lib/build.gradle.kts has no `val zchatSwapFeeAccount: String`")
        val end = text.indexOf("androidComponents {", start)
        if (end < 0) fail("no `androidComponents {` after the swap fee account")
        return text.substring(start, end)
    }

    private val accountRule =
        Regex("""[0-9a-f]{64}|(?:(?:[a-z0-9]+[-_])*[a-z0-9]+\.)+(?:[a-z0-9]+[-_])*[a-z0-9]+""")

    @Test
    fun `gradle properties holds a valid swap fee account`() {
        val props = file("../gradle.properties", "gradle.properties").readLines()
        val line =
            props.singleOrNull { it.startsWith("ZCHAT_SWAP_FEE_ACCOUNT=") }
                ?: fail("gradle.properties has no single ZCHAT_SWAP_FEE_ACCOUNT= line: a clean clone cannot build")
        val value = line.substringAfter("=").trim()
        assertTrue(value.isNotEmpty(), "ZCHAT_SWAP_FEE_ACCOUNT in gradle.properties is empty")
        assertTrue(
            value.length in 2..64 && accountRule.matches(value),
            "ZCHAT_SWAP_FEE_ACCOUNT in gradle.properties is not a valid NEAR account (value not shown)"
        )
    }

    @Test
    fun `the build script falls back to the gradle property`() {
        val code = accountCode()
        assertTrue(
            code.contains("findProperty(\"ZCHAT_SWAP_FEE_ACCOUNT\")") ||
                code.contains("gradleProperty(\"ZCHAT_SWAP_FEE_ACCOUNT\")"),
            "ui-lib/build.gradle.kts does not read ZCHAT_SWAP_FEE_ACCOUNT from the Gradle properties"
        )
    }

    @Test
    fun `local properties and the environment still win over the committed value`() {
        val code = accountCode()
        val local = code.indexOf("local.properties")
        val env = code.indexOf("System.getenv(\"ZCHAT_SWAP_FEE_ACCOUNT\")")
        val prop =
            listOf("findProperty(\"ZCHAT_SWAP_FEE_ACCOUNT\")", "gradleProperty(\"ZCHAT_SWAP_FEE_ACCOUNT\")")
                .map(code::indexOf)
                .filter { it >= 0 }
                .minOrNull() ?: fail("no Gradle property read")
        assertTrue(local in 0 until prop, "local.properties is no longer read before the committed value")
        assertTrue(env in 0 until prop, "the environment is no longer read before the committed value")
    }
}
