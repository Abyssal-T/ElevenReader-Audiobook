extension {
    name = "extensions/extension.mpe"
}

dependencies {
    // Compile against shared helpers without duplicating them in extension.mpe.
    compileOnly(project(":extensions:shared:library"))
}

android {
    namespace = "app.elevenreader.extension"
}
