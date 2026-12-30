#!/usr/bin/env python3
"""Assemble a verified ElevenReader offline chapter archive into a chaptered M4B."""
from __future__ import annotations

import argparse
import base64
import hashlib
import json
from pathlib import Path
import tempfile
import zipfile

from m4b_assembler import M4BAssemblyError, assemble_m4b

# 64 GiB leaves room for long audiobooks while still bounding hostile archives.
MAX_ARCHIVE_UNCOMPRESSED_BYTES = 64 * 1024 * 1024 * 1024
MAX_ARCHIVE_ENTRIES = 100_050


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def read_properties(path: Path) -> dict[str, str]:
    values: dict[str, str] = {}
    for line in path.read_text(encoding="ISO-8859-1").splitlines():
        if not line or line.startswith(("#", "!")):
            continue
        key, sep, value = line.partition("=")
        if sep:
            values[key.strip()] = value.strip()
    return values


def safe_extract(archive: Path, destination: Path) -> None:
    total = 0
    with zipfile.ZipFile(archive) as source:
        entries = source.infolist()
        if len(entries) > MAX_ARCHIVE_ENTRIES:
            raise M4BAssemblyError("Export archive contains too many files.")
        for entry in entries:
            target = (destination / entry.filename).resolve()
            if destination.resolve() not in target.parents and target != destination.resolve():
                raise M4BAssemblyError("Export archive contains an unsafe path.")
            if entry.is_dir():
                target.mkdir(parents=True, exist_ok=True)
                continue
            total += entry.file_size
            if total > MAX_ARCHIVE_UNCOMPRESSED_BYTES:
                raise M4BAssemblyError("Export archive exceeds the 4 GiB processing limit.")
            target.parent.mkdir(parents=True, exist_ok=True)
            with source.open(entry) as input_stream, target.open("wb") as output_stream:
                while True:
                    chunk = input_stream.read(1024 * 1024)
                    if not chunk:
                        break
                    output_stream.write(chunk)


def assemble_archive(archive: Path, output: Path, bitrate: str = "128k") -> dict:
    with tempfile.TemporaryDirectory(prefix="elevenreader-export-") as temporary:
        work = Path(temporary)
        safe_extract(archive, work)
        manifest = work / "export-manifest.properties"
        if not manifest.is_file():
            raise M4BAssemblyError("Export manifest is missing.")
        props = read_properties(manifest)
        if props.get("schema") != "2":
            raise M4BAssemblyError("Unsupported export manifest schema.")
        title_encoded = props.get("bookTitle", "")
        try:
            title = base64.b64decode(title_encoded, validate=True).decode("utf-8").strip()
        except Exception as exc:
            raise M4BAssemblyError("Book title in export manifest is invalid.") from exc
        if not title:
            raise M4BAssemblyError("Book title is empty.")
        total = int(props.get("totalChapters", "-1"))
        count = int(props.get("completedCount", "-1"))
        if total <= 0 or count != total:
            raise M4BAssemblyError(
                f"Whole-book export is incomplete: manifest has {count} of {total} chapters."
            )

        completed = []
        for index in range(count):
            fields = props.get(f"completed.{index}", "").split("|")
            if len(fields) != 6:
                raise M4BAssemblyError(f"Chapter checkpoint {index + 1} is malformed.")
            chapter_index = int(fields[0])
            filename = fields[1]
            if Path(filename).name != filename or filename in {"", ".", ".."}:
                raise M4BAssemblyError("Chapter output filename is unsafe.")
            expected_size = int(fields[2])
            chunk_count = int(fields[3])
            expected_hash = fields[4].lower()
            try:
                chapter_title = base64.b64decode(fields[5], validate=True).decode("utf-8").strip()
            except Exception as exc:
                raise M4BAssemblyError(f"Chapter {chapter_index + 1} title is invalid.") from exc
            audio = work / filename
            if not audio.is_file() or audio.stat().st_size != expected_size:
                raise M4BAssemblyError(f"Chapter {chapter_index + 1} audio is missing or truncated.")
            digest = sha256_file(audio)
            if digest != expected_hash or len(expected_hash) != 64:
                raise M4BAssemblyError(f"Chapter {chapter_index + 1} failed SHA-256 verification.")
            if chunk_count <= 0 or not chapter_title:
                raise M4BAssemblyError(f"Chapter {chapter_index + 1} metadata is incomplete.")
            completed.append((chapter_index, chapter_title, audio, digest))

        completed.sort(key=lambda item: item[0])
        if len({item[0] for item in completed}) != count:
            raise M4BAssemblyError("Chapter indices are duplicated.")
        expected_indices = list(range(total))
        actual_indices = [item[0] for item in completed]
        if actual_indices != expected_indices:
            raise M4BAssemblyError(
                "Chapter manifest is not a complete, contiguous sequence: "
                f"expected {total} chapters starting at index 0."
            )
        segments = []
        for ordinal, (source_index, chapter_title, audio, digest) in enumerate(completed):
            segments.append({
                "chapter_id": f"offline-{source_index}",
                "chapter_title": chapter_title,
                "chapter_ordinal": ordinal,
                "source_chapter_ordinal": ordinal,
                "segment_ordinal": 0,
                "path": str(audio),
                "sha256": digest,
            })
        cover = next((p for p in (work / "cover.jpg", work / "cover.jpeg", work / "cover.png") if p.is_file()), None)
        return assemble_m4b(
            segments=segments,
            metadata={"title": title, "album": title, "genre": "Audiobook"},
            output_path=output,
            bitrate=bitrate,
            cover_image_path=cover,
        )


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("archive", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--bitrate", default="128k", choices=("64k", "96k", "128k", "160k", "192k"))
    args = parser.parse_args()
    result = assemble_archive(args.archive, args.output, args.bitrate)
    print(json.dumps(result, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
