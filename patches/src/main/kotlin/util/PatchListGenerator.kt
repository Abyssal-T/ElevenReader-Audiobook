package util

import java.io.File

/**
 * Placeholder entry point retained until the first real patch declaration is added.
 * The Morphe Gradle plugin owns bundle generation.
 */
fun main(args: Array<String>) {
    require(args.isNotEmpty()) { "Expected the compiled patches JAR path." }
    require(File(args[0]).isFile) { "Compiled patches JAR was not produced." }
}
