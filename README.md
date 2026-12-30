# ElevenReader Audiobook Export — Morphe patches

An experimental, device-side Morphe patch project for ElevenReader Android. The goal is to add a resumable, chapter-by-chapter audiobook export workflow for an EPUB already imported into ElevenReader.

## Target and scope

- Inspected app: ElevenReader Android 1.7.42
- Package: `io.elevenlabs.readerapp`
- Primary validation device: Samsung Galaxy S23 Ultra (SM-S918U), Android 17 / SDK 37
- Patch framework: [Morphe](https://github.com/MorpheApp)

The intended workflow is to use ElevenReader's own supported narration/offline-download pipeline, persist completed chapter audio and alignment, then assemble a chaptered M4B with metadata and cover art. The exporter must stream data to disk and support recovery; it must not hold an entire long book in memory.

## Important constraints

- Preserve ElevenReader subscription, credit, quota, account eligibility, and server-side checks.
- Do not bypass paywalls, DRM, or service restrictions.
- Do not assume bulk generation is faster than real time; measure the supported pipeline's actual throughput.
- Do not commit APKs, decompiled app code, personal account data, generated audio, or signing secrets.

## Current status

**The first experimental Morphe bundle now builds successfully in GitHub Actions.** This is a patch bundle (`.mpp`), not a patched APK. It contains version-locked hooks around ElevenReader's offline chapter stream and chapter-ready callbacks, plus a runtime extension that mirrors completed chunk JSON/preroll files and records chapter character offsets. The fingerprints have not yet been applied to the uploaded APK, and on-device behavior is not yet verified.

The inspected app contains a promising offline bulk-download path: `OfflineReadsService.downloadAllChapters(...)`, used by `DownloadReadUseCaseImpl.startAllChapters(...)`. Imported reads appear as normal read records, but eligibility for a real imported EPUB still needs on-device verification. Completed offline TTS chunks are stored in app-private storage as structured `EnrichedAudioChunk` JSON records with alignment and audio payloads.

See [TARGET_ANALYSIS.md](TARGET_ANALYSIS.md) for the inspected classes and [IMPLEMENTATION_PLAN.md](IMPLEMENTATION_PLAN.md) for the staged work.

## Development

This repository follows the official [Morphe patches template](https://github.com/MorpheApp/morphe-patches-template). Develop on `dev`, build locally with:

```bash
./gradlew buildAndroid
```

The generated patch bundle is under `patches/build/libs/*.mpp`. Apply it to the original ElevenReader APK using Morphe Desktop/Manager. Do not install a patched build over the original unless the package/signature behavior is understood; keep a backup and use a test device/profile when possible.

## License

GPL-3.0, subject to the upstream template's NOTICE.
