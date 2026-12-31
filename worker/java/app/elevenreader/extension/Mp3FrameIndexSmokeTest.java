package app.elevenreader.extension;

import java.nio.file.Files;
import java.nio.file.Path;

/** Standalone CI smoke test for the exact MP3 parser shipped in the Android extension. */
public final class Mp3FrameIndexSmokeTest {
    public static void main(String[] args) throws Exception {
        if (args.length == 0 || args.length % 2 != 0) {
            throw new IllegalArgumentException("Pass MP3 path and ffprobe duration pairs.");
        }
        for (int i = 0; i < args.length; i += 2) {
            Path path = Path.of(args[i]);
            double expectedSeconds = Double.parseDouble(args[i + 1]);
            byte[] bytes = Files.readAllBytes(path);
            Mp3FrameIndex index = Mp3FrameIndex.parse(bytes);
            double actualSeconds = index.durationMicros() / 1_000_000d;
            // FFprobe may report a gapless-trimmed duration while this index measures
            // complete encoded frames. Allow encoder delay/padding (a few MP3 frames),
            // but still reject frame-table or sample-rate errors.
            if (actualSeconds < 4.8d || actualSeconds > 5.2d
                    || Math.abs(actualSeconds - expectedSeconds) > 0.15d) {
                throw new AssertionError(path + ": parsed frame duration " + actualSeconds
                        + "s differs materially from ffprobe " + expectedSeconds + "s");
            }
            int start = index.byteOffsetAtMillis(0L);
            int oneSecond = index.byteOffsetAtMillis(1000L);
            int fourSeconds = index.byteOffsetAtMillis(4000L);
            if (start <= 0 || start >= oneSecond || oneSecond >= fourSeconds
                    || fourSeconds >= index.dataEnd() || index.dataEnd() > bytes.length) {
                throw new AssertionError(path + ": invalid frame-boundary index");
            }
            System.out.println(path.getFileName() + ": " + actualSeconds
                    + "s, first audible frame at byte " + start);
        }
    }
}
