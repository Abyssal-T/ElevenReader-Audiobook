# Keep extension entry points and callbacks referenced from patched app bytecode.
-keep class app.elevenreader.extension.** { *; }

# SharedExtensionPatch injects calls to Utils.setContext() into the target app.
# Keep the shared runtime and its anchor in the shared extension DEX.
-keep class app.morphe.extension.shared.** { *; }
