package dev.minendo.scope;

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Finds frames damaged in transit over USB.
 *
 * When an isochronous packet is lost, UVC payload headers carry no byte offset, so the
 * driver simply appends what arrives next. Everything below the point of loss ends up
 * shifted sideways, leaving one column boundary that steps far harder than any real
 * edge in the picture. That step is what this looks for.
 *
 * Two details matter for accuracy:
 *
 * The damage runs from the point of loss to the bottom of the frame, so the frame is
 * scored in horizontal bands and the worst band decides. Averaging over the full height
 * would dilute a seam that starts low down - measured on a test camera, banding raised
 * the separation between intact and damaged frames from 13x to 34x.
 *
 * The threshold is learned rather than fixed. How much ordinary column-to-column
 * variation a frame has depends on the camera and on what it is pointed at, so a
 * constant tuned on one setup misfires on another. The first {@link #CALIBRATION_FRAMES}
 * frames are measured and the threshold is set relative to their median.
 */
final class SeamDetector {

    /** Frames observed before the threshold is settled. At 30fps, about three seconds. */
    private static final int CALIBRATION_FRAMES = 90;

    /** A seam stands this many times above the frame's ordinary variation. */
    private static final float THRESHOLD_FACTOR = 2.5f;

    /** Floor for the learned threshold, so a featureless scene cannot drive it to zero. */
    private static final float MIN_THRESHOLD = 3.5f;

    /** A seam is also a large step in absolute terms, which rules out flat scenes. */
    private static final float MIN_STEP = 25f;

    private static final int BANDS = 3;
    private static final int ROW_STEP = 8;

    private final float[] calibration = new float[CALIBRATION_FRAMES];
    private int calibrationCount;
    private float threshold;

    private float[][] bandDiff;
    private int[] bandRows;
    private byte[] pixels;

    private float lastScore;
    private float lastStep;
    private int torn;
    private int total;

    /** True once enough frames have been seen to judge the rest. */
    boolean isCalibrated() {
        return calibrationCount >= CALIBRATION_FRAMES;
    }

    float threshold() {
        return threshold;
    }

    float lastScore() {
        return lastScore;
    }

    float lastStep() {
        return lastStep;
    }

    int tornCount() {
        return torn;
    }

    int totalCount() {
        return total;
    }

    void resetCounters() {
        torn = 0;
        total = 0;
    }

    /** Forgets what it learned; call when the stream geometry changes. */
    void reset() {
        calibrationCount = 0;
        threshold = 0f;
        torn = 0;
        total = 0;
    }

    /**
     * @param rgba one frame, RGBA8888, positioned at the start
     * @return true if the frame looks damaged and should not be shown
     */
    boolean isDamaged(ByteBuffer rgba, int width, int height) {
        float score = score(rgba, width, height);
        lastScore = score;
        total++;

        if (calibrationCount < CALIBRATION_FRAMES) {
            calibration[calibrationCount++] = score;
            if (calibrationCount == CALIBRATION_FRAMES) {
                settleThreshold();
            }
            return false; // show everything until the baseline is known
        }

        boolean damaged = score > threshold && lastStep > MIN_STEP;
        if (damaged) {
            torn++;
        }
        return damaged;
    }

    /**
     * The median of observed scores is the frame's ordinary variation: damaged frames
     * are a minority, so they pull the mean but not the median.
     */
    private void settleThreshold() {
        float[] sorted = Arrays.copyOf(calibration, calibrationCount);
        Arrays.sort(sorted);
        float median = sorted[sorted.length / 2];
        threshold = Math.max(median * THRESHOLD_FACTOR, MIN_THRESHOLD);
    }

    private float score(ByteBuffer rgba, int width, int height) {
        final int stride = width * 4;
        final int cols = width - 1;
        final int needed = height * stride;

        if (bandDiff == null || bandDiff[0].length != cols) {
            bandDiff = new float[BANDS][cols];
            bandRows = new int[BANDS];
        }
        if (pixels == null || pixels.length < needed) {
            pixels = new byte[needed];
        }
        for (int b = 0; b < BANDS; b++) {
            Arrays.fill(bandDiff[b], 0f);
            bandRows[b] = 0;
        }

        // One bulk copy: reading a direct buffer row by row costs far more.
        rgba.rewind();
        rgba.get(pixels, 0, needed);
        rgba.rewind();

        for (int y = 0; y < height; y += ROW_STEP) {
            int band = Math.min(BANDS - 1, y * BANDS / height);
            int base = y * stride;
            float[] acc = bandDiff[band];
            int prev = pixels[base + 1] & 0xFF; // green channel approximates luminance
            for (int x = 1; x < width; x++) {
                int g = pixels[base + x * 4 + 1] & 0xFF;
                acc[x - 1] += Math.abs(g - prev);
                prev = g;
            }
            bandRows[band]++;
        }

        float worst = 0f;
        float worstStep = 0f;
        for (int b = 0; b < BANDS; b++) {
            float r = spikeRatio(bandDiff[b], cols, bandRows[b]);
            if (r > worst) {
                worst = r;
                worstStep = lastStep;
            }
        }
        lastStep = worstStep;
        return worst;
    }

    /**
     * How far the largest step stands above the ordinary ones. Detail in the picture
     * lifts the whole distribution; a seam lifts exactly one entry, so a ratio
     * separates the two where an absolute threshold cannot.
     */
    private float spikeRatio(float[] diffs, int n, int sampledRows) {
        if (sampledRows == 0) {
            return 0f;
        }
        // The frame border is a step edge, not a seam.
        int margin = Math.max(4, n / 50);
        int count = n - 2 * margin;
        if (count <= 8) {
            return 0f;
        }
        float[] sorted = new float[count];
        float max = 0f;
        for (int i = 0; i < count; i++) {
            float v = diffs[margin + i] / sampledRows;
            sorted[i] = v;
            if (v > max) {
                max = v;
            }
        }
        Arrays.sort(sorted);
        float p95 = sorted[(int) (count * 0.95f)];
        lastStep = max;
        if (p95 < 0.5f) {
            return 0f;
        }
        return max / p95;
    }
}
