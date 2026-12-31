# Keep extension entry points and callbacks referenced from patched app bytecode.
-keep class app.elevenreader.extension.** { *; }

# SharedExtensionPatch injects calls to Utils.setContext() into the target app.
# Keep the shared runtime and its anchor in the shared extension DEX.
-keep class app.morphe.extension.shared.** { *; }

# Extension DEX is merged with an already-obfuscated target APK. Do not rename synthetic
# lambda/helper classes to short names that can collide with target-app classes.
-dontobfuscate

# The patched app's manifest is amended after this DEX is built. Keep the runtime
# implementations and service/receiver classes that are declared by the patcher.
-keep class androidx.work.** { *; }
-keep class androidx.startup.** { *; }

# FFmpegKit callbacks and FFprobeKit are invoked by the exporter and native callbacks.
-keep class com.arthenica.ffmpegkit.** { *; }
