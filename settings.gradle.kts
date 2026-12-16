enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

pluginManagement {
    // Override the R8/D8 version bundled with AGP 8.9.0 (R8 8.9.27). That R8 cannot parse the
    // project's Kotlin 2.3.x metadata; while dexing the release variant D8 logs "newer version of
    // kotlin than R8" thousands of times and the accumulated diagnostics exhaust the heap (OOM).
    // R8 8.13.19 understands Kotlin 2.3 metadata. It is the same major (8.x) as AGP 8.9.0, so it is
    // forward-compatible with this AGP. See https://r8.googlesource.com/r8 ("Overriding the R8 version").
    buildscript {
        repositories {
            // ZC-2058: Google's Maven repository serves R8 8.13.19 itself; the storage.googleapis.com R8 bucket that
            // F-Droid's scanner flags is not needed.
            google {
                content { includeModule("com.android.tools", "r8") }
            }
        }
        dependencies {
            classpath("com.android.tools:r8:8.13.19")
        }
    }
    repositories {
        val isRepoRestrictionEnabled = true

        val googleGroups = listOf(
            "androidx.navigation",
            "com.android",
            "com.google.testing.platform"
        )
        val googleRegexes = listOf(
            "androidx\\..*",
            "com\\.android(\\.|\\:).*"
        )
        val wtfGroups = listOf("wtf.emulator")

        mavenCentral {
            if (isRepoRestrictionEnabled) {
                content {
                    wtfGroups.forEach {
                        includeGroup(it)
                    }
                }
            }
        }
        google {
            if (isRepoRestrictionEnabled) {
                content {
                    googleGroups.forEach {
                        includeGroup(it)
                    }
                    googleRegexes.forEach {
                        includeGroupByRegex(it)
                    }
                }
            }
        }
        gradlePluginPortal {
            if (isRepoRestrictionEnabled) {
                content {
                    (wtfGroups + googleGroups).forEach {
                        excludeGroup(it)
                    }
                    googleRegexes.forEach {
                        excludeGroupByRegex(it)
                    }
                }
            }
        }
    }

    plugins {
        val androidGradlePluginVersion = extra["ANDROID_GRADLE_PLUGIN_VERSION"].toString()
        val kotlinVersion = extra["KOTLIN_VERSION"].toString()

        id("com.android.application") version (androidGradlePluginVersion) apply false
        id("com.android.library") version (androidGradlePluginVersion) apply false
        id("com.android.test") version (androidGradlePluginVersion) apply false
        id("com.github.ben-manes.versions") version (extra["GRADLE_VERSIONS_PLUGIN_VERSION"].toString()) apply false
        id("com.osacky.fulladle") version (extra["FULLADLE_VERSION"].toString()) apply false
        id("org.jetbrains.kotlinx.kover") version (extra["KOVER_VERSION"].toString()) apply false
        id("org.jetbrains.kotlin.plugin.compose") version (kotlinVersion) apply (false)
        id("wtf.emulator.gradle") version (extra["EMULATOR_WTF_GRADLE_PLUGIN_VERSION"].toString()) apply false
        kotlin("android") version (kotlinVersion) apply false
        kotlin("jvm") version (kotlinVersion) apply false
        kotlin("multiplatform") version (kotlinVersion) apply false
        kotlin("plugin.serialization") version (kotlinVersion) apply false
    }
}

