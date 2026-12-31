package app.elevenreader.extension;

/** Regression tests for strict playback chunk completion. */
public final class PlaybackChunkSequenceSmokeTest {
    private static void check(boolean expected, boolean actual, String name) {
        if (expected != actual) throw new AssertionError(name + ": expected " + expected + " got " + actual);
    }

    public static void main(String[] args) {
        check(true, PlaybackChunkSequence.isComplete(
                new int[]{0}, new long[]{0}, new long[]{12}, new boolean[]{true}), "single chunk");
        check(true, PlaybackChunkSequence.isComplete(
                new int[]{0, 1, 2}, new long[]{0, 12, 27}, new long[]{12, 27, 44},
                new boolean[]{false, false, true}), "contiguous multi-chunk");
        check(false, PlaybackChunkSequence.isComplete(
                new int[]{0, 1}, new long[]{0, 13}, new long[]{12, 24},
                new boolean[]{false, true}), "gap");
        check(false, PlaybackChunkSequence.isComplete(
                new int[]{0, 1}, new long[]{0, 11}, new long[]{12, 24},
                new boolean[]{false, true}), "overlap");
        check(false, PlaybackChunkSequence.isComplete(
                new int[]{0, 2}, new long[]{0, 12}, new long[]{12, 24},
                new boolean[]{false, true}), "missing chunk index");
        check(false, PlaybackChunkSequence.isComplete(
                new int[]{0, 1}, new long[]{0, 12}, new long[]{12, 24},
                new boolean[]{true, true}), "early final marker");
        check(false, PlaybackChunkSequence.isComplete(
                new int[]{0, 1}, new long[]{0, 12}, new long[]{12, 24},
                new boolean[]{false, false}), "missing final marker");
        check(false, PlaybackChunkSequence.isComplete(
                new int[]{0}, new long[]{0}, new long[]{0}, new boolean[]{true}), "empty range");
        check(false, PlaybackChunkSequence.isComplete(
                new int[]{}, new long[]{}, new long[]{}, new boolean[]{}), "empty chapter");
        System.out.println("PlaybackChunkSequenceSmokeTest passed.");
    }
}
