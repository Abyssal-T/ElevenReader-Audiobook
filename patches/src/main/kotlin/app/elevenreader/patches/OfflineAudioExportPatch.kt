package app.elevenreader.patches

import app.elevenreader.fingerprints.AccountScreenUiFingerprint
import app.elevenreader.fingerprints.COMPATIBILITY_ELEVEN_READER
import app.elevenreader.fingerprints.PlayerActionsDownloadTileClickFingerprint
import app.elevenreader.fingerprints.PlayerActionsDownloadTileFingerprint
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.resourceFile
import app.morphe.patcher.patch.resourceXml
import app.morphe.patcher.patch.listApkEntries
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction35c
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction3rc
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference
import app.morphe.patches.all.misc.extension.sharedExtensionPatch

private const val EXPORT_BRIDGE =
    "Lapp/elevenreader/extension/OfflineAudioExportBridge;"

private class NativeLibraryResourceAnchor

private const val CRASH_LOGGER =
    "Lapp/elevenreader/extension/CrashLogProvider;"

private object ElevenReaderApplicationAttachBaseContextFingerprint : Fingerprint(
    custom = { method, classDef ->
        method.name == "attachBaseContext" &&
            method.parameterTypes.size == 1 &&
            method.parameterTypes[0] == "Landroid/content/Context;" &&
            method.returnType == "V" &&
            classDef.type == "Lcom/pairip/application/Application;"
    },
)

/**
 * The generic Morphe Utils.setContext() lifecycle hook crashes this target.
 * Instead, capture the real MainActivity instance at the end of its own onCreate.
 */
private object ElevenReaderMainActivityOnCreateFingerprint : Fingerprint(
    custom = { method, classDef ->
        method.name == "onCreate" &&
            method.parameterTypes.size == 1 &&
            method.parameterTypes[0] == "Landroid/os/Bundle;" &&
            method.returnType == "V" &&
            classDef.type == "Lio/elevenlabs/readerapp/MainActivity;"
    },
)


private object PlayerViewModelLoadChapterContentsFingerprint : Fingerprint(
    custom = { method, classDef ->
        classDef.type == "Lio/elevenlabs/readerapp/ui/screens/authenticated/player/PlayerViewModel;" &&
            method.name == "loadChapterContents" &&
            method.parameterTypes == listOf(
                "Ljava/lang/String;", "Ljava/util/List;", "Ljava/util/Set;", "Ljz1;"
            ) &&
            method.returnType == "Ljava/lang/Object;"
    },
)

private object WssStreamingSessionChunkEmitFingerprint : Fingerprint(
    custom = { method, classDef ->
        classDef.type == "Lio/elevenlabs/data/services/WssStreamingSession\$1\$4;" &&
            method.name == "emit" &&
            method.parameterTypes == listOf(
                "Lio/elevenlabs/data/model/response/EnrichedAudioChunk;", "Ljz1;"
            ) &&
            method.returnType == "Ljava/lang/Object;"
    },
)

private object StreamingApiVoiceIdUriFingerprint : Fingerprint(
    // The crash stack identifies this helper by its stable, unobfuscated name.
    // Its Uri can be held in a local register rather than passed as a parameter,
    // so match the exact helper and patch the receiver at the getQueryParameter call.
    custom = { method, classDef ->
        classDef.type == "Lio/elevenlabs/data/services/StreamingApiChunkFlowFactory;" &&
            method.name == "ensureVoiceIdQueryParam" &&
            method.implementation?.instructions?.any { instruction ->
                instruction is com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction &&
                    (instruction.reference as? com.android.tools.smali.dexlib2.iface.reference.MethodReference)?.let { reference ->
                        reference.definingClass == "Landroid/net/Uri;" &&
                            reference.name == "getQueryParameter" &&
                            reference.parameterTypes == listOf("Ljava/lang/String;") &&
                            reference.returnType == "Ljava/lang/String;"
                    } == true
            } == true
    },
)

private val elevenReaderExtensionPatch = sharedExtensionPatch("extension")

