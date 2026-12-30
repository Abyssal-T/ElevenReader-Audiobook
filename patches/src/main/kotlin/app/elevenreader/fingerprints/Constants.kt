package app.elevenreader.fingerprints

import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility

internal val COMPATIBILITY_ELEVEN_READER = Compatibility(
    name = "ElevenReader",
    packageName = "io.elevenlabs.readerapp",
    apkFileType = ApkFileType.APKM,
    targets = listOf(
        AppTarget(version = "1.7.42")
    )
)
