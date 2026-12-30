#!/data/data/com.termux/files/usr/bin/bash
set -euo pipefail

# Run from the ElevenReader-Audiobook repository in Termux.
# First run may prompt for shared-storage permission.
if [ "$#" -lt 1 ]; then
  read -r -p "Path to ElevenReader .elevenexport.zip in Downloads: " ARCHIVE
else
  ARCHIVE="$1"
fi

if [ ! -f "$ARCHIVE" ]; then
  echo "Archive not found: $ARCHIVE" >&2
  exit 2
fi

if ! command -v ffmpeg >/dev/null 2>&1 || ! command -v python >/dev/null 2>&1; then
  pkg update -y
  pkg install -y python ffmpeg
fi

OUTPUT="${2:-$HOME/storage/downloads/$(basename "${ARCHIVE%.elevenexport.zip}").m4b}"
BITRATE="${BITRATE:-96k}"

python worker/assemble_offline_export.py "$ARCHIVE" "$OUTPUT" --bitrate "$BITRATE"
echo "M4B created: $OUTPUT"