// ZC-1554 (W-130, 6 Nov 2026): NU7 is live on mainnet and the official Zcash Android SDK ended at 4.0.0 without it.
// ZChat ships our own build of the official MIT SDK on the stable NU7 crates (ZCASH_SDK_VERSION, "3.0.0-nu7-zchat.N").
// ZC-2058 (W-183.1, F-Droid B1): that build is public (github.com/decentrathai/zcash-android-wallet-sdk-nu7, tag
// v3.0.0-nu7-zchat.3) and on Maven Central as io.github.decentrathai:<module>:3.0.0-nu7-zchat.3. The four SDK modules
// come at exactly that version from Maven Central (exclusiveContent below; ZC-3080, ported for ZC-4068: plus, for test
// builds only, the local mirror ZCHAT_SDK_LOCAL_REPO), and their files are pinned by SHA-256 in
// gradle/verification-metadata.xml to the recorded sums. kotlin-bip39 keeps its own coordinates
// (cash.z.ecc.android, Maven Central). The official SDK's coordinates (cash.z.ecc.android:<module>) are refused at any
// version: a build that resolved the official 3.0.0 would compile, pass the tests and not send.
val zchatSdkGroup = "io.github.decentrathai"
val officialSdkGroup = "cash.z.ecc.android"
val zchatSdkModules =
    listOf("zcash-android-sdk", "zcash-android-sdk-incubator", "zcash-android-backend", "lightwallet-client")
val zchatSdkVersion = extra["ZCASH_SDK_VERSION"].toString()
// ZC-1560: builds .1 and .2 (October, pre-release crates) know only the testnet NU7 height; .3 is the first with mainnet
// NU7 at 3,543,405.
val zchatSdkMinBuild = 3
// ZC-4068 (NU8 hotfix on the 2.13.1 line): from mainnet block 3,685,000 every build below NU8 signs under NU7 and nodes
// refuse its sends. This line takes exactly build 30 (.3 plus NU8 only): .4 to .7 also carry the ZIP 2009 fee rule, the
// SDK's own Tor lightwalletd calls and own full fetch, which the 2.13.1 app was never changed or tested for.
val zchatSdkRequiredBuild = 30
val zchatSdkBuild = Regex("""-nu7-zchat\.(\d+)$""").find(zchatSdkVersion)?.groupValues?.get(1)?.toIntOrNull()
if (zchatSdkBuild == null || zchatSdkBuild < zchatSdkMinBuild) {
    throw GradleException(
        "ZCASH_SDK_VERSION is $zchatSdkVersion: since NU7 (ZC-1554) only our NU7 build of the SDK with the mainnet " +
            "height can send; set it to 3.0.0-nu7-zchat.N with N >= $zchatSdkMinBuild"
    )
}
if (zchatSdkBuild != zchatSdkRequiredBuild) {
    throw GradleException(
        "ZCASH_SDK_VERSION is $zchatSdkVersion: the 2.13.1 line (NU8 hotfix, ZC-4068) takes exactly " +
            "3.0.0-nu7-zchat.$zchatSdkRequiredBuild (.3 plus NU8 only)"
    )
}
// Our version name sorts BELOW the official one for Gradle ("3.0.0-nu7-zchat.30" < "3.0.0"): a request for another
// version of one of the four modules, or for the official coordinates, fails the build instead of quietly resolving
// the official SDK or a mix of two builds.
gradle.allprojects {
    configurations.configureEach {
        resolutionStrategy.eachDependency {
            if (requested.group == officialSdkGroup && requested.name in zchatSdkModules) {
                throw GradleException(
                    "${requested.group}:${requested.name}:${requested.version} is the official Zcash SDK, which cannot " +
                        "send since NU7; ZChat uses $zchatSdkGroup:${requested.name}:$zchatSdkVersion"
                )
            }
            if (requested.group == zchatSdkGroup &&
                requested.name in zchatSdkModules &&
                requested.version != zchatSdkVersion
            ) {
                throw GradleException(
                    "The Zcash SDK is $zchatSdkVersion, but ${requested.group}:${requested.name} is asked for at " +
                        "version ${requested.version}: Gradle would resolve a mix of two SDK builds"
                )
            }
        }
    }
}

