from __future__ import annotations

import base64
import hashlib
import json
import subprocess
from pathlib import Path
import tempfile
import unittest
import wave
import zipfile

from assemble_offline_export import M4BAssemblyError, assemble_archive, safe_extract, sha256_file
from m4b_assembler import _should_faststart, assemble_m4b


def make_wav(path: Path, frequency: int, frame_count: int | None = None) -> None:
    import math
    import struct

    rate = 24000
    frames = bytearray()
    for i in range(frame_count if frame_count is not None else rate // 2):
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
            f"bookAuthor={base64.b64encode(b'Test Author').decode()}",
            f"bookNarrator={base64.b64encode(b'Test Narrator').decode()}",
            f"bookLanguage={base64.b64encode(b'en').decode()}",
            f"bookGenre={base64.b64encode(b'Fantasy').decode()}",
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




def make_many_chapter_archive(path: Path, count: int) -> None:
    with tempfile.TemporaryDirectory() as temp:
        root = Path(temp)
        audio = root / "chapter.wav"
        make_wav(audio, 440, frame_count=240)  # One short, valid audio sample per chapter keeps the stress test fast.
        digest = sha256_file(audio)
        size = audio.stat().st_size
        properties = [
            "schema=2",
            f"bookTitle={base64.b64encode(f'{count:,} chapter test'.encode()).decode()}",
            f"readId=test-read-{count}",
            "voiceId=test-voice",
            f"totalChapters={count}",
            f"completedCount={count}",
        ]
        with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as archive:
            for index in range(count):
                filename = f"chapter-{index:04d}.wav"
                title = base64.b64encode(f"Chapter {index + 1}".encode()).decode()
                properties.append(
                    f"completed.{index}={index}|{filename}|{size}|1|{digest}|{title}"
                )
                archive.write(audio, filename)
            archive.writestr(
                "export-manifest.properties",
                "\n".join(properties) + "\n"
            )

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

    def test_safe_extract_rejects_duplicate_paths(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            archive_path = root / "duplicate.zip"
            with zipfile.ZipFile(archive_path, "w") as archive:
                archive.writestr("chapter.mp3", b"first")
                archive.writestr("chapter.mp3", b"second")
            with self.assertRaisesRegex(M4BAssemblyError, "duplicate paths"):
                safe_extract(archive_path, root / "out")

    def test_safe_extract_rejects_windows_path_separators(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            archive_path = root / "windows-path.zip"
            with zipfile.ZipFile(archive_path, "w") as archive:
                archive.writestr("..\\escape.txt", b"unsafe")
            with self.assertRaisesRegex(M4BAssemblyError, "unsafe path"):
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
            first_entry_index = next(i for i, line in enumerate(lines) if line.startswith("completed.0="))
            second_entry_index = next(i for i, line in enumerate(lines) if line.startswith("completed.1="))
            first_name = lines[first_entry_index].split("=", 1)[1].split("|")[1]
            second = lines[second_entry_index].split("=", 1)[1].split("|")
            second[1] = first_name
            lines[second_entry_index] = "completed.1=" + "|".join(second)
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

    def test_large_books_skip_faststart_second_full_file_copy(self):
        self.assertTrue(_should_faststart(15 * 60 * 60 * 1000, "96k"))
        self.assertFalse(_should_faststart(450 * 60 * 60 * 1000, "96k"))

    def test_aac_chapters_are_stream_copied_into_m4b(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            wav = root / "source.wav"
            aac = root / "chapter.m4a"
            output = root / "chaptered.m4b"
            make_wav(wav, 440)
            subprocess.run(
                ["ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-i", str(wav),
                 "-c:a", "aac", "-b:a", "96k", str(aac)],
                check=True, capture_output=True,
            )
            digest = sha256_file(aac)
            result = assemble_m4b(
                segments=[{
                    "chapter_id": "aac-chapter", "chapter_title": "AAC Chapter",
                    "chapter_ordinal": 0, "source_chapter_ordinal": 0,
                    "segment_ordinal": 0, "path": str(aac), "sha256": digest,
                }],
                metadata={"title": "AAC copy test"},
                output_path=output,
            )
            self.assertEqual(result["audio_codec"], "aac")
            self.assertTrue(output.is_file())
            def packet_hashes(path: Path) -> list[str]:
                probe = subprocess.run(
                    ["ffprobe", "-v", "error", "-select_streams", "a:0",
                     "-show_packets", "-show_entries", "packet=data_hash",
                     "-show_data_hash", "sha256", "-of", "csv=p=0", str(path)],
                    check=True, capture_output=True, text=True,
                )
                return [line.split(",", 1)[0].strip() for line in probe.stdout.splitlines() if line.strip()]
            self.assertEqual(packet_hashes(aac), packet_hashes(output))

    def test_assembler_preserves_three_thousand_chapters(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            archive_path = root / "three-thousand.zip"
            output = root / "three-thousand.m4b"
            make_many_chapter_archive(archive_path, 3000)
            result = assemble_archive(archive_path, output, "64k")
            self.assertTrue(output.is_file())
            self.assertEqual(result["chapter_count"], 3000)
            self.assertEqual(result["generated_chapter_count"], 3000)

    def test_assembler_preserves_ten_thousand_chapters(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            archive_path = root / "ten-thousand.zip"
            output = root / "ten-thousand.m4b"
            make_many_chapter_archive(archive_path, 10_000)
            result = assemble_archive(archive_path, output, "64k")
            self.assertTrue(output.is_file())
            self.assertEqual(result["chapter_count"], 10_000)
            self.assertEqual(result["generated_chapter_count"], 10_000)
            probe = subprocess.run(
                ["ffprobe", "-v", "error", "-show_chapters", "-of", "json", str(output)],
                check=True, capture_output=True, text=True,
            )
            chapters = json.loads(probe.stdout).get("chapters", [])
            self.assertEqual(len(chapters), 10_000)
            self.assertEqual(chapters[-1]["tags"]["title"], "Chapter 10000")

    def test_complete_archive_builds_chaptered_m4b(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            archive_path = root / "complete.zip"
            output = root / "book.m4b"
            make_archive(archive_path, [0, 1])
            cover = root / "cover.jpg"
            subprocess.run(
                ["ffmpeg", "-hide_banner", "-loglevel", "error", "-f", "lavfi",
                 "-i", "color=c=blue:s=32x32", "-frames:v", "1", str(cover), "-y"],
                check=True, capture_output=True,
            )
            with zipfile.ZipFile(archive_path, "a", compression=zipfile.ZIP_DEFLATED) as archive:
                archive.write(cover, "cover.jpg")
            result = assemble_archive(archive_path, output, "64k")
            self.assertTrue(output.is_file())
            self.assertGreater(output.stat().st_size, 0)
            self.assertEqual(result["chapter_count"], 2)
            self.assertEqual(result["generated_chapter_count"], 2)
            probe = subprocess.run(
                ["ffprobe", "-v", "error", "-show_entries",
                 "format_tags=artist,composer,genre:stream=codec_type:stream_tags=language:stream_disposition=attached_pic", "-of", "json", str(output)],
                check=True, capture_output=True, text=True,
            )
            probe_data = json.loads(probe.stdout)
            tags = probe_data.get("format", {}).get("tags", {})
            audio_stream = next(
                stream for stream in probe_data.get("streams", []) if stream.get("codec_type") == "audio"
            )
            stream_tags = audio_stream.get("tags", {})
            self.assertEqual(tags.get("artist"), "Test Author")
            self.assertEqual(tags.get("composer"), "Test Narrator")
            self.assertEqual(stream_tags.get("language"), "eng")
            self.assertEqual(tags.get("genre"), "Fantasy")
            self.assertTrue(any(
                stream.get("codec_type") == "video"
                and stream.get("disposition", {}).get("attached_pic") == 1
                for stream in probe_data.get("streams", [])
            ), msg=probe.stdout)

            chapter_probe = subprocess.run(
                ["ffprobe", "-v", "error", "-show_chapters", "-show_entries",
                 "format=duration", "-of", "json", str(output)],
                check=True, capture_output=True, text=True,
            )
            chapter_data = json.loads(chapter_probe.stdout)
            chapters = chapter_data.get("chapters", [])
            self.assertEqual(len(chapters), 2)
            self.assertEqual(chapters[0].get("tags", {}).get("title"), "Chapter 1")
            self.assertEqual(chapters[1].get("tags", {}).get("title"), "Chapter 2")
            self.assertGreater(float(chapters[0]["end_time"]), float(chapters[0]["start_time"]))
            self.assertGreater(float(chapters[1]["end_time"]), float(chapters[1]["start_time"]))
            self.assertGreaterEqual(float(chapters[1]["start_time"]), float(chapters[0]["end_time"]) - 0.1)
            self.assertLessEqual(
                float(chapters[-1]["end_time"]),
                float(chapter_data.get("format", {}).get("duration", 0)) + 0.5,
            )


if __name__ == "__main__":
    unittest.main(verbosity=2)
