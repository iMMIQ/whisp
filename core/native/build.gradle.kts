// SPDX-License-Identifier: LGPL-3.0-or-later
plugins {
    alias(libs.plugins.android.library)
}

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

val useCcache = providers.gradleProperty("ccache").isPresent
val libnfsSourceDir =
    providers.gradleProperty("libnfsSourceDir").orNull?.let { path ->
        rootProject.file(path).also {
            require(it.isDirectory) { "libnfsSourceDir does not exist: ${it.path}" }
        }
    } ?: rootProject.file("third_party/libnfs").takeIf { it.isDirectory }
val libsmb2SourceDir =
    providers.gradleProperty("libsmb2SourceDir").orNull?.let { path ->
        rootProject.file(path).also {
            require(it.isDirectory) { "libsmb2SourceDir does not exist: ${it.path}" }
        }
    } ?: rootProject.file("third_party/libsmb2").takeIf { it.isDirectory }

android {
    namespace = "app.whisp.core.nativebridge"
    compileSdk {
        version =
            release(libs.versions.compileSdk.get().toInt()) {
                minorApiLevel = libs.versions.compileSdkMinor.get().toInt()
            }
    }
    ndkVersion = libs.versions.ndk.get()
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = libs.versions.cmake.get()
        }
    }
    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
        consumerProguardFiles("consumer-rules.pro")
        externalNativeBuild {
            cmake {
                arguments += "-DANDROID_STL=none"
                if (useCcache) {
                    arguments += "-DCMAKE_C_COMPILER_LAUNCHER=ccache"
                    arguments += "-DCMAKE_CXX_COMPILER_LAUNCHER=ccache"
                }
                libnfsSourceDir?.let {
                    arguments += "-DFETCHCONTENT_SOURCE_DIR_LIBNFS=${it.absolutePath}"
                }
                libsmb2SourceDir?.let {
                    arguments += "-DFETCHCONTENT_SOURCE_DIR_LIBSMB2=${it.absolutePath}"
                }
            }
        }
        ndk { abiFilters += buildAbis }
    }
    lint {
        disable +=
            setOf(
                "GradleDependency",
                "NewerVersionAvailable",
                "AndroidGradlePluginVersion",
                "ChromeOsAbiSupport",
            )
        warningsAsErrors = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin { compilerOptions { allWarningsAsErrors.set(true) } }
