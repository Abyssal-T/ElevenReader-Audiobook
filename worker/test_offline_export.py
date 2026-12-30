from __future__ import annotations

import base64
import hashlib
import json
from pathlib import Path
import tempfile
import unittest
import wave
import zipfile

from assemble_offline_export import M4BAssemblyError, assemble_archive, safe_extract, sha256_file


def make_wav(path: Path, frequency: int) -> None:
    import math
    import struct

    rate = 24000
    frames = bytearray()
    for i in range(rate // 2):
        sample = int(5000 * math.sin(2 * math.pi * frequency * i / rate))
        frames.extend(struct.pack("<h", sample))
    with wave.open(str(path), "wb") as output:
        output.setnchannels(1)
        output.setsampwidth(2)
        output.setframerate(rate)
        output.writeframes(bytes(frames))


def make_archive(path: Path, chapter_indices: list[int]) -> None:
    with tempfile.TemporaryDirectory() as temp:
        root = Path(temp)
        rows = []
        for index in chapter_indices:
            audio = root / f"chapter-{index}.wav"
            make_wav(audio, 220 + index * 40)
            digest = sha256_file(audio)
            rows.append((index, audio, digest))
        properties = [
            "schema=2",
            f"bookTitle={base64.b64encode(b'Large test book').decode()}",
            "readId=test-read",
            "voiceId=test-voice",
            "totalChapters=2",
            f"completedCount={len(rows)}",
        ]
        for position, (index, audio, digest) in enumerate(rows):
            properties.append(
                f"completed.{position}={index}|{audio.name}|{audio.stat().st_size}|1|{digest}|"
                + base64.b64encode(f"Chapter {index + 1}".encode()).decode()
            )
        (root / "export-manifest.properties").write_text("\n".join(properties) + "\n", encoding="ascii")
        with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as archive:
            archive.write(root / "export-manifest.properties", "export-manifest.properties")
            for _, audio, _ in rows:
                archive.write(audio, audio.name)


class OfflineExportTests(unittest.TestCase):
    def test_sha256_streams_file(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "data.bin"
            path.write_bytes(b"elevenreader" * 10000)
            self.assertEqual(sha256_file(path), hashlib.sha256(path.read_bytes()).hexdigest())

    def test_safe_extract_rejects_parent_traversal(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            archive_path = root / "unsafe.zip"
            with zipfile.ZipFile(archive_path, "w") as archive:
                archive.writestr("../escape.txt", "no")
            with self.assertRaises(M4BAssemblyError):
                safe_extract(archive_path, root / "out")

    def test_assembler_rejects_missing_chapter_even_when_count_matches(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            archive_path = root / "incomplete.zip"
            make_archive(archive_path, [1, 2])
            with self.assertRaisesRegex(M4BAssemblyError, "invalid or duplicate chapter index"):
                assemble_archive(archive_path, root / "out.m4b")

    def test_assembler_rejects_duplicate_chapter_filenames(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            source = root / "source.zip"
            archive_path = root / "duplicate.zip"
            make_archive(source, [0, 1])
            with zipfile.ZipFile(source, "r") as original:
                entries = {name: original.read(name) for name in original.namelist()}
            lines = entries["export-manifest.properties"].decode("ascii").splitlines()
            first_name = lines[6].split("|")[1]
            second = lines[7].split("|")
            second[1] = first_name
            lines[7] = "|".join(second)
            entries["export-manifest.properties"] = ("\n".join(lines) + "\n").encode("ascii")
            with zipfile.ZipFile(archive_path, "w", compression=zipfile.ZIP_DEFLATED) as output:
                for name, data in entries.items():
                    output.writestr(name, data)
            with self.assertRaisesRegex(M4BAssemblyError, "duplicate output filenames"):
                assemble_archive(archive_path, root / "out.m4b")

    def test_assembler_rejects_manifest_without_voice_identity(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            source = root / "source.zip"
            archive_path = root / "missing-voice.zip"
            make_archive(source, [0, 1])
            with zipfile.ZipFile(source, "r") as original:
                entries = {name: original.read(name) for name in original.namelist()}
            manifest = entries["export-manifest.properties"].decode("ascii")
            entries["export-manifest.properties"] = (
                "\n".join(line for line in manifest.splitlines() if not line.startswith("voiceId=")) + "\n"
            ).encode("ascii")
            with zipfile.ZipFile(archive_path, "w", compression=zipfile.ZIP_DEFLATED) as output:
                for name, data in entries.items():
                    output.writestr(name, data)
            with self.assertRaisesRegex(M4BAssemblyError, "identity is missing"):
                assemble_archive(archive_path, root / "out.m4b")

    def test_complete_archive_builds_chaptered_m4b(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            archive_path = root / "complete.zip"
            output = root / "book.m4b"
            make_archive(archive_path, [0, 1])
            result = assemble_archive(archive_path, output, "64k")
            self.assertTrue(output.is_file())
            self.assertGreater(output.stat().st_size, 0)
            self.assertEqual(result["chapter_count"], 2)
            self.assertEqual(result["generated_chapter_count"], 2)


if __name__ == "__main__":
    unittest.main(verbosity=2)
