dependencies {
    // Build the shared extension against Morphe's extension runtime library.
    implementation(project(":extensions:shared:library"))
}

android {
    namespace = "app.morphe.extension"
    compileSdk = 37

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
