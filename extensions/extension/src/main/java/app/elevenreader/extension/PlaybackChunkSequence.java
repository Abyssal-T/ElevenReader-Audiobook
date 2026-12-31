package app.elevenreader.extension;

/**
 * Pure validation for persisted playback chunks. A chapter is complete only
 * when chunks are zero-based, character coverage is contiguous from zero, and
 * exactly the final chunk carries the terminal marker.
 */
public final class PlaybackChunkSequence {
    private PlaybackChunkSequence() {}

    public static boolean isComplete(int[] indices, long[] starts, long[] ends,
                                     boolean[] finalFlags) {
        if (indices == null || starts == null || ends == null || finalFlags == null) return false;
        int count = indices.length;
        if (count == 0 || starts.length != count || ends.length != count
                || finalFlags.length != count) return false;
        long expectedStart = 0L;
        for (int i = 0; i < count; i++) {
            if (indices[i] != i || starts[i] != expectedStart || ends[i] <= starts[i]) return false;
            if (finalFlags[i] != (i == count - 1)) return false;
            expectedStart = ends[i];
        }
        return true;
    }
}
