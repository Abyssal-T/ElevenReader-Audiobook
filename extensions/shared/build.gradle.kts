dependencies {
    // Package the shared runtime helpers into extensions/shared.mpe.
    implementation(project(":extensions:shared:library"))
}

extension {
    name = "extensions/shared.mpe"
}

android {
    // Shared runtime namespace used by Morphe's sharedExtensionPatch.
    namespace = "app.morphe.extension.shared"
}