// ZC-3080 (FEE-15), ported onto 2.13.1 for the ZC-4068 NU8 hotfix: before the owner publishes a new SDK build to Maven
// Central, a test build can read it from a local Maven folder: -PZCHAT_SDK_LOCAL_REPO=<absolute path>. The folder is
// one more repository of the SDK's exclusiveContent block below (our four modules at ZCASH_SDK_VERSION only; Maven
// Central stays, mavenLocal never), and its files are checked here against the SHA-256 pins of
// gradle/verification-metadata.xml (ZC-3085: Gradle itself did not). A release, bundle or publish task (or a bare
// assemble/build, which includes release) fails while it is set. Review round 2 (Fable F4): decided on the RESOLVED
// task graph, so an aggregate (assembleZcashmainnetFoss) or an abbreviation that reaches a release task fails as well;
// `--tests` filters are not tasks. Nothing on this line's release gate checks for the mirror: the guard is the check.
val zchatSdkLocalRepo = providers.gradleProperty("ZCHAT_SDK_LOCAL_REPO").orNull?.trim()?.takeIf { it.isNotEmpty() }
if (zchatSdkLocalRepo != null) {
    val refusedWords = listOf("release", "bundle", "publish")
    fun refuseMirrorFor(tasks: List<String>) {
        if (tasks.isNotEmpty()) {
            throw GradleException(
                "ZCHAT_SDK_LOCAL_REPO is set: the SDK may come from the local folder $zchatSdkLocalRepo, which is for " +
                    "test builds only; ${tasks.take(5)} would build a release (${refusedWords.joinToString()} tasks). Release builds " +
                    "take the SDK from Maven Central."
            )
        }
    }
    // A bare assemble or build, refused before anything is configured.
    refuseMirrorFor(gradle.startParameter.taskNames.filter { it.substringAfterLast(':') in listOf("assemble", "build") })
    // Every task the request resolved to, aggregates and abbreviations included, decided by one predicate (GPT r2 items
    // 4 and 5): a task of a release variant (its name holds "release"), every publish task (a publishDebug… one too), and
    // a bundle task of no debug variant (a library's own bundleDebugAar and bundleLibCompileToJarDebug stay test-build
    // tasks). SdkLocalMirrorGuardReadsTaskGraphTest exercises this regex on the task names.
    val zchatMirrorRefusedTask = Regex("""(?i:.*release.*)|publish.*|bundle(?!.*Debug).*""")
    gradle.taskGraph.whenReady {
        refuseMirrorFor(allTasks.filter { zchatMirrorRefusedTask.matches(it.name) }.map { it.path })
    }
    if (!File(zchatSdkLocalRepo).isAbsolute || !File(zchatSdkLocalRepo).isDirectory) {
        throw GradleException("ZCHAT_SDK_LOCAL_REPO must name an existing folder by its absolute path: $zchatSdkLocalRepo")
    }
    // ZC-3085: Gradle's dependency verification did not check the files of this file repository (a tampered .module
    // passed on 30 Nov), so every file of our modules' version folders is hashed here against the same pins first.
    val pinnedSums =
        Regex("""<artifact name="([^"]+)">\s*<sha256 value="([0-9a-f]{64})"""")
            .findAll(File(rootDir, "gradle/verification-metadata.xml").readText())
            .associate { it.groupValues[1] to it.groupValues[2] }
    zchatSdkModules.forEach { module ->
        val folder = File(zchatSdkLocalRepo, "${zchatSdkGroup.replace('.', '/')}/$module/$zchatSdkVersion")
        val files = folder.listFiles().orEmpty().filter { it.isFile }
        if (files.isEmpty()) {
            throw GradleException(
                "ZCHAT_SDK_LOCAL_REPO has no files for $module $zchatSdkVersion to check against a pinned sum: $folder"
            )
        }
        files.forEach { file ->
            val want =
                pinnedSums[file.name] ?: throw GradleException(
                    "ZCHAT_SDK_LOCAL_REPO holds ${file.name}, which has no pin in gradle/verification-metadata.xml"
                )
            val got =
                java.security.MessageDigest.getInstance("SHA-256").digest(file.readBytes())
                    .joinToString("") { "%02x".format(it) }
            if (got != want) {
                throw GradleException(
                    "ZCHAT_SDK_LOCAL_REPO: ${file.name} does not match its pinned SHA-256 sum in " +
                        "gradle/verification-metadata.xml; the mirror is refused"
                )
            }
        }
    }
    logger.lifecycle(
        "ZCHAT_SDK_LOCAL_REPO: the SDK may come from the local mirror $zchatSdkLocalRepo (test builds only; the SHA-256 " +
            "pins of gradle/verification-metadata.xml apply)"
    )
}

dependencyResolutionManagement {
    @Suppress("UnstableApiUsage")
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)

    @Suppress("UnstableApiUsage")
    repositories {
        val isRepoRestrictionEnabled = true
        // ZC-1554 / ZC-2058: the four SDK modules at ZCASH_SDK_VERSION from Maven Central only (see above); ZC-3080: the
        // local mirror first when ZCHAT_SDK_LOCAL_REPO names one (test builds only).
        exclusiveContent {
            forRepositories(
                *listOfNotNull(
                    zchatSdkLocalRepo?.let { path ->
                        maven {
                            name = "zchatSdkLocalMirror"
                            url = File(path).toURI()
                        }
                    },
                    mavenCentral(),
                ).toTypedArray()
            )
            filter {
                zchatSdkModules.forEach { includeVersion(zchatSdkGroup, it, zchatSdkVersion) }
            }
        }

        val googleGroups = listOf(
            "androidx.benchmark",
            "androidx.navigation",
            "com.android",
            "com.google.android.apps.common.testing.accessibility.framework",
            "com.google.android.datatransport",
            "com.google.android.gms",
            "com.google.android.material",
            "com.google.android.odml",
            "com.google.android.play",
            "com.google.firebase",
            "com.google.mlkit",
            "com.google.testing.platform",
        )
        val googleRegexes = listOf(
            "androidx\\..*",
            "com\\.android(\\.|\\:).*",
        )
        val wtfGroups = listOf("wtf.emulator")

        google {
            if (isRepoRestrictionEnabled) {
                content {
                    googleGroups.forEach {
                        includeGroup(it)
                    }
                    googleRegexes.forEach {
                        includeGroupByRegex(it)
                    }
                }
            }
        }
        mavenCentral {
            if (isRepoRestrictionEnabled) {
                content {
                    (wtfGroups + googleGroups).forEach {
                        excludeGroup(it)
                    }
                    googleRegexes.forEach {
                        excludeGroupByRegex(it)
                    }
                }
            }
        }
        // ZC-2058: the two Sonatype snapshot repositories are gone: the SDK modules are releases on Maven Central
        // (above) and so is kotlin-bip39, so no snapshot was ever resolved.
        // start wtf maven
        maven("https://maven.emulator.wtf/releases/") {
            if (isRepoRestrictionEnabled) {
                content {
                    includeGroup("wtf.emulator")
                }
            }
        }
        // end wtf maven
        // JitPack serves only com.github.* coordinates. Restrict it to that group space so it can
        // never be consulted for — or silently substitute — any other dependency (supply-chain
        // hardening; audit INFO-001). The only JitPack library here is com.github.KeystoneHQ:*.
        maven("https://jitpack.io") {
            content { includeGroupByRegex("com\\.github\\..*") }
        }
    }

    @Suppress("MaxLineLength")
    versionCatalogs {
        create("libs") {
            val accompanistPermissionsVersion = extra["ACCOMPANIST_PERMISSIONS_VERSION"].toString()
            val androidxActivityVersion = extra["ANDROIDX_ACTIVITY_VERSION"].toString()
            val androidxAnnotationVersion = extra["ANDROIDX_ANNOTATION_VERSION"].toString()
            val androidxBiometricVersion = extra["ANDROIDX_BIOMETRIC_VERSION"].toString()
            val androidxCameraVersion = extra["ANDROIDX_CAMERA_VERSION"].toString()
            val androidxComposeCompilerVersion = extra["ANDROIDX_COMPOSE_COMPILER_VERSION"].toString()
            val androidxComposeMaterial3Version = extra["ANDROIDX_COMPOSE_MATERIAL3_VERSION"].toString()
            val androidxComposeMaterialIconsVersion = extra["ANDROIDX_COMPOSE_MATERIAL_ICONS_VERSION"].toString()
            val androidxComposeVersion = extra["ANDROIDX_COMPOSE_VERSION"].toString()
            val androidxConstraintLayoutVersion = extra["ANDROIDX_CONSTRAINTLAYOUT_VERSION"].toString()
            val androidxCoreVersion = extra["ANDROIDX_CORE_VERSION"].toString()
            val androidxEspressoVersion = extra["ANDROIDX_ESPRESSO_VERSION"].toString()
            val androidxLifecycleVersion = extra["ANDROIDX_LIFECYCLE_VERSION"].toString()
            val androidxFragmentVersion = extra["ANDROIDX_FRAGMENT_VERSION"].toString()
            val androidxNavigationComposeVersion = extra["ANDROIDX_NAVIGATION_COMPOSE_VERSION"].toString()
            val androidxProfileInstallerVersion = extra["ANDROIDX_PROFILE_INSTALLER_VERSION"].toString()
            val androidxSecurityCryptoVersion = extra["ANDROIDX_SECURITY_CRYPTO_VERSION"].toString()
            val androidxSplashScreenVersion = extra["ANDROIDX_SPLASH_SCREEN_VERSION"].toString()
            val androidxStartupVersion = extra["ANDROIDX_STARTUP_VERSION"].toString()
            val androidxTestCoreVersion = extra["ANDROIDX_TEST_CORE_VERSION"].toString()
            val androidxTestJunitVersion = extra["ANDROIDX_TEST_JUNIT_VERSION"].toString()
            val androidxTestMacrobenchmarkVersion = extra["ANDROIDX_TEST_MACROBENCHMARK_VERSION"].toString()
            val androidxTestOrchestratorVersion = extra["ANDROIDX_TEST_ORCHESTRATOR_VERSION"].toString()
            val androidxTestServices = extra["ANDROIDX_TEST_SERVICE_VERSION"].toString()
            val androidxTestRunnerVersion = extra["ANDROIDX_TEST_RUNNER_VERSION"].toString()
            val androidxUiAutomatorVersion = extra["ANDROIDX_UI_AUTOMATOR_VERSION"].toString()
            val androidxWorkManagerVersion = extra["ANDROIDX_WORK_MANAGER_VERSION"].toString()
            val androidxBrowserVersion = extra["ANDROIDX_BROWSER_VERSION"].toString()
            val coreLibraryDesugaringVersion = extra["CORE_LIBRARY_DESUGARING_VERSION"].toString()
            val flankVersion = extra["FLANK_VERSION"].toString()
            val jacocoVersion = extra["JACOCO_VERSION"].toString()
            val javaVersion = extra["ANDROID_JVM_TARGET"].toString()
            val kotlinVersion = extra["KOTLIN_VERSION"].toString()
            val kotlinxDateTimeVersion = extra["KOTLINX_DATETIME_VERSION"].toString()
            val kotlinxCoroutinesVersion = extra["KOTLINX_COROUTINES_VERSION"].toString()
            val kotlinxImmutableCollectionsVersion = extra["KOTLINX_IMMUTABLE_COLLECTIONS_VERSION"].toString()
            val kotlinxSerializableJsonVersion = extra["KOTLINX_SERIALIZABLE_JSON_VERSION"].toString()
            val lottieVersion = extra["LOTTIE_VERSION"].toString()
            val markdownVersion = extra["MARKDOWN_VERSION"].toString()
            val tinkVersion = extra["TINK_VERSION"].toString()
            val zcashBip39Version = extra["ZCASH_BIP39_VERSION"].toString()
            val zcashSdkVersion = extra["ZCASH_SDK_VERSION"].toString()
            val zip321Version = extra["ZIP_321_VERSION"].toString()
            val zxingVersion = extra["ZXING_VERSION"].toString()
            val koinVersion = extra["KOIN_VERSION"].toString()
            val keystoneVersion = extra["KEYSTONE_VERSION"].toString()
            val shimmerVersion = extra["SHIMMER_VERSION"].toString()
            val ktorVersion = extra["KTOR_VERSION"].toString()
            val hazeVersion = extra["HAZE_VERSION"].toString()
            val secp256k1Version = extra["SECP256K1_KMP_VERSION"].toString()

            // Standalone versions
            version("flank", flankVersion)
            version("jacoco", jacocoVersion)
            version("java", javaVersion)

            // Aliases
            library("accompanist-permissions", "com.google.accompanist:accompanist-permissions:$accompanistPermissionsVersion")
            library("androidx-activity", "androidx.activity:activity-ktx:$androidxActivityVersion")
            library("androidx-activity-compose", "androidx.activity:activity-compose:$androidxActivityVersion")
            library("androidx-annotation", "androidx.annotation:annotation:$androidxAnnotationVersion")
            library("androidx-biometric", "androidx.biometric:biometric:$androidxBiometricVersion")
            library("androidx-biometric-ktx", "androidx.biometric:biometric-ktx:$androidxBiometricVersion")
            library("androidx-camera", "androidx.camera:camera-camera2:$androidxCameraVersion")
            library("androidx-camera-lifecycle", "androidx.camera:camera-lifecycle:$androidxCameraVersion")
            library("androidx-camera-view", "androidx.camera:camera-view:$androidxCameraVersion")
            library("androidx-compose-foundation", "androidx.compose.foundation:foundation:$androidxComposeVersion")
            library("androidx-compose-material3", "androidx.compose.material3:material3:$androidxComposeMaterial3Version")
            library("androidx-compose-material-icons-core", "androidx.compose.material:material-icons-core:$androidxComposeMaterialIconsVersion")
            library("androidx-compose-material-icons-extended", "androidx.compose.material:material-icons-extended:$androidxComposeMaterialIconsVersion")
            library("androidx-compose-tooling", "androidx.compose.ui:ui-tooling:$androidxComposeVersion")
            library("androidx-compose-ui", "androidx.compose.ui:ui:$androidxComposeVersion")
            library("androidx-compose-ui-fonts", "androidx.compose.ui:ui-text-google-fonts:$androidxComposeVersion")
            library("androidx-compose-compiler", "androidx.compose.compiler:compiler:$androidxComposeCompilerVersion")
            library("androidx-core", "androidx.core:core-ktx:$androidxCoreVersion")
            library("androidx-constraintlayout", "androidx.constraintlayout:constraintlayout-compose:$androidxConstraintLayoutVersion")
            library("androidx-fragment", "androidx.fragment:fragment:$androidxFragmentVersion")
            library("androidx-fragment-compose", "androidx.fragment:fragment-compose:$androidxFragmentVersion")
            library("androidx-lifecycle-livedata", "androidx.lifecycle:lifecycle-livedata-ktx:$androidxLifecycleVersion")
            library("androidx-lifecycle-compose", "androidx.lifecycle:lifecycle-runtime-compose:$androidxLifecycleVersion")
            library("androidx-lifecycle-process", "androidx.lifecycle:lifecycle-process:$androidxLifecycleVersion")
            library("androidx-navigation-compose", "androidx.navigation:navigation-compose:$androidxNavigationComposeVersion")
            library("androidx-profileinstaller", "androidx.profileinstaller:profileinstaller:$androidxProfileInstallerVersion")
            library("androidx-security-crypto", "androidx.security:security-crypto-ktx:$androidxSecurityCryptoVersion")
            library("androidx-splash", "androidx.core:core-splashscreen:$androidxSplashScreenVersion")
            library("androidx-startup", "androidx.startup:startup-runtime:$androidxStartupVersion")
            library("androidx-viewmodel-compose", "androidx.lifecycle:lifecycle-viewmodel-compose:$androidxLifecycleVersion")
            library("androidx-workmanager", "androidx.work:work-runtime-ktx:$androidxWorkManagerVersion")
            library("androidx-browser", "androidx.browser:browser:$androidxBrowserVersion")
            library("desugaring", "com.android.tools:desugar_jdk_libs:$coreLibraryDesugaringVersion")
            library("kotlin-stdlib", "org.jetbrains.kotlin:kotlin-stdlib-jdk8:$kotlinVersion")
            library("kotlin-reflect", "org.jetbrains.kotlin:kotlin-reflect:$kotlinVersion")
            library("kotlin-test", "org.jetbrains.kotlin:kotlin-test:$kotlinVersion")
            library("kotlinx-coroutines-android", "org.jetbrains.kotlinx:kotlinx-coroutines-android:$kotlinxCoroutinesVersion")
            library("kotlinx-coroutines-core", "org.jetbrains.kotlinx:kotlinx-coroutines-core:$kotlinxCoroutinesVersion")
            library("kotlinx-coroutines-guava", "org.jetbrains.kotlinx:kotlinx-coroutines-guava:$kotlinxCoroutinesVersion")
            library("kotlinx-datetime", "org.jetbrains.kotlinx:kotlinx-datetime:$kotlinxDateTimeVersion")
            library("kotlinx-immutable", "org.jetbrains.kotlinx:kotlinx-collections-immutable:$kotlinxImmutableCollectionsVersion")
            library("kotlinx-serializable-json", "org.jetbrains.kotlinx:kotlinx-serialization-json:$kotlinxSerializableJsonVersion")
            library("lottie", "com.airbnb.android:lottie-compose:$lottieVersion")
            library("markdown", "org.jetbrains:markdown:$markdownVersion")
            library("tink", "com.google.crypto.tink:tink-android:$tinkVersion")
            library("zcash-sdk", "io.github.decentrathai:zcash-android-sdk:$zcashSdkVersion")
            library("zcash-sdk-incubator", "io.github.decentrathai:zcash-android-sdk-incubator:$zcashSdkVersion")
            library("zcash-bip39", "cash.z.ecc.android:kotlin-bip39:$zcashBip39Version")
            library("zip321", "org.zecdev:zip321:$zip321Version")
            library("zxing", "com.google.zxing:core:$zxingVersion")
            library("zxing-cpp", "io.github.zxing-cpp:android:3.0.2")
            library("koin", "io.insert-koin:koin-android:$koinVersion")
            library("koin-compose", "io.insert-koin:koin-androidx-compose:$koinVersion")
            library("keystone", "com.github.KeystoneHQ:keystone-sdk-android:$keystoneVersion")
            library("compose-shimmer", "com.valentinilk.shimmer:compose-shimmer:$shimmerVersion")
            library("haze", "dev.chrisbanes.haze:haze:$hazeVersion")
            library("haze-materials", "dev.chrisbanes.haze:haze-materials:$hazeVersion")
            library("ktor-core", "io.ktor:ktor-client-core:$ktorVersion")
            library("ktor-okhttp", "io.ktor:ktor-client-okhttp:$ktorVersion")
            library("ktor-negotiation", "io.ktor:ktor-client-content-negotiation:$ktorVersion")
            library("ktor-json", "io.ktor:ktor-serialization-kotlinx-json:$ktorVersion")
            library("ktor-logging", "io.ktor:ktor-client-logging:$ktorVersion")
            library("secp256k1-kmp", "fr.acinq.secp256k1:secp256k1-kmp:$secp256k1Version")
            library("secp256k1-kmp-jni-android", "fr.acinq.secp256k1:secp256k1-kmp-jni-android:$secp256k1Version")
            library("secp256k1-kmp-jni-jvm", "fr.acinq.secp256k1:secp256k1-kmp-jni-jvm:$secp256k1Version")

            // Test libraries
            library("androidx-compose-test-junit", "androidx.compose.ui:ui-test-junit4:$androidxComposeVersion")
            library("androidx-compose-test-manifest", "androidx.compose.ui:ui-test-manifest:$androidxComposeVersion")
            // Cannot use espresso-contrib, because it causes a build failure
            //alias("androidx-espresso-contrib", "androidx.test.espresso:espresso-contrib:$androidxEspressoVersion")
            library("androidx-espresso-core", "androidx.test.espresso:espresso-core:$androidxEspressoVersion")
            library("androidx-espresso-intents", "androidx.test.espresso:espresso-intents:$androidxEspressoVersion")
            library("androidx-test-core", "androidx.test:core-ktx:$androidxTestCoreVersion")
            library("androidx-test-junit", "androidx.test.ext:junit-ktx:$androidxTestJunitVersion")
            library("androidx-test-macrobenchmark", "androidx.benchmark:benchmark-macro-junit4:$androidxTestMacrobenchmarkVersion")
            library("androidx-test-orchestrator", "androidx.test:orchestrator:$androidxTestOrchestratorVersion")
            library("androidx-test-runner", "androidx.test:runner:$androidxTestRunnerVersion")
            library("androidx-test-services","androidx.test.services:test-services:$androidxTestServices")
            library("androidx-uiAutomator", "androidx.test.uiautomator:uiautomator:$androidxUiAutomatorVersion")
            library("kotlinx-coroutines-test", "org.jetbrains.kotlinx:kotlinx-coroutines-test:$kotlinxCoroutinesVersion")
            // Bundles
            bundle(
                "androidx-biometric",
                listOf(
                    "androidx-biometric",
                    "androidx-biometric-ktx",
                )
            )
            bundle(
                "androidx-camera",
                listOf(
                    "androidx-camera",
                    "androidx-camera-lifecycle",
                    "androidx-camera-view"
                )
            )
            bundle(
                "androidx-compose-core",
                listOf(
                    "androidx-compose-foundation",
                    "androidx-compose-material3",
                    "androidx-compose-tooling",
                    "androidx-compose-ui",
                    "androidx-compose-ui-fonts"
                )
            )
            bundle(
                "androidx-compose-extended",
                listOf(
                    "androidx-activity-compose",
                    "androidx-compose-material-icons-core",
                    "androidx-compose-material-icons-extended",
                    "androidx-lifecycle-compose",
                    "androidx-navigation-compose",
                    "androidx-viewmodel-compose"
                )
            )
            bundle(
                "androidx-test",
                listOf(
                    "androidx-espresso-core",
                    "androidx-espresso-intents",
                    "androidx-test-core",
                    "androidx-test-junit",
                    "androidx-test-orchestrator",
                    "androidx-test-runner"
                )
            )
            bundle(
                "koin",
                listOf(
                    "koin",
                    "koin-compose",
                )
            )
        }
    }
}

