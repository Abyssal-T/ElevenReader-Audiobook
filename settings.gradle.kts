rootProject.name = "elevenreader-audiobook-morphe"

pluginManagement {
    repositories {
        gradlePluginPortal()
        google()
    }
}

plugins {
    id("software.morphe.patches") version "2.3.1"
}

configure<app.morphe.patches.gradle.SettingsExtension> {
    extensions {
        proguardFiles(rootProject.projectDir.resolve("extensions/proguard-rules.pro").toString())
    }
}

// The Morphe settings plugin auto-discovers build.gradle.kts files under
// extensions/ as extension APK projects. The shared runtime is an Android
// library instead, so give it a distinct build-file name and include it
// explicitly to prevent ExtensionPlugin from treating it as an .mpe module.
include(":extensions:shared:library")
project(":extensions:shared:library").buildFileName = "library.gradle.kts"
