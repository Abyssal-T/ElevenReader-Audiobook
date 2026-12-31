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
import stat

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
    seen_names: set[str] = set()
    destination_root = destination.resolve()
    with zipfile.ZipFile(archive) as source:
        entries = source.infolist()
        if len(entries) > MAX_ARCHIVE_ENTRIES:
            raise M4BAssemblyError("Export archive contains too many files.")
        for entry in entries:
            name = entry.filename
            if not name or "\\" in name or name.startswith("/"):
                raise M4BAssemblyError("Export archive contains an unsafe path.")
            normalized = name.rstrip("/")
            if normalized in seen_names:
                raise M4BAssemblyError("Export archive contains duplicate paths.")
            seen_names.add(normalized)
            target = (destination / name).resolve()
            if destination_root not in target.parents and target != destination_root:
                raise M4BAssemblyError("Export archive contains an unsafe path.")
            unix_mode = (entry.external_attr >> 16) & 0xFFFF
            if stat.S_ISLNK(unix_mode):
                raise M4BAssemblyError("Export archive contains a symbolic link.")
            if entry.is_dir():
                target.mkdir(parents=True, exist_ok=True)
                continue
            total += entry.file_size
            if total > MAX_ARCHIVE_UNCOMPRESSED_BYTES:
                raise M4BAssemblyError("Export archive exceeds the 64 GiB safety limit.")
            target.parent.mkdir(parents=True, exist_ok=True)
            copied = 0
            with source.open(entry) as input_stream, target.open("xb") as output_stream:
                while True:
                    chunk = input_stream.read(1024 * 1024)
                    if not chunk:
                        break
                    copied += len(chunk)
                    if copied > entry.file_size or copied > MAX_ARCHIVE_UNCOMPRESSED_BYTES:
                        raise M4BAssemblyError("Export archive entry exceeded its declared size.")
                    output_stream.write(chunk)
            if copied != entry.file_size:
                raise M4BAssemblyError("Export archive entry size does not match its directory record.")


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

        def optional_metadata(key: str) -> str:
            encoded = props.get(key, "").strip()
            if not encoded:
                return ""
            try:
                return base64.b64decode(encoded, validate=True).decode("utf-8").strip()
            except Exception as exc:
                raise M4BAssemblyError(f"{key} metadata is invalid.") from exc

        author = optional_metadata("bookAuthor")
        narrator = optional_metadata("bookNarrator")
        language = optional_metadata("bookLanguage")
        genre = optional_metadata("bookGenre")
        publication_date = optional_metadata("bookPublicationDate")
        description = optional_metadata("bookDescription")
        if not props.get("readId", "").strip() or not props.get("voiceId", "").strip():
            raise M4BAssemblyError("Book or voice identity is missing from the export manifest.")
        try:
            total = int(props.get("totalChapters", "-1"))
            count = int(props.get("completedCount", "-1"))
        except ValueError as exc:
            raise M4BAssemblyError("Chapter counts in the export manifest are invalid.") from exc
        if total <= 0 or total > 100_000 or count < 0 or count > total or count != total:
            raise M4BAssemblyError(
                f"Whole-book export is incomplete: manifest has {count} of {total} chapters."
            )

        completed = []
        seen_indices: set[int] = set()
        seen_filenames: set[str] = set()
        for index in range(count):
            fields = props.get(f"completed.{index}", "").split("|")
            if len(fields) != 6:
                raise M4BAssemblyError(f"Chapter checkpoint {index + 1} is malformed.")
            try:
                chapter_index = int(fields[0])
                expected_size = int(fields[2])
                chunk_count = int(fields[3])
            except ValueError as exc:
                raise M4BAssemblyError(f"Chapter checkpoint {index + 1} contains invalid numeric fields.") from exc
            filename = fields[1]
            if Path(filename).name != filename or filename in {"", ".", ".."} or "\\" in filename:
                raise M4BAssemblyError("Chapter output filename is unsafe.")
            if filename in seen_filenames:
                raise M4BAssemblyError("Chapter manifest contains duplicate output filenames.")
            if chapter_index < 0 or chapter_index >= total or chapter_index in seen_indices:
                raise M4BAssemblyError("Chapter manifest contains an invalid or duplicate chapter index.")
            if expected_size <= 0 or chunk_count <= 0:
                raise M4BAssemblyError(f"Chapter {chapter_index + 1} has invalid size or chunk count.")
            expected_hash = fields[4].lower()
            if len(expected_hash) != 64 or any(ch not in "0123456789abcdef" for ch in expected_hash):
                raise M4BAssemblyError(f"Chapter {chapter_index + 1} has an invalid SHA-256 digest.")
            seen_indices.add(chapter_index)
            seen_filenames.add(filename)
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
        metadata = {"title": title, "album": title, "genre": genre or "Audiobook"}
        if author:
            metadata["artist"] = author
        if narrator:
            metadata["composer"] = narrator
            metadata["performer"] = narrator
        if language:
            metadata["language"] = language
        if publication_date:
            metadata["date"] = publication_date
        if description:
            metadata["comment"] = description
        return assemble_m4b(
            segments=segments,
            metadata=metadata,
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
