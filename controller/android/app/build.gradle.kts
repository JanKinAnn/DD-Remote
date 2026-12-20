// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

val repo = rootProject.file("../..")

android {
    namespace = "com.ybblab.ddremote.controller"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.tyco.ddremote.controller"
        minSdk = 26
        resourceConfigurations += listOf("en", "zh")
        targetSdk = 35
        versionCode = 12
        // One version for every platform, kept in the repository's VERSION file.
        versionName = File(repo, "VERSION").readText().trim()
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }
    // libeasytier.so is a standalone executable started from the installer-owned native library directory.
    packaging { jniLibs.useLegacyPackaging = true }
    // Release builds are signed with the key named in the environment, as the host's are.
    signingConfigs {
        create("release") {
            System.getenv("DDREMOTE_KEYSTORE")?.let { storeFile = file(it) }
            storePassword = System.getenv("DDREMOTE_KEYSTORE_PASSWORD")
            keyAlias = System.getenv("DDREMOTE_KEY_ALIAS")
            keyPassword = System.getenv("DDREMOTE_KEY_PASSWORD")
            enableV2Signing = true
            enableV3Signing = true
        }
    }
    buildTypes {
        release {
            if (System.getenv("DDREMOTE_KEYSTORE") != null) signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// Licences for what the APK ships: the repository's own and the core's Go modules. The core reads them from files.
val licenseAssets = layout.buildDirectory.dir("generated/licenseAssets")
val copyLicenseAssets = tasks.register<Copy>("copyLicenseAssets") {
    from(File(repo, "LICENSE"), File(repo, "NOTICE"), File(repo, "controller/core/mobile/THIRD_PARTY_LICENSES.txt"))
    from(File(repo, "LICENSES")) { exclude("NSIS-Zlib.txt") }
    into(licenseAssets.map { it.dir("licenses") })
}
android.sourceSets.getByName("main").assets.srcDir(licenseAssets)
android.sourceSets.getByName("main").java.srcDir(File(repo, "host/android/shared-updates/src/main/java"))
android.sourceSets.getByName("main").res.srcDir(File(repo, "host/android/shared-updates/src/main/res"))
val checkEasyTierLibs = tasks.register("checkEasyTierLibs") {
    doLast {
        for (abi in listOf("arm64-v8a", "x86_64")) {
            val lib = File(repo, "controller/android/app/src/main/jniLibs/$abi/libeasytier.so")
            if (!lib.isFile || lib.length() == 0L) throw GradleException("Missing EasyTier library: ${lib.path}; run scripts/build-easytier-android.sh")
        }
    }
}
tasks.named("preBuild") { dependsOn(copyLicenseAssets, checkEasyTierLibs) }

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    // The shared core, bound by gomobile (scripts/build-android-controller.sh builds it first).
    implementation(files(File(repo, "build/android-core/ddcore.aar")))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.webkit)
}
