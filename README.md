# ElevenReader Audiobook

Morphe patch project targeting ElevenReader **1.7.42**.

The intended feature is a player-integrated, resumable export of audio that the
signed-in account has legitimately downloaded using ElevenReader's existing
offline-download functionality. The output target is a chaptered M4B with
book metadata and cover art.

## Current status

This repository now contains the initial Morphe/Gradle project scaffold and
GitHub Actions build workflow. It does **not** yet contain an installable
patch or a working M4B exporter.

See [PATCH_STATUS.md](PATCH_STATUS.md) for confirmed decompilation findings,
remaining bytecode requirements, and implementation sequence.

## Build

The workflow uses Java 21 and Gradle 9.9.4. It is configured to build the
Morphe bundle on pushes to `main`.

## Scope

- Reuse ElevenReader's existing download eligibility, account, quota, and
  offline-download flow.
- Preserve chapter order and alignment data.
- Resume export from already completed local chapter downloads.
- Do not bypass DRM, paywalls, credits, quotas, or server-side restrictions.
