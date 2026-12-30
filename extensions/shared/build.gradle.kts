dependencies {
    // The shared extension must package Morphe's runtime classes in its own DEX.
    implementation(libs.morphe.extensions.library)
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
