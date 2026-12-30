extension {
    name = "extensions/extension.mpe"
}

dependencies {
    // The shared extension injects these classes into the app at runtime.
    // Compile against them without packaging a duplicate copy.
    compileOnly(libs.morphe.extensions.library)
}

android {
    namespace = "app.elevenreader.extension"
}
