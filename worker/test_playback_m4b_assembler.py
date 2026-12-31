from __future__ import annotations

import hashlib
import json
import math
from pathlib import Path
import struct
import subprocess
import tempfile
import unittest
import wave

from m4b_assembler import _should_faststart, assemble_m4b


def make_wav(path: Path, frequency: int, frame_count: int | None = None) -> None:
    rate = 24000
    count = frame_count if frame_count is not None else rate // 2
    frames = bytearray()
    for index in range(count):
        sample = int(5000 * math.sin(2 * math.pi * frequency * index / rate))
        frames.extend(struct.pack("<h", sample))
    with wave.open(str(path), "wb") as output:
        output.setnchannels(1)
        output.setsampwidth(2)
        output.setframerate(rate)
        output.writeframes(bytes(frames))


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def segments_for(audio: Path, digest: str, count: int) -> list[dict]:
    return [{
        "chapter_id": f"generated-{index}",
        "chapter_title": f"Chapter {index + 1}",
        "chapter_ordinal": index,
        "source_chapter_ordinal": index,
        "segment_ordinal": 0,
        "path": str(audio),
        "sha256": digest,
    } for index in range(count)]


class PlaybackM4BAssemblerTests(unittest.TestCase):
    def test_large_books_skip_faststart_second_full_file_copy(self):
        self.assertTrue(_should_faststart(15 * 60 * 60 * 1000, "96k"))
        self.assertFalse(_should_faststart(450 * 60 * 60 * 1000, "96k"))

    def test_aac_chapters_are_stream_copied_into_m4b(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            wav, aac, output = root / "source.wav", root / "chapter.m4a", root / "chaptered.m4b"
            make_wav(wav, 440)
            subprocess.run(
                ["ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-i", str(wav),
                 "-c:a", "aac", "-b:a", "96k", str(aac)],
                check=True, capture_output=True,
            )
            result = assemble_m4b(
                segments=[{
                    "chapter_id": "aac-chapter", "chapter_title": "AAC Chapter",
                    "chapter_ordinal": 0, "source_chapter_ordinal": 0,
                    "segment_ordinal": 0, "path": str(aac), "sha256": sha256_file(aac),
                }],
                metadata={"title": "AAC copy test"}, output_path=output,
            )
            self.assertEqual(result["audio_codec"], "aac")
            self.assertTrue(output.is_file())

            def packet_hashes(path: Path) -> list[str]:
                probe = subprocess.run(
                    ["ffprobe", "-v", "error", "-select_streams", "a:0", "-show_packets",
                     "-show_entries", "packet=data_hash", "-show_data_hash", "sha256",
                     "-of", "csv=p=0", str(path)],
                    check=True, capture_output=True, text=True,
                )
                return [line.split(",", 1)[0].strip() for line in probe.stdout.splitlines() if line.strip()]

            self.assertEqual(packet_hashes(aac), packet_hashes(output))

    def test_assembler_preserves_three_thousand_generated_chapters(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            audio, output = root / "chapter.wav", root / "three-thousand.m4b"
            make_wav(audio, 440, frame_count=240)
            result = assemble_m4b(
                segments=segments_for(audio, sha256_file(audio), 3000),
                metadata={"title": "3,000 chapter playback test"},
                output_path=output, bitrate="64k",
            )
            self.assertTrue(output.is_file())
            self.assertEqual(result["chapter_count"], 3000)
            self.assertEqual(result["generated_chapter_count"], 3000)

    def test_assembler_preserves_ten_thousand_generated_chapters(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            audio, output = root / "chapter.wav", root / "ten-thousand.m4b"
            make_wav(audio, 440, frame_count=240)
            result = assemble_m4b(
                segments=segments_for(audio, sha256_file(audio), 10_000),
                metadata={"title": "10,000 chapter playback test"},
                output_path=output, bitrate="64k",
            )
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

    def test_generated_chapters_build_m4b_with_metadata_and_cover(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            first, second, output, cover = (
                root / "chapter-a.wav", root / "chapter-b.wav", root / "book.m4b", root / "cover.jpg"
            )
            make_wav(first, 440)
            make_wav(second, 660)
            subprocess.run(
                ["ffmpeg", "-hide_banner", "-loglevel", "error", "-f", "lavfi",
                 "-i", "color=c=blue:s=32x32", "-frames:v", "1", str(cover), "-y"],
                check=True, capture_output=True,
            )
            segments = []
            for index, audio in enumerate((first, second)):
                segments.append({
                    "chapter_id": f"generated-{index}", "chapter_title": f"Chapter {index + 1}",
                    "chapter_ordinal": index, "source_chapter_ordinal": index, "segment_ordinal": 0,
                    "path": str(audio), "sha256": sha256_file(audio),
                })
            result = assemble_m4b(
                segments=segments,
                metadata={"title": "Generated audiobook", "artist": "Test Author",
                          "composer": "Test Narrator", "performer": "Test Narrator",
                          "language": "en", "genre": "Fantasy"},
                output_path=output, bitrate="64k", cover_image_path=cover,
            )
            self.assertTrue(output.is_file())
            self.assertEqual(result["chapter_count"], 2)
            probe = subprocess.run(
                ["ffprobe", "-v", "error", "-show_entries",
                 "format_tags=artist,composer,genre:stream=codec_type:stream_tags=language:stream_disposition=attached_pic",
                 "-of", "json", str(output)],
                check=True, capture_output=True, text=True,
            )
            data = json.loads(probe.stdout)
            tags = data.get("format", {}).get("tags", {})
            self.assertEqual(tags.get("artist"), "Test Author")
            self.assertEqual(tags.get("composer"), "Test Narrator")
            self.assertEqual(tags.get("genre"), "Fantasy")
            self.assertTrue(any(
                stream.get("codec_type") == "video" and stream.get("disposition", {}).get("attached_pic") == 1
                for stream in data.get("streams", [])
            ), msg=probe.stdout)
            chapter_probe = subprocess.run(
                ["ffprobe", "-v", "error", "-show_chapters", "-show_entries", "format=duration",
                 "-of", "json", str(output)],
                check=True, capture_output=True, text=True,
            )
            chapter_data = json.loads(chapter_probe.stdout)
            chapters = chapter_data.get("chapters", [])
            self.assertEqual(len(chapters), 2)
            self.assertEqual(chapters[0]["tags"]["title"], "Chapter 1")
            self.assertEqual(chapters[1]["tags"]["title"], "Chapter 2")
            self.assertGreater(float(chapters[0]["end_time"]), float(chapters[0]["start_time"]))
            self.assertGreater(float(chapters[1]["end_time"]), float(chapters[1]["start_time"]))
            self.assertLessEqual(float(chapters[-1]["end_time"]),
                                 float(chapter_data.get("format", {}).get("duration", 0)) + 0.5)


if __name__ == "__main__":
    unittest.main(verbosity=2)
