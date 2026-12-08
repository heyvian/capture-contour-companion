package com.contourscan.app;

/** Tracks a selected patch in successive luminance frames. */
final class PhotoSubjectTracker {
    private static final int SIDE = 11;
    private static final int HALF = SIDE / 2;
    private static final int SAMPLES = SIDE * SIDE;
    private static final float[] SCALES = {.86f, 1f, 1.16f};
    private static final double MIN_VARIANCE = SAMPLES * 55.0;

    record Target(int x, int y, float scale) {}

    private final float[] original = new float[SAMPLES];
    private final float[] recent = new float[SAMPLES];
    private final float[] patch = new float[SAMPLES];
    private Target target;
    private int missed;

    Target select(byte[] luma, int width, int height, int x, int y) {
        target = null;
        missed = 0;
        Target start = new Target(x, y, 1f);
        if (!sample(luma, width, height, start)) return null;
        System.arraycopy(patch, 0, original, 0, SAMPLES);
        System.arraycopy(patch, 0, recent, 0, SAMPLES);
        target = start;
        return target;
    }

    Target follow(byte[] luma, int width, int height) {
        if (target == null) return null;
        int range = Math.min(26, 10 + missed * 4);
        int step = 2;
        int stride = range + 1;
        double[] scores = new double[stride * stride];
        Target best = null;
        double bestScore = .65;
        for (int dy = -range; dy <= range; dy += step) {
            for (int dx = -range; dx <= range; dx += step) {
                int cell = (dy + range) / step * stride + (dx + range) / step;
                for (float factor : SCALES) {
                    float scale = Math.max(.65f, Math.min(1.65f, target.scale() * factor));
                    Target candidate = new Target(target.x() + dx, target.y() + dy, scale);
                    double score = similarity(luma, width, height, candidate);
                    scores[cell] = Math.max(scores[cell], score);
                    if (score > bestScore) {
                        best = candidate;
                        bestScore = score;
                    }
                }
            }
        }
        if (best == null || ambiguous(scores, range, best, bestScore)) {
            missed = Math.min(missed + 1, 4);
            return null;
        }
        Target refined = best;
        for (int dy = -1; dy <= 1; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                Target candidate = new Target(best.x() + dx, best.y() + dy, best.scale());
                double score = similarity(luma, width, height, candidate);
                if (score > bestScore) {
                    refined = candidate;
                    bestScore = score;
                }
            }
        }
        target = refined;
        missed = 0;
        if (bestScore >= .82 && sample(luma, width, height, target)) {
            for (int i = 0; i < SAMPLES; i++) recent[i] = .88f * recent[i] + .12f * patch[i];
        }
        return target;
    }

    private boolean ambiguous(double[] scores, int range, Target best, double bestScore) {
        int stride = range + 1;
        for (int row = 0; row < stride; row++) {
            for (int col = 0; col < stride; col++) {
                int x = target.x() - range + 2 * col;
                int y = target.y() - range + 2 * row;
                if (Math.max(Math.abs(x - best.x()), Math.abs(y - best.y())) >= 9
                        && scores[row * stride + col] >= bestScore - .065) return true;
            }
        }
        return false;
    }

    private double similarity(byte[] luma, int width, int height, Target candidate) {
        if (!sample(luma, width, height, candidate)) return 0;
        double initial = 0;
        double current = 0;
        for (int i = 0; i < SAMPLES; i++) {
            initial += original[i] * patch[i];
            current += recent[i] * patch[i];
        }
        if (initial < .34) return 0;
        double distance = Math.hypot(candidate.x() - target.x(), candidate.y() - target.y());
        return .28 * initial + .72 * current - .003 * distance;
    }

    private boolean sample(byte[] luma, int width, int height, Target at) {
        float spacing = 1.65f * at.scale();
        int radius = Math.round(HALF * spacing);
        if (at.x() < radius || at.y() < radius || at.x() + radius >= width || at.y() + radius >= height) return false;
        int index = 0;
        int sum = 0;
        int sumSquares = 0;
        for (int dy = -HALF; dy <= HALF; dy++) {
            int row = (at.y() + Math.round(dy * spacing)) * width;
            for (int dx = -HALF; dx <= HALF; dx++) {
                int pixel = luma[row + at.x() + Math.round(dx * spacing)] & 255;
                patch[index++] = pixel;
                sum += pixel;
                sumSquares += pixel * pixel;
            }
        }
        float mean = sum / (float) SAMPLES;
        double variance = sumSquares - (double) sum * mean;
        if (variance < MIN_VARIANCE) return false;
        float factor = (float) (1 / Math.sqrt(variance));
        for (int i = 0; i < SAMPLES; i++) patch[i] = (patch[i] - mean) * factor;
        return true;
    }
}
