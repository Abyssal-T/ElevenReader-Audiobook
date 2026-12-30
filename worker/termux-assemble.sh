#!/data/data/com.termux/files/usr/bin/bash
set -euo pipefail

# Can be run from a cloned repository or piped directly from the GitHub raw URL.
if [ "$#" -lt 1 ]; then
  read -r -p "Path to ElevenReader .elevenexport.zip: " ARCHIVE
else
  ARCHIVE="$1"
fi
if [ ! -f "$ARCHIVE" ]; then
  echo "Archive not found: $ARCHIVE" >&2
  echo "Run termux-setup-storage once, then use ~/storage/downloads/<book>.elevenexport.zip" >&2
  exit 2
fi
ARCHIVE="$(realpath "$ARCHIVE")"

MISSING=()
for command_name in python ffmpeg git; do
  command -v "$command_name" >/dev/null 2>&1 || MISSING+=("$command_name")
done
if [ "${#MISSING[@]}" -gt 0 ]; then
  pkg update -y
  pkg install -y "${MISSING[@]}"
fi

if [ -f "worker/assemble_offline_export.py" ]; then
  REPO_ROOT="$PWD"
else
  REPO_ROOT="$HOME/ElevenReader-Audiobook"
  if [ ! -f "$REPO_ROOT/worker/assemble_offline_export.py" ]; then
    rm -rf "$REPO_ROOT"
    git clone --depth 1 https://github.com/Abyssal-T/ElevenReader-Audiobook.git "$REPO_ROOT"
  fi
fi

OUTPUT="${2:-$(dirname "$ARCHIVE")/$(basename "${ARCHIVE%.elevenexport.zip}").m4b}"
BITRATE="${BITRATE:-96k}"

python "$REPO_ROOT/worker/assemble_offline_export.py" "$ARCHIVE" "$OUTPUT" --bitrate "$BITRATE"
echo "M4B created: $OUTPUT"
