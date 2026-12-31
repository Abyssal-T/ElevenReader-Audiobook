extension {
    name = "extensions/extension.mpe"
}

dependencies {
    // The shared extension injects these classes into the app at runtime.
    // Compile against them without packaging a duplicate copy.
    compileOnly(libs.morphe.extensions.library)
    // LGPL audio build: provides FFmpeg/FFprobe for on-device M4B assembly.
    implementation(libs.ffmpegkit.audio)
    // ElevenReader 1.7.42 does not provide androidx.work.Data at runtime.
    // Package WorkManager and its runtime dependencies into this extension DEX.
    implementation("androidx.work:work-runtime:2.10.0")
}

android {
    buildTypes {
        getByName("release") {
            // Apply the shared-runtime keep/no-obfuscation rules to this DEX as well.
            proguardFiles("../proguard-rules.pro")
        }
    }
    namespace = "app.elevenreader.extension"
    // Atomic java.nio.file APIs used by the exporter require API 26; FFmpegKit requires API 24.
    defaultConfig {
        minSdk = 26
    }
}
