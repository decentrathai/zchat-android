package co.electriccoin.zcash.global

import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ZC-2200 (owner W-188): ZChat carries no Flexa SDK.
 *
 * Flexa ("Pay with Flexa") came over from Zashi. In ZChat it is switched off: `ZCASH_FLEXA_KEY` is empty, so
 * `isFlexaAvailable` is false, the Integrations entry is hidden and `FlexaRepository.init()` returns at once. The
 * library (`co.flexa:core`, `co.flexa:spend`) still ships in every APK and pulls a closed payment SDK, its web views
 * and its network addresses into the build that F-Droid has to accept.
 *
 * Wanted:
 * - no Flexa class on the unit-test classpath, which carries ui-lib's `api` dependencies;
 * - no build file declares a `co.flexa` artifact or the Flexa version and key properties;
 * - no source in any source set of app/ or ui-lib/ (main, flavours, build types, tests) names `com.flexa` or a
 *   Flexa type;
 * - no string resource for Flexa in any locale.
 */
class NoFlexaSdkTest {
    private val root: File get() = ChatResourceText.repoRoot

    @Test
    fun the_flexa_library_is_not_on_the_classpath() {
        for (name in listOf("com.flexa.core.Flexa", "com.flexa.spend.SpendModuleKt", "com.flexa.identity.IdentityModuleKt")) {
            try {
                Class.forName(name, false, javaClass.classLoader)
                fail("$name is on the classpath: the Flexa SDK is still a dependency")
            } catch (expected: ClassNotFoundException) {
                // wanted
            }
        }
    }

    @Test
    fun no_build_file_declares_flexa() {
        val hits =
            BUILD_FILES.flatMap { path ->
                File(root, path).readLines().mapIndexedNotNull { i, line ->
                    "$path:${i + 1}".takeIf { FLEXA_BUILD.containsMatchIn(line) }
                }
            }
        assertEquals(emptyList(), hits, "build files still declare Flexa")
    }

    @Test
    fun no_product_source_names_flexa() {
        val sets =
            listOf("app", "ui-lib")
                .flatMap { module -> File(root, "$module/src").listFiles().orEmpty().filter { it.isDirectory } }
        assertTrue(sets.any { it.path.endsWith("app/src/main") }, "fixture: app/src/main is scanned: $sets")
        assertTrue(sets.any { it.path.endsWith("ui-lib/src/foss") }, "fixture: ui-lib/src/foss is scanned: $sets")
        assertTrue(sets.size >= 8, "fixture: every source set of app and ui-lib is scanned: $sets")
        val hits =
            sets
                .flatMap { set -> set.walkTopDown().filter { it.isFile && it.extension in SOURCE_KINDS } }
                .filter { file -> file.name != SELF }
                .filter { file -> FLEXA_CODE.containsMatchIn(file.readText()) }
                .map { it.relativeTo(root).path }
                .sorted()
        assertEquals(emptyList(), hits, "sources of app or ui-lib (any source set) still use Flexa")
    }

    @Test
    fun no_locale_has_a_flexa_text() {
        for (dir in listOf("values", "values-es")) {
            val names = ChatResourceText.strings(dir).keys.filter { it.contains("flexa", ignoreCase = true) }
            assertTrue(names.isEmpty(), "$dir still has Flexa texts: $names")
        }
    }

    private companion object {
        val BUILD_FILES =
            listOf("settings.gradle.kts", "gradle.properties", "build.gradle.kts", "app/build.gradle.kts", "ui-lib/build.gradle.kts")

        /** This guard names the Flexa types it looks for. */
        const val SELF = "NoFlexaSdkTest.kt"

        /** `co.flexa:` artifacts, the catalog entries, the version property and the publishable-key property. */
        val FLEXA_BUILD = Regex("""co\.flexa:|libs\.flexa|"flexa-|FLEXA_VERSION|ZCASH_FLEXA_KEY""")

        /** The SDK's package, and the ZChat types built on it. */
        val FLEXA_CODE = Regex("""com\.flexa\.|FlexaRepository|FlexaViewModel|GetFlexaStatusUseCase|CreateFlexaTransactionUseCase""")

        val SOURCE_KINDS = setOf("kt", "java", "xml")
    }
}
