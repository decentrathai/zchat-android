import com.android.build.api.variant.BuildConfigField
import com.android.build.api.variant.FilterConfiguration
import model.BuildType
import model.DistributionDimension
import model.NetworkDimension
import java.util.Locale

plugins {
    id("com.android.application")
    kotlin("android")
    id("secant.android-build-conventions")
    id("com.osacky.fladle")
    id("wtf.emulator.gradle")
    id("secant.emulator-wtf-conventions")
    id("publish.secant.publish-conventions")
}

val packageName = project.property("ZCASH_RELEASE_PACKAGE_NAME").toString()

// ZC-2203 (owner W-186): only the Google Play build, zcashmainnetStoreRelease, is published as io.zchat. Its
// ShareFileProvider authority (app/src/zcashmainnetStoreRelease/AndroidManifest.xml) follows that package.
val zchatPlayPackageName = project.property("ZCHAT_PLAY_PACKAGE_NAME").toString()

// ZC-2058 (F-Droid audit B2, owner W-167.4): release builds also produce one APK per phone ABI for IzzyOnDroid and
// F-Droid. ZC-2078 (decided 17 Nov 2026): every APK uses one x10 versionCode scheme, so no install can be stranded on
// a code a later APK of another kind could not update (F-Droid's "VercodeOperation: 10 * %c + n"):
//   universal APK    = ZCASH_VERSION_CODE * 10 + 0   (e.g. 213010 for 2.13.1; website, GitHub, in-app updater)
//   armeabi-v7a APK  = ZCASH_VERSION_CODE * 10 + 1   (e.g. 213011)
//   arm64-v8a APK    = ZCASH_VERSION_CODE * 10 + 2   (e.g. 213012)
// ZCASH_VERSION_CODE stays the plain base (21301 for 2.13.1). 2.13.0 (21300) was the last release on the old scheme;
// every x10 code is above it and above 2.12.4's 21204, so both still get the update prompt. The /app/version document
// and the release checks must carry the x10 code of the APK they name. Splits are on only when a release task is
// requested (debug APKs stay one universal file); -PZCHAT_ABI_SPLITS=true/false overrides. ZC-2218: a requested
// bundle task (bundle..., or the bundle-derived package...UniversalApk) keeps them off: an app bundle carries every
// ABI itself, and with splits on its PreBundle step failed ("Sequence contains more than one matching element").
val zchatUniversalVersionDigit = 0
val zchatAbiVersionDigits = mapOf("armeabi-v7a" to 1, "arm64-v8a" to 2)
// ZC-2265: the Google Play build (zcashmainnetStoreRelease, package io.zchat) takes its own digit in the x10 scheme.
// Play's first io.zchat upload used 213010 and Play never accepts a code twice. ZC-2281: 213013 is used on Play too,
// so the digit is 4 (213014 for 2.13.1). io.zchat is a separate package from xyz.zsend.zchat.foss, so the foss APKs
// keep 0 / 1 / 2 and no update path changes.
val zchatPlayVariantName = "zcashmainnetStoreRelease"
val zchatPlayVersionDigit = 4
val zchatRequestedTasks: List<String> = gradle.startParameter.taskNames
val zchatAbiSplitsEnabled: Boolean =
    project.findProperty("ZCHAT_ABI_SPLITS")?.toString()?.toBoolean()
        ?: (
            zchatRequestedTasks.any { it.contains("Release", ignoreCase = true) } &&
                zchatRequestedTasks.none { it.contains("bundle", ignoreCase = true) } &&
                zchatRequestedTasks.none { it.contains("UniversalApk", ignoreCase = true) }
        )

val testnetNetworkName = "Testnet"

