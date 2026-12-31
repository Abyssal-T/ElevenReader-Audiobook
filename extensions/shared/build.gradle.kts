dependencies {
    // The shared extension must package Morphe's runtime classes in its own DEX.
    implementation(libs.morphe.extensions.library)
}

android {
    buildTypes {
        getByName("release") {
            // Apply the shared-runtime keep/no-obfuscation rules to this DEX as well.
            proguardFiles("../proguard-rules.pro")
        }
    }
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
