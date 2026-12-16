package co.electriccoin.zcash.ui.qa

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ZC-2058 (F-Droid audit must-change 3) and ZC-407 (must-change 5): an F-Droid build of the public tag must produce the
 * same APK as ours, but the dex carried the git SHA and commit count of the private tree it was built in, and
 * META-INF/version-control-info.textproto said NO_VALID_GIT_FOUND in a worktree while a store clone records a revision.
 *
 * Must hold: build-info-lib takes the SHA from the Gradle property `zchatGitSha` and the count from `zchatGitCount`
 * when they are set (the store recipe and our release build set both to the public tag's values), validates them
 * (40 lowercase hex characters; a positive whole number), and only otherwise reads git; the release build type writes
 * no vcsInfo.
 * Gradle-free: reads the build scripts only.
 */
class BuildInfoComesFromPropertiesForStoreBuildsTest {
    private fun script(vararg candidates: String): String =
        candidates.map(::File).firstOrNull { it.isFile }?.readText()
            ?: fail("none of ${candidates.toList()} found from ${File(".").absolutePath}")

    private val buildInfo get() = script("../build-info-lib/build.gradle.kts", "build-info-lib/build.gradle.kts")
    private val app get() = script("../app/build.gradle.kts", "app/build.gradle.kts")

    @Test
    fun `the git sha and count can be set from gradle properties`() {
        val text = buildInfo
        for (key in listOf("zchatGitSha", "zchatGitCount")) {
            assertTrue(
                text.contains("gradleProperty(\"$key\")") || text.contains("findProperty(\"$key\")"),
                "build-info-lib/build.gradle.kts does not read the Gradle property $key"
            )
        }
    }

    @Test
    fun `a set value is validated, not passed through`() {
        val text = buildInfo
        assertTrue(text.contains("[0-9a-f]{40}"), "zchatGitSha is not checked to be 40 lowercase hex characters")
        assertTrue(text.contains("toIntOrNull()"), "zchatGitCount is not parsed as a whole number")
        assertTrue(text.contains("GradleException"), "an invalid zchatGitSha or zchatGitCount does not fail the build")
    }

    @Test
    fun `git is read only when a property is missing`() {
        val text = buildInfo
        val newInfo = text.indexOf("Git.newInfo(")
        if (newInfo < 0) fail("build-info-lib no longer has a git fallback")
        val before = text.substring(maxOf(0, newInfo - 400), newInfo)
        assertTrue(
            before.contains("lazy") || before.contains("if (") || before.contains("?:"),
            "Git.newInfo is called unconditionally: a store build from a source tarball would fail"
        )
    }

    @Test
    fun `the release build type writes no version control info`() {
        val text = app
        val release = text.indexOf("getByName(BuildType.RELEASE.value)")
        if (release < 0) fail("app/build.gradle.kts has no release build type block")
        val block = text.substring(release, minOf(text.length, release + 3000))
        assertTrue(
            Regex("""vcsInfo\s*\{[^}]*include\s*=\s*false""").containsMatchIn(block) ||
                block.contains("vcsInfo.include = false"),
            "the release build type does not turn vcsInfo off (ZC-407)"
        )
    }
}
