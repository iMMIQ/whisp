// SPDX-License-Identifier: LGPL-3.0-or-later
import java.util.Properties
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileCollection
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.CommandLineArgumentProvider

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

val releaseSecretsProvider =
    providers.fileContents(rootProject.layout.projectDirectory.file(".signing/signing.properties"))
val supportedAbis = listOf("arm64-v8a", "x86_64")
val defaultAbis = listOf("arm64-v8a")
val splitApks = providers.gradleProperty("splitApks").isPresent
val buildAbis =
    providers
        .gradleProperty("abis")
        .map { it.split(',').map(String::trim).distinct() }
        .getOrElse(if (splitApks) supportedAbis else defaultAbis)

require(buildAbis.isNotEmpty() && buildAbis.all { it in supportedAbis }) {
    "abis must contain supported architectures: ${supportedAbis.joinToString()}"
}

val releaseSecretsText = releaseSecretsProvider.asText.orNull
val releaseSecrets = releaseSecretsText?.let { raw ->
    Properties().apply { raw.reader().use { load(it) } }
}

android {
    namespace = "app.whisp"
    compileSdk {
        version =
            release(libs.versions.compileSdk.get().toInt()) {
                minorApiLevel = libs.versions.compileSdkMinor.get().toInt()
            }
    }
    ndkVersion = libs.versions.ndk.get()
    defaultConfig {
        applicationId = "app.whisp"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = 30
        versionName = "0.5.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        if (!splitApks) ndk { abiFilters += buildAbis }
    }
    androidResources { localeFilters += listOf("zh", "zh-rCN") }
    splits {
        abi {
            isEnable = splitApks
            reset()
            include(*buildAbis.toTypedArray())
            isUniversalApk = true
        }
    }
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
    signingConfigs {
        if (releaseSecrets != null) {
            fun requiredSecret(key: String): String =
                releaseSecrets.getProperty(key)?.trim()?.takeIf(String::isNotEmpty)
                    ?: error(
                        "Missing required signing property '$key' in .signing/signing.properties",
                    )
            val keystore = rootProject.file(".signing/${requiredSecret("storeFile")}")
            require(keystore.isFile) { "Signing keystore not found: ${keystore.path}" }
            create("localRelease") {
                storeFile = keystore
                storePassword = requiredSecret("storePassword")
                keyAlias = requiredSecret("keyAlias")
                keyPassword = requiredSecret("keyPassword")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            vcsInfo { include = false }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (releaseSecrets != null) signingConfig = signingConfigs.getByName("localRelease")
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
    lint {
        disable +=
            setOf(
                "GradleDependency",
                "NewerVersionAvailable",
                "AndroidGradlePluginVersion",
                "OldTargetApi",
                "ChromeOsAbiSupport",
            )
        warningsAsErrors = true
    }
    packaging {
        jniLibs.excludes += setOf("lib/armeabi-v7a/**", "lib/x86/**")
        resources.excludes +=
            setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "META-INF/*.version",
                "DebugProbesKt.bin",
                "kotlin/*.kotlin_builtins",
                "kotlin/**/*.kotlin_builtins",
            )
    }
}

val enableComposeReports = providers.gradleProperty("composeCompilerReports").isPresent

abstract class SyncLicenseAssetsTask
@Inject
constructor(
    private val fs: FileSystemOperations,
) : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val licenseFiles: ConfigurableFileCollection

    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun sync() {
        fs.sync {
            from(licenseFiles)
            into(outputDir.dir("licenses"))
        }
    }
}

val syncLicenseAssets =
    tasks.register<SyncLicenseAssetsTask>("syncLicenseAssets") {
        licenseFiles.from(
            rootProject.file("LICENSE"),
            rootProject.file("COPYING"),
            rootProject.file("NOTICE"),
        )
    }

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(
            syncLicenseAssets,
            SyncLicenseAssetsTask::outputDir,
        )
    }
}

composeCompiler {
    stabilityConfigurationFiles.add(layout.projectDirectory.file("compose-stability.conf"))
    if (enableComposeReports) {
        reportsDestination.set(layout.buildDirectory.dir("compose_compiler"))
        metricsDestination.set(layout.buildDirectory.dir("compose_compiler"))
    }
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
val stressSeeds = providers.systemProperty("whisp.stressSeeds")
val testMaxForks =
    providers
        .gradleProperty("testMaxForks")
        .map { it.toInt().coerceIn(1, 8) }
        .getOrElse((Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4))

tasks.withType<Test>().configureEach {
    maxParallelForks = testMaxForks
    maxHeapSize = "2g"
    jvmArgumentProviders.add(RobolectricOfflineSdkArgumentProvider(robolectricSdk))
    stressSeeds.orNull?.let { systemProperty("whisp.stressSeeds", it) }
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
