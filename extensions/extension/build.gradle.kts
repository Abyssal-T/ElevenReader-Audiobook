extension {
    name = "extensions/extension.mpe"
}

dependencies {
    // The shared extension injects these classes into the app at runtime.
    // Compile against them without packaging a duplicate copy.
    compileOnly(libs.morphe.extensions.library)
    // LGPL audio build: provides FFmpeg/FFprobe for on-device M4B assembly.
    implementation(libs.ffmpegkit.audio)
}

android {
    namespace = "app.elevenreader.extension"
    // Atomic java.nio.file APIs used by the exporter require API 26; FFmpegKit requires API 24.
    defaultConfig {
        minSdk = 26
    }
}
