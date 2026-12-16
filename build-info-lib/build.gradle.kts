import co.electriccoin.zcash.Git
import publish.ChangelogParser
import publish.LanguageTag
import java.text.SimpleDateFormat
import java.util.Date
import java.util.TimeZone

plugins {
    kotlin("multiplatform")
    id("secant.kotlin-multiplatform-build-conventions")
    id("secant.dependency-conventions")
}

private val gitShaKey = "gitSha"
private val gitCommitCountKey = "gitCommitCount"
private val releaseNotesEn = "releaseNotesEn"
private val releaseNotesEs = "releaseNotesEs"

private val releaseNotesEnPath = "${project.rootDir}/docs/whatsNew/WHATS_NEW_EN.md"
private val releaseNotesEsPath = "${project.rootDir}/docs/whatsNew/WHATS_NEW_ES.md"


// Injects build information
// Note timestamp is not currently injected because it effectively disables the cache since it
// changes with every build
// ZC-2058 (F-Droid audit must-change 3): the SHA and commit count can be set with -PzchatGitSha=<40 hex> and
// -PzchatGitCount=<n>, so a store recipe that builds the public tag and our own release build embed the same values
// (the public repo has squashed history, so its own count differs). Unset: read from git as before.
val zchatGitShaOverride: String? = providers.gradleProperty("zchatGitSha").orNull?.trim()?.ifEmpty { null }
val zchatGitCountOverride: String? = providers.gradleProperty("zchatGitCount").orNull?.trim()?.ifEmpty { null }

if (zchatGitShaOverride != null && !Regex("[0-9a-f]{40}").matches(zchatGitShaOverride)) {
    throw GradleException("zchatGitSha must be a full 40-character lowercase hex commit id")
}
if (zchatGitCountOverride != null && (zchatGitCountOverride.toIntOrNull() ?: 0) < 1) {
    throw GradleException("zchatGitCount must be a whole number of at least 1")
}

val generateBuildConfigTask = tasks.register("buildConfig") {
    val generatedDir = layout.buildDirectory.dir("generated").get().asFile

    // Git is read only when a value is not given as a property (a source tarball has no .git).
    val gitInfo by lazy { Git.newInfo(Git.HEAD, rootDir) }
    val gitSha = zchatGitShaOverride ?: gitInfo.sha
    val gitCommitCount = zchatGitCountOverride?.toIntOrNull() ?: gitInfo.commitCount

    inputs.property(gitShaKey, gitSha)
    inputs.property(gitCommitCountKey, gitCommitCount)

    //val buildTimestamp = newIso8601Timestamp()
    //inputs.property("buildTimestamp", buildTimestamp)

    // Add release notes for all supported languages
    fillInReleaseNotes(inputs)

    outputs.dir(generatedDir)

    doLast {
        val outputFile = File("$generatedDir/co/electriccoin/zcash/build/BuildConfig.kt")
        outputFile.parentFile.mkdirs()

        // To add timestamp, add this to the output below
        // import kotlinx.datetime.Instant
        // import kotlinx.datetime.toInstant
        // val buildTimestamp: Instant = "$buildTimestamp".toInstant()
        outputFile.writeText(
            """
// Generated file
package co.electriccoin.zcash.build

const val gitSha: String = "${inputs.properties[gitShaKey]}"
const val gitCommitCount: Int = ${inputs.properties[gitCommitCountKey]}
const val releaseNotesEn: String = "${inputs.properties[releaseNotesEn]}"
const val releaseNotesEs: String = "${inputs.properties[releaseNotesEs]}"
""".trimIndent()
        )
    }
}

kotlin {
    jvm()
    sourceSets {
        getByName("commonMain") {
            dependencies {
                kotlin.srcDir(generateBuildConfigTask)
                //api(libs.kotlinx.datetime)
            }
        }
        getByName("commonTest") {
            dependencies {
                implementation(kotlin("test"))
            }
        }
       getByName("jvmMain") {
            dependencies {
            }
        }
        getByName("jvmTest") {
            dependencies {
                implementation(kotlin("test"))
            }
        }
    }
}

/**
 * @return Current ISO 8601 timestamp.
 */
fun newIso8601Timestamp(): String {
    val formatter = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSSZ").apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }
    return formatter.format(Date())
}

fun fillInReleaseNotes(inputs: TaskInputs) {
    val gradleVersionName = project.property("ZCASH_VERSION_NAME").toString()

    val releaseNotesEnJson = ChangelogParser.getChangelogEntry(
        filePath = releaseNotesEnPath,
        versionNameFallback = gradleVersionName,
        languageTag = LanguageTag.English()
    ).toJsonString()

    inputs.property(releaseNotesEn, releaseNotesEnJson)

    val releaseNotesEsJson = ChangelogParser.getChangelogEntry(
        filePath = releaseNotesEsPath,
        versionNameFallback = gradleVersionName,
        languageTag = LanguageTag.Spanish()
    ).toJsonString()

    inputs.property(releaseNotesEs, releaseNotesEsJson)
}
