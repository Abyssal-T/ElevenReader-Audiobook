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
    // The bundled FFmpegKit runtime requires API 24; the target device is API 37.
    defaultConfig {
        minSdk = 24
    }
}
