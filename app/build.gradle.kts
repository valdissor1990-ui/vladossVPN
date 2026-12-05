import java.util.Properties
import java.io.FileInputStream

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.dagger.hilt.android")
    id("com.google.devtools.ksp")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.github.jk1.dependency-license-report")
    id("androidx.baselineprofile")
}

val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) load(FileInputStream(keystorePropsFile))
}

fun secret(key: String, fallback: String? = null): String? =
    System.getenv(key) ?: keystoreProps.getProperty(key) ?: fallback

val runNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 0
val versionProps = Properties().apply {
    val f = rootProject.file("version.properties")
    if (f.exists()) load(FileInputStream(f))
}
val baseMajor = versionProps.getProperty("major", "1").toInt()
val baseMinor = versionProps.getProperty("minor", "0").toInt()
val requestedVersionCode = System.getenv("APP_VERSION_CODE")?.toIntOrNull()
val autoVersionCode = requestedVersionCode ?: if (runNumber > 0) 10000 + runNumber
                      else (System.currentTimeMillis() / 60_000L).toInt()
val requestedVersionName = System.getenv("APP_VERSION_NAME")?.trim()
    ?.takeIf { it.matches(Regex("\\d+\\.\\d+\\.\\d+")) }
val autoVersionName = requestedVersionName ?: "$baseMajor.$baseMinor.$runNumber"

