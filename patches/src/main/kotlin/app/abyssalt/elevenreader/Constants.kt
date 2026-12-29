package app.abyssalt.elevenreader

import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility

internal object Constants {
    val ELEVENREADER_COMPATIBILITY = Compatibility(
        name = "ElevenReader",
        packageName = "io.elevenlabs.readerapp",
        apkFileType = ApkFileType.APKM,
        appIconColor = 0x171717,
        targets = listOf(
            AppTarget(version = "1.7.42")
        )
    )
}
