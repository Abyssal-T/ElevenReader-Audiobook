package app.elevenreader.extension;

import java.io.IOException;

/** Frame-accurate MP3 timestamp index used by the offline chapter exporter. */
/**
 * Maps aligned timestamps to actual MPEG audio frame boundaries. ElevenReader's
 * MP3 output is not guaranteed to be constant-bitrate: frame sizes vary with
 * bitrate, sample rate, MPEG version, and padding. The old 417-byte/1152-sample
 * estimate silently cut VBR streams at incorrect byte offsets.
 */
final class Mp3FrameIndex {
    private static final int[][] MPEG1_BITRATES = {
            {}, {0, 32, 64, 96, 128, 160, 192, 224, 256, 288, 320, 352, 384, 416, 448},
            {0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384},
            {0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320}
    };
    private static final int[][] MPEG2_BITRATES = {
            {}, {0, 32, 48, 56, 64, 80, 96, 112, 128, 144, 160, 176, 192, 224, 256},
            {0, 32, 48, 56, 64, 80, 96, 112, 128, 144, 160, 176, 192, 224, 256},
            {0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160}
    };
    private final int[] offsets;
    private final long[] startsMicros;
    private final int dataEnd;

    private Mp3FrameIndex(int[] offsets, long[] startsMicros, int dataEnd) {
        this.offsets = offsets;
        this.startsMicros = startsMicros;
        this.dataEnd = dataEnd;
    }

    static Mp3FrameIndex parse(byte[] audio) throws IOException {
        if (audio == null || audio.length < 4) throw new IOException("MP3 chunk is too short.");
        int position = 0;
        if (audio.length >= 10 && audio[0] == 'I' && audio[1] == 'D' && audio[2] == '3') {
            int size = ((audio[6] & 0x7f) << 21) | ((audio[7] & 0x7f) << 14)
                    | ((audio[8] & 0x7f) << 7) | (audio[9] & 0x7f);
            long tagEnd = 10L + size + ((audio[5] & 0x10) != 0 ? 10L : 0L);
            if (tagEnd > audio.length) throw new IOException("MP3 ID3 header is truncated.");
            position = (int) tagEnd;
        }

        java.util.ArrayList<Integer> frameOffsets = new java.util.ArrayList<>();
        java.util.ArrayList<Long> frameTimes = new java.util.ArrayList<>();
        long elapsedMicros = 0L;
        while (position + 4 <= audio.length) {
            if (audio[position] == 'T' && audio[position + 1] == 'A'
                    && audio[position + 2] == 'G') break; // ID3v1 footer
            int header = ((audio[position] & 0xff) << 24)
                    | ((audio[position + 1] & 0xff) << 16)
                    | ((audio[position + 2] & 0xff) << 8)
                    | (audio[position + 3] & 0xff);
            if ((header & 0xffe00000) != 0xffe00000) {
                if (frameOffsets.isEmpty()) throw new IOException("MP3 frame sync was not found.");
                // Permit only zero padding after the final complete frame.
                for (int i = position; i < audio.length; i++) {
                    if (audio[i] != 0) throw new IOException("Unexpected data after the final MP3 frame.");
                }
                break;
            }
            int version = (header >>> 19) & 3;
            int layer = (header >>> 17) & 3;
            int bitrateIndex = (header >>> 12) & 15;
            int sampleRateIndex = (header >>> 10) & 3;
            int padding = (header >>> 9) & 1;
            if (version == 1 || layer == 0 || bitrateIndex == 0 || bitrateIndex == 15
                    || sampleRateIndex == 3) {
                throw new IOException("Invalid MPEG audio frame header.");
            }
            boolean mpeg1 = version == 3;
            int layerTable = 4 - layer; // Layer I=3, II=2, III=1
            int bitrateKbps = (mpeg1 ? MPEG1_BITRATES : MPEG2_BITRATES)[layerTable][bitrateIndex];
            int sampleRate = new int[]{44100, 48000, 32000}[sampleRateIndex];
            if (version == 2) sampleRate /= 2;
            else if (version == 0) sampleRate /= 4;
            int samplesPerFrame = layer == 3 ? 384 : (layer == 1 && !mpeg1 ? 576 : 1152);
            int frameLength;
            if (layer == 3) frameLength = ((12 * bitrateKbps * 1000 / sampleRate) + padding) * 4;
            else if (layer == 1 && !mpeg1) frameLength = 72 * bitrateKbps * 1000 / sampleRate + padding;
            else frameLength = 144 * bitrateKbps * 1000 / sampleRate + padding;
            if (frameLength < 4 || position + frameLength > audio.length) {
                throw new IOException("MP3 frame is truncated.");
            }
            boolean metadataFrame = false;
            if (frameOffsets.isEmpty()) {
                int crcBytes = ((header >>> 16) & 1) == 0 ? 2 : 0;
                int channelMode = (header >>> 6) & 3;
                int sideInfoBytes = mpeg1
                        ? (channelMode == 3 ? 17 : 32)
                        : (channelMode == 3 ? 9 : 17);
                int xingOffset = position + 4 + crcBytes + sideInfoBytes;
                metadataFrame = hasMarker(audio, xingOffset, "Xing")
                        || hasMarker(audio, xingOffset, "Info")
                        || hasMarker(audio, position + 36, "VBRI");
            }
            // Xing/Info/VBRI's first frame carries stream metadata, not audible
            // samples. Exclude it from the alignment clock and start the exported
            // chapter at the first real audio frame.
            if (!metadataFrame) {
                frameOffsets.add(position);
                frameTimes.add(elapsedMicros);
                elapsedMicros += (samplesPerFrame * 1000000L) / sampleRate;
            }
            position += frameLength;
        }
        if (frameOffsets.isEmpty()) throw new IOException("No complete MP3 frames were found.");
        frameOffsets.add(position);
        frameTimes.add(elapsedMicros);
        int[] offsets = new int[frameOffsets.size()];
        long[] times = new long[frameTimes.size()];
        for (int i = 0; i < offsets.length; i++) {
            offsets[i] = frameOffsets.get(i);
            times[i] = frameTimes.get(i);
        }
        return new Mp3FrameIndex(offsets, times, position);
    }

    private static boolean hasMarker(byte[] data, int offset, String marker) {
        if (offset < 0 || offset + 4 > data.length) return false;
        for (int i = 0; i < 4; i++) {
            if ((data[offset + i] & 0xff) != marker.charAt(i)) return false;
        }
        return true;
    }

    int byteOffsetAtMillis(long timeMs) {
        if (timeMs <= 0L) return offsets[0];
        long targetMicros = timeMs > Long.MAX_VALUE / 1000L
                ? Long.MAX_VALUE : timeMs * 1000L;
        int low = 0;
        int high = startsMicros.length;
        while (low < high) {
            int middle = (low + high) >>> 1;
            if (startsMicros[middle] <= targetMicros) low = middle + 1;
            else high = middle;
        }
        return offsets[Math.max(0, low - 1)];
    }

    long durationMicros() { return startsMicros[startsMicros.length - 1]; }

    int dataEnd() { return dataEnd; }
}