android {
    namespace = "co.electriccoin.zcash.app"

    defaultConfig {
        applicationId = packageName

        // If Google Play deployment is triggered, then these are placeholders which are overwritten
        // when the deployment runs
        versionCode = project.property("ZCASH_VERSION_CODE").toString().toInt()
        versionName = project.property("ZCASH_VERSION_NAME").toString()

        if (project.property("IS_USE_TEST_ORCHESTRATOR").toString().toBoolean()) {
            testInstrumentationRunnerArguments["clearPackageData"] = "true"
        }

        testInstrumentationRunner = "co.electriccoin.zcash.test.ZcashUiTestRunner"
    }

    if (project.property("IS_USE_TEST_ORCHESTRATOR").toString().toBoolean()) {
        testOptions {
            execution = "ANDROIDX_TEST_ORCHESTRATOR"
        }
    }

    buildFeatures {
        buildConfig = true
    }

    // Extract native libs to the filesystem on install (extractNativeLibs=true) instead of loading them
    // straight from the APK. The ACINQ secp256k1 JNI (fr.acinq.secp256k1 — used for NOSTR Schnorr/ECDH at
    // NOSTRIdentity.fromSeed) loads fine that way in debuggable builds but FAILS to load from the APK in a
    // non-debuggable RELEASE build ("Could not load native Secp256k1 JNI library"), crashing wallet creation
    // for every fresh install. Forcing extraction makes release match the (working) debug behavior. Costs a
    // few MB of install size; worth it for a wallet that must not crash on first run.
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    splits {
        abi {
            isEnable = zchatAbiSplitsEnabled
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = true
        }
    }

    flavorDimensions += listOf(NetworkDimension.DIMENSION_NAME, DistributionDimension.DIMENSION_NAME)

    productFlavors {
        create(NetworkDimension.TESTNET.value) {
            dimension = NetworkDimension.DIMENSION_NAME
            applicationId = packageName
            applicationIdSuffix = ".testnet"
            matchingFallbacks.addAll(listOf(NetworkDimension.TESTNET.value, BuildType.DEBUG.value))
        }

        create(NetworkDimension.MAINNET.value) {
            dimension = NetworkDimension.DIMENSION_NAME
            applicationId = packageName
            matchingFallbacks.addAll(listOf(NetworkDimension.MAINNET.value, BuildType.RELEASE.value))
        }

        create(DistributionDimension.STORE.value) {
            dimension = DistributionDimension.DIMENSION_NAME
            applicationId = packageName
            matchingFallbacks.addAll(listOf(DistributionDimension.STORE.value, BuildType.RELEASE.value))
        }

        create(DistributionDimension.FOSS.value) {
            dimension = DistributionDimension.DIMENSION_NAME
            applicationId = packageName
            matchingFallbacks.addAll(listOf(DistributionDimension.FOSS.value, BuildType.RELEASE.value))
            versionNameSuffix = "-foss"
            applicationIdSuffix = ".foss"
        }
    }

    val releaseKeystorePath = project.property("ZCASH_RELEASE_KEYSTORE_PATH").toString()
    val releaseKeystorePassword = project.property("ZCASH_RELEASE_KEYSTORE_PASSWORD").toString()
    val releaseKeyAlias = project.property("ZCASH_RELEASE_KEY_ALIAS").toString()
    val releaseKeyAliasPassword =
        project.property("ZCASH_RELEASE_KEY_ALIAS_PASSWORD").toString()
    val isReleaseSigningConfigured = listOf(
        releaseKeystorePath,
        releaseKeystorePassword,
        releaseKeyAlias,
        releaseKeyAliasPassword
    ).all { it.isNotBlank() }

    signingConfigs {
        if (isReleaseSigningConfigured) {
            // If this block doesn't execute, the output will be unsigned
            create(BuildType.RELEASE.value).apply {
                storeFile = File(releaseKeystorePath)
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyAliasPassword
            }
        }
    }

    buildTypes {
        getByName(BuildType.DEBUG.value).apply {
            // Note that the build-conventions defines the res configs
            isPseudoLocalesEnabled = true

            // Suffixing app package name and version to avoid collisions with other installed Zashi
            // apps (e.g. from Google Play)
            versionNameSuffix = "-debug"
            applicationIdSuffix = ".debug"
        }
        getByName(BuildType.RELEASE.value).apply {
            isMinifyEnabled = project.property("IS_MINIFY_ENABLED").toString().toBoolean()
            isShrinkResources = project.property("IS_MINIFY_ENABLED").toString().toBoolean()
            ndk.debugSymbolLevel = project.property("NDK_DEBUG_SYMBOL_LEVEL").toString()

            // ZC-407 / ZC-2058: no META-INF/version-control-info.textproto in release APKs. A worktree build wrote
            // NO_VALID_GIT_FOUND while a store's clone writes the revision, so the two APKs could never match.
            vcsInfo {
                include = false
            }

            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-project.txt"
            )

            val isReleaseBuildDebuggable = project.property("IS_RELEASE_BUILD_DEBUGGABLE")
                .toString().toBoolean()
            isDebuggable = isReleaseBuildDebuggable

            val isSignReleaseBuildWithDebugKey = project.property("IS_SIGN_RELEASE_BUILD_WITH_DEBUG_KEY")
                .toString().toBoolean()
            if (isReleaseSigningConfigured) {
                signingConfig = signingConfigs.getByName(BuildType.RELEASE.value)
            } else if (isSignReleaseBuildWithDebugKey) {
                // Warning: in this case is the release build signed with the debug key
                signingConfig = signingConfigs.getByName(BuildType.DEBUG.value)
            }
        }
    }

    // Resolve final app name and APK output naming with version
    applicationVariants.all {
        val defaultAppName = project.property("ZCASH_RELEASE_APP_NAME").toString()
        val debugAppNameSuffix = project.property("ZCASH_DEBUG_APP_NAME_SUFFIX").toString()
        val fossAppNameSuffix = project.property("ZCASH_FOSS_APP_NAME_SUFFIX").toString()
        val versionName = project.property("ZCASH_VERSION_NAME").toString()

        when (this.name) {
            "zcashtestnetStoreDebug" -> {
                resValue("string", "app_name", "$defaultAppName $debugAppNameSuffix $testnetNetworkName")
            }
            "zcashmainnetStoreDebug" -> {
                resValue("string", "app_name", "$defaultAppName $debugAppNameSuffix")
            }
            "zcashtestnetStoreRelease" -> {
                resValue("string", "app_name", "$defaultAppName $testnetNetworkName")
            }
            "zcashmainnetStoreRelease" -> {
                resValue("string", "app_name", defaultAppName)
            }
            "zcashtestnetFossDebug" -> {
                resValue(
                    "string",
                    "app_name",
                    "$defaultAppName $fossAppNameSuffix $debugAppNameSuffix $testnetNetworkName"
                )
            }
            "zcashmainnetFossDebug" -> {
                resValue("string", "app_name", "$defaultAppName $fossAppNameSuffix $debugAppNameSuffix")
            }
            "zcashtestnetFossRelease" -> {
                resValue("string", "app_name", "$defaultAppName $fossAppNameSuffix $testnetNetworkName")
            }
            "zcashmainnetFossRelease" -> {
                resValue("string", "app_name", defaultAppName)
            }
        }

        // Set APK output filename with version
        val variantName = this.name
        outputs.all {
            val output = this as com.android.build.gradle.internal.api.BaseVariantOutputImpl
            // ZC-2058: the universal APK keeps its name; a per-ABI APK adds its ABI.
            val abi = output.getFilter("ABI")
            output.outputFileName =
                if (abi == null) {
                    "zchat-v${versionName}-${variantName}.apk"
                } else {
                    "zchat-v${versionName}-${variantName}-$abi.apk"
                }
        }
    }

    dependenciesInfo {
        // Disables dependency metadata when building APKs
        includeInApk = false
        // Disables dependency metadata when building Android App Bundles
        includeInBundle = false
    }

    testCoverage {
        jacocoVersion = project.property("JACOCO_VERSION").toString()
    }
}

