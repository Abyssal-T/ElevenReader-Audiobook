extension {
    name = "extensions/extension.mpe"
}

dependencies {
    compileOnly(libs.morphe.extensions.library)
}

android {
    namespace = "app.elevenreader.extension"
}
