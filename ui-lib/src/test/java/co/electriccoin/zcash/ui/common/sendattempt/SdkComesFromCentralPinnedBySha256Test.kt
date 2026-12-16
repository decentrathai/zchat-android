package co.electriccoin.zcash.ui.common.sendattempt

import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * ZC-2209 (Fable review of fix/2131-fdroid at bdbece3a8; ZC-2058, W-183.1): nothing pinned the way the NU7 SDK reaches
 * the build. ZChat's own SDK build comes from Maven Central only, as io.github.decentrathai:<module>:3.0.0-nu7-zchat.3,
 * and gradle/verification-metadata.xml pins its files to the SHA-256 sums recorded at publishing
 * (~/zchat-evidence/nu7-sdk-build/c8-20261118/record/SHA256SUMS-central-3.0.0-nu7-zchat.3, deployment fb2eb4a9; the
 * sums are copied below because the evidence folder is not in the repo). A later edit could drop the file, a sum, the
 * exclusive repository or the refusal of the official SDK group and every other test would stay green.
 *
 * Wanted (read from the files):
 * - gradle/verification-metadata.xml exists and verifies metadata;
 * - every file of the record (the .aar, .module, .pom and -sources.jar of the four modules) is pinned with exactly the
 *   recorded sum, and nothing else of the group is pinned;
 * - the one trust rule leaves exactly io.github.decentrathai untrusted;
 * - the four modules come from an exclusiveContent block whose repositories are mavenCentral() and, only when
 *   ZCHAT_SDK_LOCAL_REPO is set, the local mirror;
 * - the local mirror is for test builds only: settings fails a release, bundle or publish task while it is set, the
 *   repo's gradle.properties never sets it, and settings hashes the mirror's files against the pins first (ZC-3085);
 * - a request for the official cash.z.ecc.android coordinates of a module fails the build.
 *
 * ZC-4068 (NU8 hotfix on 2.13.1, work/nu8-hotfix): the local-mirror plumbing of ZC-3080 (399399007d) and ZC-3085
 * (34930e0a4b) is ported onto 2.13.1 so a test build can read an NU8 SDK build before it is on Maven Central. The pin
 * is build 30 (.3 plus NU8 only), recorded from the fork's EXPECTED-SHA256SUMS at 3a901b67 (two clean builds).
 */
class SdkComesFromCentralPinnedBySha256Test {
    private val root: File get() = ChatResourceText.repoRoot
    private val metadataFile: File get() = File(root, "gradle/verification-metadata.xml")
    private val metadata: String by lazy { metadataFile.readText() }
    private val settings: String by lazy { File(root, "settings.gradle.kts").readText() }

    @Test
    fun `the verification metadata file exists and verifies metadata`() {
        assertTrue(metadataFile.isFile, "gradle/verification-metadata.xml is missing: the SDK files are not pinned")
        assertTrue("<verify-metadata>true</verify-metadata>" in metadata, "verification-metadata.xml must verify metadata")
    }