dependencies {
    implementation(libs.androidx.activity)
    implementation(libs.androidx.annotation)
    implementation(libs.androidx.core)
    // just to support baseline profile installation needed by benchmark tests
    implementation(libs.androidx.profileinstaller)
    implementation(libs.kotlin.stdlib)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.zcash.sdk) // just to configure logging
    implementation(projects.crashAndroidLib)
    implementation(projects.preferenceApiLib)
    implementation(projects.preferenceImplAndroidLib)
    implementation(projects.spackleAndroidLib)
    implementation(projects.uiLib)

    androidTestImplementation(projects.testLib)

    androidTestUtil(libs.androidx.test.services) {
        artifact {
            type = "apk"
        }
    }

    if (project.property("IS_USE_TEST_ORCHESTRATOR").toString().toBoolean()) {
        androidTestUtil(libs.androidx.test.orchestrator) {
            artifact {
                type = "apk"
            }
        }
    }
}

androidComponents {
    onVariants { variant ->
        if (variant.name == "zcashmainnetStoreRelease") {
            variant.applicationId.set(zchatPlayPackageName)
        }

        for (output in variant.outputs) {
            // Configure strict mode in runtime
            variant.buildConfigFields.put(
                "IS_STRICT_MODE_CRASH_ENABLED",
                BuildConfigField(
                    type = "boolean",
                    value = project.property("IS_CRASH_ON_STRICT_MODE_VIOLATION").toString(),
                    comment = "Whether is the strict mode enabled"
                )
            )

            val defaultVersionName = project.property("ZCASH_VERSION_NAME").toString()
            output.versionName.set(defaultVersionName)
            // versionCode comes only from ZCASH_VERSION_CODE, so the same version always builds with the same codes.
            // It used to be the git commit count, which differs between checkouts and produced codes such as 181
            // unrelated to the version. ZC-2078: every output gets ZCASH_VERSION_CODE * 10 + its digit (universal 0,
            // per-ABI digits at zchatAbiVersionDigits; scheme at zchatUniversalVersionDigit).
            val abi = output.filters.find { it.filterType == FilterConfiguration.FilterType.ABI }?.identifier
            val base = project.property("ZCASH_VERSION_CODE").toString().toInt()
            val fossDigit = if (abi == null) zchatUniversalVersionDigit else zchatAbiVersionDigits.getValue(abi)
            val digit = if (variant.name == zchatPlayVariantName) zchatPlayVersionDigit else fossDigit
            output.versionCode.set(base * 10 + digit)
        }

        variant.packaging.resources.excludes.addAll(listOf(
            ".readme",
        ))

        // The fixed Locale.US is intended
        if (variant.name.lowercase(Locale.US).contains(BuildType.RELEASE.value)) {
            variant.packaging.resources.excludes.addAll(listOf(
                "**/*.kotlin_metadata",
                "DebugProbesKt.bin",
                "META-INF/*.kotlin_module",
                "META-INF/*.version",
                "META-INF/android.arch**",
                "META-INF/androidx**",
                "META-INF/com.android**",
                "META-INF/com.google.android.material_material.version",
                "META-INF/com.google.dagger_dagger.version",
                "build-data.properties",
                "core.properties",
                "firebase-**.properties",
                "kotlin-tooling-metadata.json",
                "kotlin/**",
                "play-services-**.properties",
                "protolite-well-known-types.properties",
                "transport-api.properties",
                "transport-backend-cct.properties",
                "transport-runtime.properties"
            ))
        }
    }
}

