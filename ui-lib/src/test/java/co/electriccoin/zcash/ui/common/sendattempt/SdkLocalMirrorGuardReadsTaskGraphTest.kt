package co.electriccoin.zcash.ui.common.sendattempt

import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * ZC-4068 (NU8 hotfix on 2.13.1, work/nu8-hotfix), Fable F4 on 4232c69cf5 and GPT r2 items 4 and 5 on 8c0c069bd0: the
 * local SDK mirror (ZCHAT_SDK_LOCAL_REPO) is for test builds only.
 *
 * - The guard decides on the RESOLVED task graph (gradle.taskGraph.whenReady): an aggregate (assembleZcashmainnetFoss)
 *   or an abbreviation (aZcashmainnetFossR) resolves to release-variant tasks, which are refused; `--tests` filters are
 *   not tasks. (The class name holds no refused word: the first guard read `--tests` filters as task names.)
 * - The graph's predicate is one regex, [PREDICATE], exercised here on the task names those requests resolve to: every
 *   release-variant task and every publish task is refused (a publishDebug… task too: GPT r2 item 4); a bundle task is
 *   refused unless it is a debug one (a library's own bundleDebugAar / bundleLibCompileToJarDebug); debug build and
 *   test tasks pass.
 * - Inside the whenReady callback the graph's tasks go through that predicate into the refusal (not a throw found
 *   somewhere after it: GPT r2 item 5).
 * - The comment names no release-gate check this tree lacks (G9).
 *
 * The Gradle behaviour itself is proven on the APK build lane: `assembleZcashmainnetFoss --dry-run` and
 * `aZcashmainnetFossR --dry-run` with the mirror set fail; `assembleZcashmainnetFossDebug --dry-run` passes.
 */
class SdkLocalMirrorGuardReadsTaskGraphTest {
    private val settings: String by lazy { File(ChatResourceText.repoRoot, "settings.gradle.kts").readText() }

    private val guard: String by lazy {
        settings.substringAfter("if (zchatSdkLocalRepo != null) {", "").substringBefore("\n}\n")
    }

    private val predicate: Regex by lazy {
        val literal =
            assertNotNull(
                Regex("""val $PREDICATE\s*=\s*Regex\("{3}(.+?)"{3}\)""").find(guard)?.groupValues?.get(1),
                "the guard must name its graph predicate: val $PREDICATE = Regex(\"\"\"…\"\"\")",
            )
        Regex(literal)
    }

    private val onGraph: String by lazy {
        val start = guard.indexOf("gradle.taskGraph.whenReady {")
        assertTrue(start >= 0, "the guard must decide on the resolved task graph")
        guard.substring(start).substringBefore("\n    }\n")
    }

    @Test
    fun `the graph predicate refuses every release and publish task and passes debug build and test tasks`() {
        val refused =
            listOf(
                // assembleZcashmainnetFoss and aZcashmainnetFossR resolve to these.
                "assembleZcashmainnetFossRelease",
                "preZcashmainnetFossReleaseBuild",
                "mergeZcashmainnetFossReleaseJniLibFolders",
                "preReleaseBuild",
                "bundleZcashmainnetFossRelease",
                "bundleReleaseAar",
                // GPT r3 item D: bundle tasks that name neither release nor publish pin the non-debug bundle branch.
                "bundle",
                "bundleStagingAar",
                "publishReleasePublicationToMavenRepository",
                "publishDebugPublicationToMavenRepository",
                "publishToMavenLocal",
                "publish",
            )
        val passed =
            listOf(
                "assembleZcashmainnetFossDebug",
                "assembleZcashtestnetFossDebug",
                "bundleDebugAar",
                "bundleLibCompileToJarDebug",
                "bundleLibRuntimeToJarDebug",
                "bundleZcashmainnetFossDebug",
                "compileZcashmainnetFossDebugKotlin",
                "testZcashmainnetFossDebugUnitTest",
                "ktlint",
                "help",
            )
        assertEquals(emptyList(), refused.filterNot { predicate.matches(it) }, "release or publish tasks the guard lets through")
        assertEquals(emptyList(), passed.filter { predicate.matches(it) }, "test-build tasks the guard refuses")
    }

    @Test
    fun `inside the graph callback the tasks go through the predicate into the refusal`() {
        assertTrue("allTasks" in onGraph, "the callback must read every task of the graph")
        assertTrue("$PREDICATE.matches(" in onGraph, "the callback must decide with $PREDICATE")
        assertTrue("refuseMirrorFor(" in onGraph, "the callback must refuse what the predicate matched")
    }

    @Test
    fun `the comment names no release-gate check this tree lacks`() {
        assertFalse("(G9)" in settings, "settings.gradle.kts names release_gate G9, which this tree does not have")
    }

    private companion object {
        const val PREDICATE = "zchatMirrorRefusedTask"
    }
}