    @Test
    fun `every recorded file of the SDK build is pinned with its recorded sum`() {
        val pinned =
            Regex("""<artifact name="([^"]+)">\s*<sha256 value="([0-9a-f]{64})"""")
                .findAll(metadata)
                .associate { it.groupValues[1] to it.groupValues[2] }
        val missing = RECORDED.keys - pinned.keys
        assertEquals(emptySet(), missing, "recorded SDK files without a pin")
        val wrong = RECORDED.filter { (name, sum) -> pinned[name] != null && pinned[name] != sum }.keys
        assertEquals(emptySet(), wrong, "pins that differ from the recorded sums")
        assertEquals(emptySet(), pinned.keys - RECORDED.keys, "pins for files the record does not have")
        assertEquals(16, RECORDED.size, "fixture: 4 modules x (aar, module, pom, sources)")
    }

    @Test
    fun `the only untrusted group is ours`() {
        val trusts = Regex("""<trust\s[^>]*>""").findAll(metadata).map { it.value }.toList()
        assertEquals(1, trusts.size, "exactly one trust rule: $trusts")
        val pattern = Regex("""group="([^"]+)"""").find(trusts.single())!!.groupValues[1]
        assertTrue("""regex="true"""" in trusts.single(), "the trust rule must be a regex")
        val trusted = Regex(pattern)
        assertFalse(trusted.matches("io.github.decentrathai"), "our SDK group must not be trusted")
        for (group in listOf("cash.z.ecc.android", "io.github", "io.github.decentrathai.other", "androidx.core", "com.google")) {
            assertTrue(trusted.matches(group), "$group is outside the pin and stays trusted")
        }
    }

    @Test
    fun `the four SDK modules come from Maven Central, or the local mirror when one is named`() {
        val block = settings.substringAfter("exclusiveContent {", "")
        assertTrue(block.isNotEmpty(), "settings.gradle.kts has no exclusiveContent block for the SDK")
        val head = block.substringBefore("filter {")
        assertTrue("mavenCentral()" in head, "Maven Central is not an exclusive repository of the SDK")
        val repositories = Regex("""\bforRepositor(?:y|ies)\s*[({]""").findAll(head).count()
        assertEquals(1, repositories, "one forRepositories call names every SDK repository")
        assertTrue(
            Regex("""zchatSdkLocalRepo\?\.let""").containsMatchIn(head),
            "the local mirror must be added only when ZCHAT_SDK_LOCAL_REPO is set (zchatSdkLocalRepo?.let)",
        )
        assertFalse(Regex("""\bmavenLocal\(""").containsMatchIn(head), "mavenLocal() is never an SDK repository")
        assertTrue(
            "includeVersion(zchatSdkGroup, it, zchatSdkVersion)" in block.substringAfter("filter {").substringBefore("}"),
            "the exclusive filter must name our group, each module and ZCASH_SDK_VERSION",
        )
        assertTrue(Regex("""val zchatSdkGroup = "io\.github\.decentrathai"""").containsMatchIn(settings))
        for (module in listOf("zcash-android-sdk", "zcash-android-sdk-incubator", "zcash-android-backend", "lightwallet-client")) {
            assertTrue(
                "\"$module\"" in settings.substringAfter("val zchatSdkModules").substringBefore(")"),
                "$module is not in zchatSdkModules",
            )
        }
    }

    @Test
    fun `a local SDK mirror is allowed only for test builds`() {
        assertTrue(
            Regex("""val zchatSdkLocalRepo\s*=\s*providers\s*\.gradleProperty\("ZCHAT_SDK_LOCAL_REPO"\)""")
                .containsMatchIn(settings),
            "settings.gradle.kts must read the mirror from the ZCHAT_SDK_LOCAL_REPO Gradle property",
        )
        val guard = settings.substringAfter("if (zchatSdkLocalRepo != null) {", "")
        assertTrue(guard.isNotEmpty(), "no guard runs when ZCHAT_SDK_LOCAL_REPO is set")
        val body = guard.substringBefore("\n}\n")
        assertTrue("gradle.startParameter.taskNames" in body, "the guard must read the requested tasks")
        for (word in listOf("release", "bundle", "publish")) {
            assertTrue("\"$word\"" in body, "the guard must refuse $word tasks while the mirror is set")
        }
        assertTrue("throw GradleException(" in body, "a release build with the mirror set must fail")
        assertTrue(
            settings.indexOf("if (zchatSdkLocalRepo != null) {") < settings.indexOf("dependencyResolutionManagement {"),
            "the guard must run before the repositories are declared",
        )
        val properties = File(root, "gradle.properties").readText()
        val set = Regex("""(?m)^\s*ZCHAT_SDK_LOCAL_REPO\s*[=:]\s*(\S.*)$""").find(properties)
        assertEquals(null, set?.value, "gradle.properties must not name a local SDK mirror (test builds pass -P)")
    }

    @Test
    fun `the local mirror's files are hashed against the pins before Gradle reads them`() {
        // ZC-3085: Gradle's dependency verification did not catch a tampered .module in a file repository (FEE-15 lane,
        // 30 Nov: BUILD SUCCESSFUL), so settings.gradle.kts checks the mirror itself.
        val guard = settings.substringAfter("if (zchatSdkLocalRepo != null) {", "").substringBefore("\n}\n")
        assertTrue("gradle/verification-metadata.xml" in guard, "the mirror check must read the pins")
        assertTrue("MessageDigest.getInstance(\"SHA-256\")" in guard, "the mirror check must hash each file with SHA-256")
        assertTrue("zchatSdkModules.forEach" in guard, "every SDK module's version folder in the mirror is checked")
        assertTrue(
            Regex("""throw GradleException\([^)]*(?:pin|sum|SHA-256)""").containsMatchIn(guard),
            "a file whose sum differs or that has no pin must fail the build",
        )
    }

    @Test
    fun `the official SDK group is refused`() {
        assertTrue(Regex("""val officialSdkGroup = "cash\.z\.ecc\.android"""").containsMatchIn(settings))
        val rule = settings.substringAfter("resolutionStrategy.eachDependency {", "")
        assertTrue(rule.isNotEmpty(), "settings.gradle.kts has no eachDependency rule")
        val refusal = rule.substringAfter("if (requested.group == officialSdkGroup && requested.name in zchatSdkModules) {", "")
        assertTrue(refusal.isNotEmpty(), "no rule for the official group's SDK modules")
        assertTrue(refusal.trimStart().startsWith("throw GradleException("), "the official group's SDK modules must fail the build")
    }

    private companion object {
        infix fun String.sha256(sum: String) = this to sum

        const val V = "3.0.0-nu7-zchat.30"

        /**
         * ZC-4068 (NU8 hotfix on 2.13.1): build 30 is .3 plus NU8 only. Its record is the fork's
         * nu7-zchat/EXPECTED-SHA256SUMS at 3a901b67 (two clean builds that agreed): the .aar, .module, .pom and
         * -sources.jar of the four modules. No -javadoc.jar: publish_central.sh adds them (and may rewrite the .module
         * files) when the owner publishes, so these pins are re-read from Central before a release build.
         */
        val RECORDED =
            mapOf(
                "lightwallet-client-$V-sources.jar" sha256 "6ebb8d801e164ad69c1aa75d69565848d72cdb0345ca9bb6cf5e63a296afd699",
                "lightwallet-client-$V.aar" sha256 "ed940054f97e19b07a9dc245841682ce2367dde8f488593d36697ca6f7cc3e48",
                "lightwallet-client-$V.module" sha256 "bfdbaf7dbddf3fdf26b2abcf8850ea8ff1ec5f8d91159e5eabcab21697119abf",
                "lightwallet-client-$V.pom" sha256 "293d97952679b5abe36f81b08650e223309a5a1d57feece9e9ccb16dd28b6afd",
                "zcash-android-backend-$V-sources.jar" sha256 "0c84dd1819c7a0e1ee1a84e4d77e98403b1a5d1af948ec660b292665df91b810",
                "zcash-android-backend-$V.aar" sha256 "1fcb73334bf6369dc9a30244bc59633039bca4591ea35ccd705f01b0a6dea2f0",
                "zcash-android-backend-$V.module" sha256 "121bb8c4707c23a43c6de6915cf166a4d20edaa959737ba9616f104b806d3617",
                "zcash-android-backend-$V.pom" sha256 "13b90bed477f4e31422c430b547a1d73aa1df2c931fb0751d2114ece531b3aa2",
                "zcash-android-sdk-incubator-$V-sources.jar" sha256 "a08d949257f099bf3bc4088f4f498fdcbe89a40cfc236b0b7c1207ecfcec6a94",
                "zcash-android-sdk-incubator-$V.aar" sha256 "b6bf79989daf11c69ee716912d3bc431013daf6b1184147904f9ffd4709ef79c",
                "zcash-android-sdk-incubator-$V.module" sha256 "4355db96ea3c06542d3c5ebc817b96cc23889e9870dc8edf79b83bd7623e0409",
                "zcash-android-sdk-incubator-$V.pom" sha256 "7512fe77b7ff12466fac6c3fa71864339a4992032c7c7f09751eda7d7af8970b",
                "zcash-android-sdk-$V-sources.jar" sha256 "7d551b7fa999f0ac613d8729d623a1226ac70aff1301bcf9dfb9a003ef7809e6",
                "zcash-android-sdk-$V.aar" sha256 "aaa5441cdbabfbcbae34f3c540a4a16f58161382b352ce00f6635a30e5a00082",
                "zcash-android-sdk-$V.module" sha256 "f25a0d9b73d6c5e90714d5c7953ba895e8e54239d27ee9ec8daba8f26eff2a17",
                "zcash-android-sdk-$V.pom" sha256 "45f6e4757bee1d7b94ccabadcb6149df92210c19fa014297f35fc61e744d204c",
            )
    }
}
