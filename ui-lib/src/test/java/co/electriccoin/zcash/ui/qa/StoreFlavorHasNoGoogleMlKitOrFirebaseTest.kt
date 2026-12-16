package co.electriccoin.zcash.ui.qa

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ZC-2207 (owner W-187, 18 Nov 2026): the Play build (store flavor, io.zchat) uses the same parts as the FOSS build:
 * the ZXing QR analyzer and the local-only crash reporting. Google ML Kit and Firebase (Crashlytics, installations)
 * are not in any flavor.
 *
 * Must hold: no Gradle file of this repo adds an ML Kit or Firebase library to any configuration; no shipped source
 * of this repo imports com.google.mlkit or com.google.firebase; one QrCodeAnalyzerImpl, one
 * CrashReportingStorageProviderImpl and one ListCrashReportersImpl serve both flavors from the main source sets.
 * ZC-2223: no Gradle file applies the google-services or Crashlytics plugin, puts it on a classpath, or declares a
 * Firebase or ML Kit catalog library.
 * Gradle-free: reads the build scripts and sources only. The built AAB's classes are counted by the release lane.
 */
class StoreFlavorHasNoGoogleMlKitOrFirebaseTest {
    private val root: File =
        listOf(File(".."), File("."))
            .map { it.canonicalFile }
            .firstOrNull { File(it, "settings.gradle.kts").isFile && File(it, "ui-lib").isDirectory }
            ?: fail("repo root not found from ${File(".").absolutePath}")

    private val modules: List<File> =
        root
            .listFiles()
            .orEmpty()
            .filter { File(it, "src").isDirectory || File(it, "build.gradle.kts").isFile }
            .sortedBy { it.name }

    private fun rel(file: File) = file.canonicalFile.relativeTo(root).path

    private fun shippedSources(): List<File> =
        modules.flatMap { module ->
            File(module, "src")
                .listFiles()
                .orEmpty()
                .filter { it.isDirectory && !it.name.contains("test", ignoreCase = true) }
                .flatMap { set -> set.walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }.toList() }
        }

    @Test
    fun `no gradle file adds ml kit or firebase to any configuration`() {
        val dependencyLine =
            Regex("""(?m)^\s*"?\w*(?:[iI]mplementation|[aA]pi|[cC]ompileOnly|[rR]untimeOnly)"?\s*\(.*(?:mlkit|firebase).*$""")
        val hits =
            modules.mapNotNull { File(it, "build.gradle.kts").takeIf(File::isFile) }.flatMap { gradle ->
                dependencyLine.findAll(gradle.readText()).map { "${rel(gradle)}: ${it.value.trim()}" }.toList()
            }
        assertEquals(emptyList(), hits, "ML Kit and Firebase stay out of every flavor (W-187)")
    }

    /**
     * ZC-2223 (Fable review of 33fa16635): the dependency lines were gone, but the google-services and Crashlytics
     * Gradle plugins were still on the root build-script classpath and applied by app/build.gradle.kts whenever a
     * google-services.json was present, and the version catalog still declared the Firebase and ML Kit libraries.
     * The root build.gradle.kts and settings.gradle.kts are read too.
     */
    @Test
    fun `no gradle file applies or puts on the classpath the google-services or crashlytics plugin`() {
        val pluginLine =
            Regex("""(?m)^.*(?:apply\s*\(\s*plugin|\bid\s*\(|classpath\s*\()[^\n]*(?:google-services|crashlytics).*$""")
        val catalogLine = Regex("""(?m)^\s*library\s*\(\s*"(?:firebase|mlkit)[^"]*".*$""")
        val gradleFiles =
            listOf(File(root, "build.gradle.kts"), File(root, "settings.gradle.kts")) +
                modules.mapNotNull { File(it, "build.gradle.kts").takeIf(File::isFile) }
        val hits =
            gradleFiles.filter(File::isFile).flatMap { gradle ->
                val text = gradle.readText()
                (pluginLine.findAll(text) + catalogLine.findAll(text))
                    .map { "${rel(gradle)}: ${it.value.trim()}" }
                    .toList()
            }
        assertEquals(emptyList(), hits, "no Firebase build wiring in any Gradle file (W-187, ZC-2223)")
    }

    @Test
    fun `no shipped source imports ml kit or firebase`() {
        val hits =
            shippedSources()
                .filter { Regex("""(?m)^\s*import\s+com\.google\.(?:mlkit|firebase)\.""").containsMatchIn(it.readText()) }
                .map(::rel)
        assertEquals(emptyList(), hits, "ML Kit and Firebase stay out of every flavor (W-187)")
    }

    @Test
    fun `one scanner and one crash path serve both flavors from main`() {
        for (name in listOf("QrCodeAnalyzerImpl.kt", "CrashReportingStorageProviderImpl.kt", "ListCrashReportersImpl.kt")) {
            val copies = shippedSources().filter { it.name == name }.map(::rel)
            assertEquals(1, copies.size, "$name must exist once, in a main source set: $copies")
            assertTrue(copies.single().contains("/src/main/"), "$name must be in a main source set: $copies")
        }
        assertTrue(
            Regex("""import com\.google\.zxing\.""").containsMatchIn(
                shippedSources().single { it.name == "QrCodeAnalyzerImpl.kt" }.readText()
            ),
            "the shared QR analyzer is the ZXing one"
        )
    }
}
