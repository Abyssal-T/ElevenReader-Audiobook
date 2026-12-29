package app.abyssalt.elevenreader

import app.morphe.patcher.patch.patch

/**
 * Build-validation patch.
 *
 * This intentionally makes no bytecode changes yet. The target APK's coroutine
 * methods need exact DEX fingerprints before any runtime hook is added.
 */
@Suppress("unused")
val elevenReaderBootstrapPatch = patch(
    name = "ElevenReader audiobook export (experimental)",
    description = "Experimental foundation for resumable chapter audio export.",
    default = false
) {
    compatibleWith(Constants.ELEVENREADER_COMPATIBILITY)
    execute {
        // Intentionally empty until the exact DEX hook and UI entry point are verified.
    }
}
