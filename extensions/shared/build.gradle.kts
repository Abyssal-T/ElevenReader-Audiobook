// Shared Morphe runtime helpers (Logger, Utils and settings classes).
// This special extension bundles the published Morphe extensions library
// into extensions/shared.mpe, which sharedExtensionPatch() injects.

dependencies {
    implementation(libs.morphe.extensions.library)
}

android {
    namespace = "app.morphe.extension"
}
