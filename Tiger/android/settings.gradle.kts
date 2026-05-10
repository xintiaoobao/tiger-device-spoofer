pluginManagement {
    val flutterSdkPath = run {
        val properties = java.util.Properties()
        file("local.properties").inputStream().use { properties.load(it) }
        val path = properties.getProperty("flutter.sdk")
        require(path != null) { "flutter.sdk not set in local.properties" }
        path
    }

    includeBuild("$flutterSdkPath/packages/flutter_tools/gradle")

    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
        maven { url = uri("https://api.xposed.info/") }
    }
}

plugins {
    id("dev.flutter.flutter-plugin-loader") version "1.0.0"
    id("com.android.application") version "8.3.0" apply false
    id("com.android.library") version "8.3.0" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.0.21" apply false
    id("com.google.devtools.ksp") version "2.0.21-1.0.27" apply false
    id("com.google.protobuf") version "0.9.4" apply false
}

include(":app")
include(":xposed")
include(":tigerd")

// ============================================================================
// HMA (Hide-My-Applist) — Req 1 integration via Git Submodule
// ============================================================================
// Submodule:  Tiger/android/xposed/third_party/hidemyapplist
// Pinned:     V3.6.1 (commit bd5466b37bae15e3ea2a66694e7624ce3d33479d)
// License:    GPL-3.0 (compatible with Tiger/LICENSE, also GPL-3.0)
// See:        Tiger/android/xposed/third_party/hidemyapplist/BUILD-NOTES.md
//
// HMA's :xposed subproject depends on :common and uses its own version catalog,
// JVM 21 toolchain, and signing-config code-gen. Wiring it in as a plain
// `include(":hidemyapplist")` requires resolving those constraints first.
// Task 3.4 (HmaBridge) will flip this gate on with the chosen integration
// strategy (composite build vs. source-copy of filter core). Until then this
// block stays commented so Tiger's main build is not broken.
//
// include(":hidemyapplist")
// project(":hidemyapplist").projectDir =
//     file("xposed/third_party/hidemyapplist/xposed")
// project(":hidemyapplist:common").projectDir =
//     file("xposed/third_party/hidemyapplist/common")