val offlineAudioExportPatch = patch(
    name = "Export audiobook",
    description = "Captures silent normal-playback audio in a persistent background job and assembles resumable M4B audiobooks on-device."
) {
    compatibleWith(COMPATIBILITY_ELEVEN_READER)
    dependsOn(elevenReaderExtensionPatch)

    execute {
        // The .mpe extension contributes WorkManager DEX, but its AAR manifest is not
        // merged into the host APK. Add the runtime components WorkManager needs, using
        // literal enabled values so the host resource table is not asked to resolve the
        // WorkManager AAR's unmerged @bool resource IDs.
        resourceXml("AndroidManifest.xml").use { manifest ->
            val application = manifest.elements("application").firstOrNull()
                ?: error("ElevenReader manifest has no application element.")
            val permissions = listOf(
                "android.permission.WAKE_LOCK",
                "android.permission.ACCESS_NETWORK_STATE",
                "android.permission.RECEIVE_BOOT_COMPLETED",
                "android.permission.FOREGROUND_SERVICE",
                "android.permission.FOREGROUND_SERVICE_DATA_SYNC",
                "android.permission.RUN_USER_INITIATED_JOBS"
            )
            permissions.forEach { permission ->
                if (manifest.elements("uses-permission").none {
                        it.attribute("android:name") == permission
                    }
                ) {
                    manifest.root.insertChild(application.index, "uses-permission") {
                        setAttribute("android:name", permission)
                    }
                }
            }

            fun ensureService(name: String, configure: app.morphe.patcher.xml.XmlElement.() -> Unit) {
                val service = application.elements("service").firstOrNull {
                    it.attribute("android:name") == name
                } ?: application.appendChild("service")
                service.setAttribute("android:name", name)
                service.configure()
            }
            fun ensureReceiver(name: String, configure: app.morphe.patcher.xml.XmlElement.() -> Unit) {
                val receiver = application.elements("receiver").firstOrNull {
                    it.attribute("android:name") == name
                } ?: application.appendChild("receiver")
                receiver.setAttribute("android:name", name)
                receiver.configure()
            }

            ensureService("androidx.work.impl.background.systemjob.SystemJobService") {
                setAttribute("android:permission", "android.permission.BIND_JOB_SERVICE")
                setAttribute("android:exported", "true")
                setAttribute("android:enabled", "true")
                setAttribute("android:directBootAware", "false")
            }
            ensureService("androidx.work.impl.foreground.SystemForegroundService") {
                setAttribute("android:exported", "false")
                setAttribute("android:enabled", "true")
                setAttribute("android:directBootAware", "false")
                setAttribute("android:foregroundServiceType", "dataSync")
            }
            ensureService("app.elevenreader.extension.PlaybackExportJobService") {
                setAttribute("android:permission", "android.permission.BIND_JOB_SERVICE")
                setAttribute("android:exported", "false")
                setAttribute("android:enabled", "true")
                setAttribute("android:directBootAware", "false")
            }
            ensureReceiver("app.elevenreader.extension.PlaybackExportCancelReceiver") {
                setAttribute("android:exported", "false")
                setAttribute("android:enabled", "true")
            }
            ensureReceiver("androidx.work.impl.utils.ForceStopRunnable\$BroadcastReceiver") {
                setAttribute("android:enabled", "true")
                setAttribute("android:exported", "false")
                setAttribute("android:directBootAware", "false")
            }
            ensureReceiver("androidx.work.impl.background.systemalarm.RescheduleReceiver") {
                setAttribute("android:enabled", "false")
                setAttribute("android:exported", "false")
                setAttribute("android:directBootAware", "false")
                if (elements("intent-filter").none()) {
                    appendChild("intent-filter") {
                        appendChild("action") {
                            setAttribute("android:name", "android.intent.action.BOOT_COMPLETED")
                        }
                    }
                }
            }
        }

        // Morphe .mpe extensions merge DEX, not AAR JNI payloads. Copy the
        // FFmpegKit native libraries into the target APK before patch execution.
        val loader = NativeLibraryResourceAnchor::class.java.classLoader
            ?: Thread.currentThread().contextClassLoader
            ?: error("Could not resolve the patch resource class loader.")
        val manifestStream = loader.getResourceAsStream("native/ffmpeg-libs.txt")
            ?: error("Bundled FFmpegKit native-library manifest is missing.")
        val nativeLibraries = manifestStream.bufferedReader().use { reader ->
            reader.readLines().filter { it.isNotBlank() }
        }
        require(nativeLibraries.isNotEmpty()) { "Bundled FFmpegKit native-library list is empty." }
        val existingEntries = listApkEntries("lib/").toSet()
        loader.getResourceAsStream("native/THIRD-PARTY-NOTICES.txt")?.use { notices ->
            val target = resourceFile("assets/ffmpegkit/THIRD-PARTY-NOTICES.txt", false)
            target.parentFile?.mkdirs()
            target.outputStream().use { destination -> notices.copyTo(destination) }
        }
        for (relativePath in nativeLibraries) {
            val parts = relativePath.split("/")
            require(parts.size == 2 && parts[0].matches(Regex("[A-Za-z0-9_-]+"))
                && parts[1].matches(Regex("lib[A-Za-z0-9_+]+\\.so"))) {
                "Invalid FFmpegKit native-library resource path: $relativePath"
            }
            val targetPath = "lib/$relativePath"
            // Reuse the app's C++ runtime when present; never replace a
            // native runtime that ElevenReader's own libraries may depend on.
            if (parts[1] == "libc++_shared.so" && targetPath in existingEntries) continue
            require(targetPath !in existingEntries) {
                "The target APK already contains $targetPath; refusing to replace a native library."
            }
            val input = loader.getResourceAsStream("native/$relativePath")
                ?: error("Bundled FFmpegKit library is missing: $relativePath")
            val target = resourceFile(targetPath, false)
            target.parentFile?.mkdirs()
            input.use { source ->
                target.outputStream().use { destination -> source.copyTo(destination) }
            }
        }

        // Startup diagnostics only; original licensing and integrity checks remain unchanged.
        ElevenReaderApplicationAttachBaseContextFingerprint.method.addInstructions(
            0,
            """
                invoke-static { p1 }, $CRASH_LOGGER->initialize(Landroid/content/Context;)V
                invoke-static { p1 }, $CRASH_LOGGER->beforePairIpLicense(Landroid/content/Context;)V
            """
        )
        ElevenReaderApplicationAttachBaseContextFingerprint.method.addInstructions(
            2,
            """
                invoke-static { p1 }, $CRASH_LOGGER->afterPairIpLicense(Landroid/content/Context;)V
            """
        )

        // Target-specific Activity handoff; deliberately avoids Utils.setContext().
        val activityMethod = ElevenReaderMainActivityOnCreateFingerprint.method
        require(activityMethod.implementation != null) {
            "MainActivity.onCreate has no implementation; refusing unsafe Activity injection."
        }
        // Capture the Activity reference at method entry. setActivity only stores a
        // weak reference; UI/export work is deferred until DownloadTile supplies ReadMeta.
        activityMethod.addInstructions(
            0,
            """
                invoke-static { p0 }, $EXPORT_BRIDGE->setActivity(Landroid/app/Activity;)V
            """
        )

        // Add diagnostics access on the account/settings page.
        val accountSettingsMethod = AccountScreenUiFingerprint.method
        require((accountSettingsMethod.accessFlags and 0x8) != 0 &&
            accountSettingsMethod.parameterTypes.size == 5 &&
            accountSettingsMethod.returnType == "V") {
            "AccountScreenUI no longer matches the verified ElevenReader 1.7.42 signature."
        }
        accountSettingsMethod.addInstructions(
            0,
            """
                invoke-static {}, $EXPORT_BRIDGE->showSettingsDiagnosticsEntry()V
            """
        )

        // Capture the app-owned normal playback service. The exporter clones it so
        // its alignment/session state cannot disturb the visible player.
        PlayerViewModelLoadChapterContentsFingerprint.method.addInstructions(
            0,
            """
                invoke-static { p0 }, $EXPORT_BRIDGE->capturePlayerViewModel(Ljava/lang/Object;)V
            """
        )

        // Normalize the actual Uri receiver immediately before the failing
        // getQueryParameter call. The receiver is often a local register, not a
        // method parameter; injecting at method entry therefore misses it.
        val streamingUriMethod = StreamingApiVoiceIdUriFingerprint.method
        val uriQueryCallIndex = streamingUriMethod.implementation?.instructions
            ?.indexOfFirst { instruction ->
                instruction is com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction &&
                    (instruction.reference as? com.android.tools.smali.dexlib2.iface.reference.MethodReference)?.let { reference ->
                        reference.definingClass == "Landroid/net/Uri;" &&
                            reference.name == "getQueryParameter" &&
                            reference.parameterTypes == listOf("Ljava/lang/String;") &&
                            reference.returnType == "Ljava/lang/String;"
                    } == true
            } ?: -1
        require(uriQueryCallIndex >= 0) {
            "Could not locate the Uri.getQueryParameter call in ensureVoiceIdQueryParam."
        }
        val uriQueryInstruction = streamingUriMethod.implementation!!.instructions
            .elementAt(uriQueryCallIndex)
        val uriReceiverRegister = when (uriQueryInstruction) {
            is FiveRegisterInstruction -> {
                require(uriQueryInstruction.registerCount >= 2) {
                    "Uri.getQueryParameter is missing its URI or key register."
                }
                uriQueryInstruction.registerC
            }
            is RegisterRangeInstruction -> {
                require(uriQueryInstruction.registerCount >= 2) {
                    "Uri.getQueryParameter range invoke is missing its URI or key register."
                }
                uriQueryInstruction.startRegister
            }
            else -> error("Unsupported DEX invoke format for Uri.getQueryParameter.")
        }
        val uriKeyRegister = when (uriQueryInstruction) {
            is FiveRegisterInstruction -> uriQueryInstruction.registerD
            is RegisterRangeInstruction -> uriQueryInstruction.startRegister + 1
            else -> error("Unsupported DEX invoke format for Uri.getQueryParameter.")
        }
        // Replace the platform call itself. Do not insert a second URI-normalization
        // call: the guard must be the immediate and only query-parameter operation
        // at this callsite, regardless of whether the incoming URI is hierarchical.
        val safeQueryMethod = ImmutableMethodReference(
            "Lapp/elevenreader/extension/CrashLogProvider;",
            "safeGetQueryParameter",
            listOf("Landroid/net/Uri;", "Ljava/lang/String;"),
            "Ljava/lang/String;"
        )
        val implementation = streamingUriMethod.implementation
            ?: error("ensureVoiceIdQueryParam has no mutable DEX implementation.")
        val guardedCallIndex = uriQueryCallIndex
        when (uriQueryInstruction) {
            is FiveRegisterInstruction -> implementation.replaceInstruction(
                guardedCallIndex,
                BuilderInstruction35c(
                    Opcode.INVOKE_STATIC, 2,
                    uriReceiverRegister, uriKeyRegister, 0, 0, 0, safeQueryMethod
                )
            )
            is RegisterRangeInstruction -> implementation.replaceInstruction(
                guardedCallIndex,
                BuilderInstruction3rc(
                    Opcode.INVOKE_STATIC_RANGE,
                    uriReceiverRegister, 2, safeQueryMethod
                )
            )
            else -> error("Unsupported DEX invoke format for Uri.getQueryParameter.")
        }
        val guardedInstruction = implementation.instructions.elementAt(guardedCallIndex)
        val guardedReference = (guardedInstruction as?
            com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction)?.reference as?
            com.android.tools.smali.dexlib2.iface.reference.MethodReference
        require(guardedReference != null &&
            guardedReference.definingClass == "Lapp/elevenreader/extension/CrashLogProvider;" &&
            guardedReference.name == "safeGetQueryParameter" &&
            guardedReference.parameterTypes == listOf("Landroid/net/Uri;", "Ljava/lang/String;") &&
            guardedReference.returnType == "Ljava/lang/String;") {
            "The opaque-URI-safe query guard was not installed at the original DEX callsite."
        }

        // Capture enriched MP3 + character-alignment events only for the tagged,
        // patch-owned streaming sessions. Ordinary player streams are untouched.
        WssStreamingSessionChunkEmitFingerprint.method.addInstructions(
            0,
            """
                invoke-static { p0, p1 }, $EXPORT_BRIDGE->captureEnrichedAudioChunk(Ljava/lang/Object;Ljava/lang/Object;)V
            """
        )

        // Confirm the expected Compose parameters before restoring the player hooks.
        val tileMethod = PlayerActionsDownloadTileFingerprint.method
        require((tileMethod.accessFlags and 0x8) != 0) {
            "DownloadTile is no longer a static Compose function."
        }
        require(tileMethod.parameterTypes.size == 6 &&
            tileMethod.parameterTypes[1] == "Lio/elevenlabs/domain/model/ReadMeta;" &&
            tileMethod.returnType == "V") {
            "DownloadTile's verified 1.7.42 ReadMeta/Compose signature changed; refusing unsafe hook."
        }
        tileMethod.addInstructions(
            0,
            """
                invoke-static { p1 }, $EXPORT_BRIDGE->setCurrentReadMeta(Ljava/lang/Object;)V
            """
        )

        val clickMethod = PlayerActionsDownloadTileClickFingerprint.method
        require((clickMethod.accessFlags and 0x8) != 0) {
            "DownloadTile click handler is no longer static."
        }
        require(clickMethod.parameterTypes == listOf(
            "Lyv3;",
            "Lio/elevenlabs/readerapp/ui/screens/authenticated/player/DownloadAction;"
        )) {
            "DownloadTile click handler's verified 1.7.42 callback/action signature changed; refusing unsafe injection."
        }
        require(clickMethod.returnType == "Lvta;") {
            "DownloadTile click handler no longer returns the verified Kotlin Unit type; refusing unsafe callback injection."
        }
        val castUnit = "check-cast p0, Lvta;"
        clickMethod.addInstructions(
            0,
            """
                invoke-static { p0, p1 }, $EXPORT_BRIDGE->dispatchDownloadAction(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;
                move-result-object p0
                $castUnit
                return-object p0
            """
        )
    }
}