rootProject.name = "zchat-android"

includeBuild("build-conventions-secant")

include("app")
include("build-info-lib")
include("configuration-api-lib")
include("configuration-impl-android-lib")
include("crash-lib")
include("crash-android-lib")
include("preference-api-lib")
include("preference-impl-android-lib")
include("sdk-ext-lib")
include("spackle-lib")
include("spackle-android-lib")
include("test-lib")
include("ui-benchmark-test")
include("ui-design-lib")
include("ui-integration-test")
include("ui-lib")
include("ui-screenshot-test")

val zcashSdkIncludedBuildPath = extra["SDK_INCLUDED_BUILD_PATH"].toString()

if (zcashSdkIncludedBuildPath.isNotEmpty()) {
    logger.lifecycle("The SDK will be used from $zcashSdkIncludedBuildPath instead of Maven Central.")
    includeBuild(zcashSdkIncludedBuildPath) {
        dependencySubstitution {
            substitute(module("io.github.decentrathai:zcash-android-sdk")).using(project(":sdk-lib"))
            substitute(module("io.github.decentrathai:zcash-android-sdk-incubator")).using(project(":sdk-incubator-lib"))
        }
    }
}

val bip39IncludedBuildPath = extra["BIP_39_INCLUDED_BUILD_PATH"].toString()

if (bip39IncludedBuildPath.isNotEmpty()) {
    logger.lifecycle("BIP-39 will be used from $bip39IncludedBuildPath instead of Maven Central.")
    includeBuild(bip39IncludedBuildPath) {
        dependencySubstitution {
            substitute(module("cash.z.ecc.android:kotlin-bip39")).using(project(":bip39-lib"))
        }
    }
}
