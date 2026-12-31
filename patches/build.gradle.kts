import com.android.tools.r8.CompilationMode
import com.android.tools.r8.D8
import com.android.tools.r8.D8Command
import com.android.tools.r8.OutputMode
import com.android.tools.r8.utils.ArchiveResourceProvider
import ru.vyarus.gradle.plugin.animalsniffer.AnimalSniffer
import org.gradle.api.file.RelativePath
import org.gradle.api.tasks.bundling.Jar

plugins {
    // Verify that patch code only uses APIs available on Android.
    alias(libs.plugins.animalsniffer)
}

group = "app.elevenreader"

patches {
    about {
        name = "ElevenReader Audiobook"
        description = "Morphe patch project for exporting supported offline ElevenReader downloads as chaptered audiobooks."
        source = "https://github.com/Abyssal-T/ElevenReader-Audiobook"
        author = "Abyssal-T"
        contact = "GitHub Issues"
        website = "https://github.com/Abyssal-T/ElevenReader-Audiobook"
        license = "GPL-3.0"
    }
}

val patchListGeneratorClasspath = configurations.create("patchListGeneratorClasspath")
val ffmpegNativeAar = configurations.create("ffmpegNativeAar") {
    isTransitive = false
}

val extractFfmpegNativeLibraries = tasks.register<Copy>("extractFfmpegNativeLibraries") {
    from({ zipTree(ffmpegNativeAar.singleFile) }) {
        include("assets/THIRD-PARTY-NOTICES.txt")
        eachFile {
            relativePath = RelativePath(true, "native", "THIRD-PARTY-NOTICES.txt")
        }
        includeEmptyDirs = false
    }
    from({ zipTree(ffmpegNativeAar.singleFile) }) {
        include("jni/**/*.so")
        eachFile {
            val segments = relativePath.segments
            if (segments.size == 3 && segments[0] == "jni") {
                relativePath = RelativePath(true, "native", segments[1], segments[2])
            } else {
                throw GradleException("Unexpected FFmpegKit AAR JNI entry: $path")
            }
        }
        includeEmptyDirs = false
    }
    into(layout.buildDirectory.dir("generated/resources/ffmpeg"))
    doLast {
        val nativeRoot = destinationDir.resolve("native")
        val libraries = nativeRoot.walkTopDown()
            .filter { it.isFile && it.extension == "so" }
            .map { it.relativeTo(nativeRoot).invariantSeparatorsPath }
            .sorted()
            .toList()
        require(libraries.isNotEmpty()) { "The FFmpegKit AAR contains no Android native libraries." }
        nativeRoot.resolve("ffmpeg-libs.txt").apply {
            parentFile.mkdirs()
            writeText(libraries.joinToString("\n") + "\n")
        }
    }
}

dependencies {
    implementation(libs.morphe.patches.library)
    compileOnly(libs.gson)
    patchListGeneratorClasspath(libs.gson)
    ffmpegNativeAar("dev.ffmpegkit-maintained:ffmpeg-kit-audio:8.1.9@aar")
    signature(libs.android.api.signature) { artifact { type = "signature" } }
}

animalsniffer {
    sourceSets = emptyList()
}

tasks {
    named<Jar>("jar") { from(extractFfmpegNativeLibraries) }

    val patchesFile = jar.flatMap { it.archiveFile }

    register<JavaExec>("generatePatchesList") {
        dependsOn(build)
        classpath = sourceSets["main"].runtimeClasspath + patchListGeneratorClasspath
        mainClass.set("util.PatchListGeneratorKt")
        workingDir = projectDir
        argumentProviders.add(CommandLineArgumentProvider {
            listOf(patchesFile.get().asFile.absolutePath)
        })
    }

    val desugarPatchesClasses = register("desugarPatchesClasses") {
        val classpath = sourceSets["main"].compileClasspath
        val output = layout.buildDirectory.file("animalsniffer/patches-desugared.jar")
        inputs.file(patchesFile)
        inputs.files(classpath)
        outputs.file(output)
        doLast {
            D8.run(
                D8Command.builder()
                    .addProgramResourceProvider(ArchiveResourceProvider.fromArchive(patchesFile.get().asFile.toPath(), true))
                    .addClasspathFiles(classpath.files.filter { it.exists() }.map { it.toPath() })
                    .setMode(CompilationMode.DEBUG)
                    .setMinApiLevel(26)
                    .setOutput(output.get().asFile.toPath(), OutputMode.ClassFile)
                    .build()
            )
        }
    }

    val extractPatchesClasses = register<Sync>("extractPatchesClasses") {
        from(desugarPatchesClasses.map { zipTree(it.outputs.files.singleFile) }) {
            include("**/*.class")
        }
        into(layout.buildDirectory.dir("animalsniffer/patches-classes"))
    }

    val checkAndroidApi = register<AnimalSniffer>("checkAndroidApi") {
        description = "Checks that patch code only uses APIs available on Android."
        group = "verification"
        source(extractPatchesClasses)
        classpath = sourceSets["main"].compileClasspath
        animalsnifferSignatures = configurations["signature"]
        animalsnifferClasspath = configurations["animalsniffer"]
        sourcesDirs = sourceSets["main"].allSource.sourceDirectories
        reports.text.outputLocation = layout.buildDirectory.file("reports/animalsniffer/patches.text")
        reports.csv.outputLocation = layout.buildDirectory.file("reports/animalsniffer/patches.csv")
    }

    check { dependsOn(checkAndroidApi) }
    named("buildAndroid") { dependsOn(checkAndroidApi) }
    publish { dependsOn("generatePatchesList") }
}