fladle {
    // Firebase Test Lab has min and max values that might differ from our project's
    // These are determined by `gcloud firebase test android models list`
    @Suppress("MagicNumber", "VariableNaming")
    val FIREBASE_TEST_LAB_MIN_SDK = 27 // Minimum for Pixel2.arm device

    @Suppress("MagicNumber", "VariableNaming")
    val FIREBASE_TEST_LAB_MAX_SDK = 33

    val minSdkVersion = run {
        val buildMinSdk = project.properties["ANDROID_MIN_SDK_VERSION"].toString().toInt()
        buildMinSdk.coerceAtLeast(FIREBASE_TEST_LAB_MIN_SDK).toString()
    }
    val targetSdkVersion = run {
        val buildTargetSdk = project.properties["ANDROID_TARGET_SDK_VERSION"].toString().toInt()
        buildTargetSdk.coerceAtMost(FIREBASE_TEST_LAB_MAX_SDK).toString()
    }

    val firebaseTestLabKeyPath = project.properties["ZCASH_FIREBASE_TEST_LAB_API_KEY_PATH"].toString()
    val firebaseProject = project.properties["ZCASH_FIREBASE_TEST_LAB_PROJECT"].toString()

    if (firebaseTestLabKeyPath.isNotEmpty()) {
        serviceAccountCredentials.set(File(firebaseTestLabKeyPath))
    } else if (firebaseProject.isNotEmpty()) {
        projectId.set(firebaseProject)
    }

    @Suppress("MagicNumber")
    flakyTestAttempts.set(1)

    configs {
        val buildDirectory = layout.buildDirectory.get().asFile
        create("sanityConfigDebug") {
            clearPropertiesForSanityRobo()

            debugApk.set(
                project.provider {
                    "${buildDirectory}/outputs/apk/zcashmainnetStore/debug/app-zcashmainnet-store-debug.apk"
                }
            )

            testTimeout.set("3m")

            devices.addAll(
                mapOf("model" to "Pixel2.arm", "version" to minSdkVersion),
                mapOf("model" to "Pixel2.arm", "version" to targetSdkVersion)
            )

            flankVersion.set(libs.versions.flank.get())
        }
        create("sanityConfigRelease") {
            clearPropertiesForSanityRobo()

            debugApk.set(
                project.provider {
                    "$buildDirectory" +
                        "/outputs/apk_from_bundle/zcashmainnetStoreRelease/app-zcashmainnet-store-release-universal.apk"
                }
            )

            testTimeout.set("3m")

            devices.addAll(
                mapOf("model" to "Pixel2.arm", "version" to minSdkVersion),
                mapOf("model" to "Pixel2.arm", "version" to targetSdkVersion)
            )

            flankVersion.set(libs.versions.flank.get())
        }
    }
}
