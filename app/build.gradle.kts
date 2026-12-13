// SPDX-License-Identifier: LGPL-3.0-or-later
import java.util.Properties
import org.gradle.api.file.FileCollection
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.process.CommandLineArgumentProvider

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

val releaseSecretsFile = rootProject.file(".signing/signing.properties")
val supportedAbis = listOf("arm64-v8a", "x86_64")
val defaultAbis = listOf("arm64-v8a")
val buildAbis =
    providers
        .gradleProperty("abis")
        .map { it.split(',').map(String::trim).distinct() }
        .getOrElse(defaultAbis)

require(buildAbis.isNotEmpty() && buildAbis.all { it in supportedAbis }) {
    "abis must contain supported architectures: ${supportedAbis.joinToString()}"
}

val splitApks = providers.gradleProperty("splitApks").isPresent
val releaseSecrets =
    Properties().apply {
        if (releaseSecretsFile.isFile) releaseSecretsFile.inputStream().use { load(it) }
    }

android {
    namespace = "app.whisp"
    compileSdk = 37
    ndkVersion = "30.0.16248370"
    defaultConfig {
        applicationId = "app.whisp"
        minSdk = 28
        targetSdk = 36
        versionCode = 28
        versionName = "0.5.0-rc.8"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        if (!splitApks) ndk { abiFilters += buildAbis }
    }
    splits {
        abi {
            isEnable = splitApks
            reset()
            include(*buildAbis.toTypedArray())
            isUniversalApk = true
        }
    }
    signingConfigs {
        if (releaseSecretsFile.isFile)
            create("localRelease") {
                storeFile = rootProject.file(".signing/${releaseSecrets.getProperty("storeFile")}")
                storePassword = releaseSecrets.getProperty("storePassword")
                keyAlias = releaseSecrets.getProperty("keyAlias")
                keyPassword = releaseSecrets.getProperty("keyPassword")
            }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (releaseSecretsFile.isFile) signingConfig = signingConfigs.getByName("localRelease")
        }
        create("benchmark") {
            initWith(buildTypes.getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
            isDebuggable = false
        }
    }
    // Isolated on-device tests preserve the installed user's release and its library.
    if (providers.gradleProperty("smokeTest").isPresent) {
        buildTypes.create("smoke") {
            initWith(buildTypes.getByName("release"))
            applicationIdSuffix = ".smoketest"
            signingConfig = signingConfigs.getByName("debug")
            isDebuggable = false
            matchingFallbacks += "release"
            proguardFiles("smoke-proguard-rules.pro")
            testProguardFiles("test-proguard-rules.pro")
        }
        testBuildType = "smoke"
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions { unitTests.isIncludeAndroidResources = true }
    sourceSets.named("test") { resources.directories.add("$projectDir/schemas") }
    sourceSets.named("androidTest") { assets.directories.add("$projectDir/schemas") }
    packaging {
        jniLibs.excludes += setOf("lib/armeabi-v7a/**", "lib/x86/**")
        resources.excludes +=
            setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "kotlin/**/*.kotlin_builtins",
            )
    }
}

composeCompiler {
    stabilityConfigurationFiles.add(layout.projectDirectory.file("compose-stability.conf"))
}

// Resolve Robolectric's pre-instrumented SDK jar via Gradle instead of MavenArtifactFetcher at
// test runtime so it uses Gradle's dependency cache and retries, avoiding Maven Central flakes.
val robolectricSdk =
    configurations.create("robolectricSdk") {
        isCanBeResolved = true
        isCanBeConsumed = false
        isTransitive = false
    }

class RobolectricOfflineSdkArgumentProvider(
    @get:InputFiles @get:PathSensitive(PathSensitivity.NAME_ONLY) val sdkJars: FileCollection,
) : CommandLineArgumentProvider {
    override fun asArguments(): Iterable<String> =
        listOf(
            "-Drobolectric.offline=true",
            "-Drobolectric.dependency.dir=${sdkJars.singleFile.parentFile.absolutePath}",
        )
}

// Unit test classes are independent (no fixed ports or shared dirs),
// so spread them across forks instead of Gradle's single-fork default.
val liveSmbTests = providers.environmentVariable("WHISP_SMB_TEST_CONFIG").isPresent

tasks.withType<Test>().configureEach {
    maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 8)
    maxHeapSize = "2g"
    jvmArgumentProviders.add(RobolectricOfflineSdkArgumentProvider(robolectricSdk))
    if (liveSmbTests) {
        outputs.upToDateWhen { false }
        outputs.doNotCacheIf("Live SMB tests depend on the current server state") { true }
    }
}

kotlin { compilerOptions { allWarningsAsErrors.set(true) } }

ksp { arg("room.schemaLocation", "$projectDir/schemas") }

dependencies {
    implementation(project(":core:model"))
    implementation(project(":core:native"))
    constraints {
        implementation(libs.serialization.core) {
            because("Align the Navigation 3 serialization runtime with test serialization")
        }
    }
    val composeBom = platform(libs.compose.bom)
    implementation(composeBom)
    testImplementation(composeBom)
    androidTestImplementation(composeBom)
    implementation(libs.compose.ui)
    debugImplementation(libs.compose.ui.tooling)
    // Material 3 beta provides the public MotionScheme used by the app theme.
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.core.ktx)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.navigation3.runtime)
    implementation(libs.navigation3.ui)
    implementation(libs.room.runtime)
    implementation(libs.room.paging)
    ksp(libs.room.compiler)
    implementation(libs.paging.runtime)
    implementation(libs.paging.compose)
    implementation(libs.datastore)
    implementation(libs.work.runtime)
    implementation(libs.coil.compose)
    implementation(libs.okhttp)
    implementation(libs.okio)
    implementation(libs.coroutines.android)
    implementation(libs.serialization.json)
    implementation(libs.jsoup)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.session)
    implementation(libs.media3.datasource.okhttp)
    implementation(libs.media3.extractor)
    implementation(libs.media3.ui.compose)
    implementation(libs.profileinstaller)
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.room.testing)
    testImplementation(libs.media3.test.utils)
    testImplementation(libs.compose.ui.test.junit4)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.robolectric)
    robolectricSdk(libs.robolectric.android.all)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.compose.ui.test.junit4)
    androidTestImplementation(libs.okhttp.mockwebserver)
    androidTestImplementation(libs.room.testing)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.uiautomator)
    debugImplementation(libs.compose.ui.test.manifest)
}