android {
    namespace = "com.vpnproxy"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.vpnproxy"
        minSdk = 26
        targetSdk = 36
        versionCode = autoVersionCode
        versionName = autoVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "GIT_COMMIT", "\"${System.getenv("GITHUB_SHA") ?: "local"}\"")

        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }

        buildConfigField(
            "String", "GITHUB_OWNER",
            "\"${System.getenv("GITHUB_REPOSITORY_OWNER") ?: "valdissor1990-ui"}\""
        )
        buildConfigField(
            "String", "GITHUB_REPO",
            "\"${System.getenv("GITHUB_REPOSITORY")?.substringAfter("/") ?: "vladossVPN"}\""
        )
    }

    flavorDimensions += "distribution"
    productFlavors {
        create("direct") {
            dimension = "distribution"
            applicationIdSuffix = ".direct"
            buildConfigField("boolean", "ENABLE_SELF_UPDATE", "true")
            buildConfigField("boolean", "ENABLE_BATTERY_EXEMPTION", "true")
            buildConfigField("boolean", "IS_PLAY_STORE", "false")
        }
        create("play") {
            dimension = "distribution"
            applicationIdSuffix = ".play"
            buildConfigField("boolean", "ENABLE_SELF_UPDATE", "false")
            buildConfigField("boolean", "ENABLE_BATTERY_EXEMPTION", "false")
            buildConfigField("boolean", "IS_PLAY_STORE", "true")
        }
    }

    signingConfigs {
        create("release") {
            val ksPath = secret("KEYSTORE_PATH")
            val ksFile = ksPath?.let { file(it) }
            if (ksFile != null && ksFile.exists()) {
                storeFile = ksFile
                storePassword = secret("KEYSTORE_PASSWORD")
                keyAlias = secret("KEY_ALIAS")
                keyPassword = secret("KEY_PASSWORD")
            }
        }
    }

    // Only fail closed for actual release-oriented tasks. Debug/compile/assembleDirectDebug
    // should remain runnable in CI and local development until a signing key is configured.
    val releaseTaskRequested = gradle.startParameter.taskNames.any { requested ->
        val taskName = requested.substringAfterLast(':').lowercase()
        val isReleaseGoal = listOf("assemble", "bundle", "package", "install", "sign").any { prefix ->
            taskName == prefix || taskName.startsWith(prefix) || taskName.startsWith("${prefix}release")
        }
        val isReleaseVariant = taskName.contains("release") && isReleaseGoal
        taskName == "build" || taskName == "assemble" || isReleaseVariant
    }
    val releaseSigningConfig = signingConfigs.getByName("release")
    val releaseSigningConfigured = releaseSigningConfig.storeFile != null &&
        releaseSigningConfig.storePassword != null &&
        releaseSigningConfig.keyAlias != null &&
        releaseSigningConfig.keyPassword != null
    if (releaseTaskRequested && !releaseSigningConfigured) {
        throw GradleException(
            "Release build requested but no complete release keystore is configured. " +
                "Set KEYSTORE_PATH, KEYSTORE_PASSWORD, KEY_ALIAS, and KEY_PASSWORD."
        )
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            buildConfigField("boolean", "LOG_DEBUG", "false")
            // Leave it unset when no keystore is configured: AGP produces an unsigned
            // release, and the baseline-profile plugin can fall back to debug signing.
            if (releaseSigningConfigured) signingConfig = releaseSigningConfig
        }
        debug {
            // Keep CI/test builds installable alongside the signed production app.
            // This prevents accidental uninstall/data loss when the debug signing key differs.
            applicationIdSuffix = ".debug"
            isMinifyEnabled = false
            buildConfigField("boolean", "LOG_DEBUG", "true")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true; buildConfig = true }

    // ABI-сплиты уменьшают APK: каждая архитектура получает только свой libbox.so.
    // ABI-сплиты нельзя включать в том Gradle-вызове, который собирает App Bundle:
    // AGP с R8 (shrinkResources) падает на «Multiple shrunk-resources files found»,
    // если рядом с бандлом собираются split-APK (issuetracker.google.com/402800800).
    // AAB и так делится по ABI на стороне Google Play, поэтому сплиты нужны только для APK.
    val buildingAppBundle = gradle.startParameter.taskNames.any {
        it.substringAfterLast(':').lowercase().startsWith("bundle")
    }
    splits {
        abi {
            isEnable = !buildingAppBundle
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = true   // РїР»СЋСЃ СѓРЅРёРІРµСЂСЃР°Р»СЊРЅС‹Р№ APK РґР»СЏ GitHub Releases
        }
    }

    // в… РЈРїР°РєРѕРІРєР°: pickFirsts СЂРµС€Р°РµС‚ РєРѕРЅС„Р»РёРєС‚С‹ РЅР°С‚РёРІРЅС‹С… .so
    packaging {
        resources {
            excludes += setOf(
                "META-INF/*.kotlin_module",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE",
                "META-INF/LICENSE.txt",
                "META-INF/LICENSE.md",
                "META-INF/NOTICE",
                "META-INF/NOTICE.txt",
                "META-INF/NOTICE.md",
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
                "META-INF/INDEX.LIST",
                "META-INF/*.SF",
                "META-INF/*.RSA",
                "META-INF/*.DSA"
            )
        }
        jniLibs {
            // Compress native libraries in the direct APK: libbox.so is ~81 MB raw and
            // ~27 MB deflated. The price is extraction on install, so the app occupies
            // more disk after installation, but the download new users see is ~3x smaller.
            useLegacyPackaging = true
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

licenseReport {
    configurations = arrayOf("directReleaseRuntimeClasspath", "playReleaseRuntimeClasspath")
}

val generatedLicenseAssets = layout.buildDirectory.dir("generated/licenseAssets")

android.sourceSets.getByName("main").assets.srcDir(generatedLicenseAssets)

// baseline-profile plugin 1.5.0 creates nonMinified*/benchmark* build types in finalizeDsl
// and copies an unresolved provider into their kotlin source dirs; KSP turns it into the
// literal path "provider(?)". Drop that placeholder — real source dirs stay untouched.
// shortcut: remove once the baseline-profile plugin or KSP stops exposing "provider(?)".
androidComponents.finalizeDsl {
    android.sourceSets
        .filter { it.name.startsWith("nonMinified") || it.name.startsWith("benchmark") }
        .forEach { sourceSet ->
            sourceSet.kotlin.setSrcDirs(
                sourceSet.kotlin.directories.filterNot {
                    it.substringAfterLast('/').substringAfterLast('\\') == "provider(?)"
                }
            )
        }
}

val syncDependencyLicenseAssets = tasks.register<Sync>("syncDependencyLicenseAssets") {
    dependsOn("generateLicenseReport")
    val reportDir = layout.buildDirectory.dir("reports/dependency-license")
    from(reportDir) {
        include("index.html")
    }
    from(reportDir) {
        include("**/META-INF/LICENSE*", "**/META-INF/NOTICE*", "**/NOTICE", "**/COPYING*")
        into("licenses/gradle")
    }
    into(generatedLicenseAssets)
}

tasks.named("preBuild") {
    dependsOn(syncDependencyLicenseAssets)
}

dependencies {
    // Full sing-box-lx 1.14.7-lx.48 AAR with XHTTP and Go bridge classes.
    implementation(files("libs/libbox.aar"))

    implementation(platform("androidx.compose:compose-bom:2026.06.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.navigation:navigation-compose:2.9.8")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("com.google.dagger:hilt-android:2.58")
    ksp("com.google.dagger:hilt-compiler:2.58")
    implementation("androidx.hilt:hilt-work:1.3.0")
    ksp("androidx.hilt:hilt-compiler:1.3.0")
    implementation("androidx.hilt:hilt-navigation-compose:1.3.0")
    implementation("androidx.room:room-runtime:2.8.5")
    implementation("androidx.room:room-ktx:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")
    implementation("androidx.datastore:datastore-preferences:1.3.0")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    implementation("com.squareup.okhttp3:okhttp:5.4.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
    implementation("androidx.security:security-crypto:1.1.0")
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    baselineProfile(project(":baselineprofile"))
    implementation("com.jakewharton.timber:timber:5.0.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("org.yaml:snakeyaml:2.7")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlin:kotlin-test")
    testImplementation("org.json:json:20260814")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    implementation("androidx.core:core-ktx:1.18.0")
    // QR generation / decoding for subscription import and share. Pure Java, no Android deps,
    // so encode and decode round-trips are unit tested on the JVM.
    implementation("com.google.zxing:core:3.5.4")
}
