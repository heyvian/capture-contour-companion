package com.contourscan.app;

import java.util.function.IntBinaryOperator;

final class FocusQuality {
    enum Result { SHARP, SOFT, LOW_DETAIL, NO_SURFACE }

    @FunctionalInterface
    interface SurfaceMask {
        boolean contains(int x, int y);
    }

    private FocusQuality() {}

    static Result measure(IntBinaryOperator luma, SurfaceMask surface, int centerX, int centerY,
                          int radius, int imageWidth, int imageHeight) {
        // Compare fine and coarse luma gradients. Blur removes fine gradients first.
        int offset = Math.max(1, Math.round(imageWidth / 720f));
        int coarse = 3 * offset;
        int left = Math.max(coarse, centerX - radius);
        int right = Math.min(imageWidth - 1 - coarse, centerX + radius);
        int top = Math.max(coarse, centerY - radius);
        int bottom = Math.min(imageHeight - 1 - coarse, centerY + radius);
        int stride = Math.max(1, radius / 13);
        int samples = 0;
        int inDepth = 0;
        int edges = 0;
        long fineEnergy = 0;
        long coarseEnergy = 0;

        for (int y = top; y <= bottom; y += stride) {
            for (int x = left; x <= right; x += stride) {
                samples++;
                if (!surface.contains(x, y)) continue;
                inDepth++;

                // An edge between the subject and a different depth must not count as sharp detail.
                if (!surface.contains(x - coarse, y) || !surface.contains(x + coarse, y)
                        || !surface.contains(x, y - coarse) || !surface.contains(x, y + coarse)) {
                    continue;
                }
                int wideGradient = gradient(luma, x, y, coarse);
                if (wideGradient < 12) continue;
                int fineGradient = gradient(luma, x, y, offset);
                edges++;
                // Limit over-weighting of a narrow high-frequency signal caused by sensor noise.
                fineGradient = Math.min(fineGradient, wideGradient);
                fineEnergy += (long) fineGradient * fineGradient;
                coarseEnergy += (long) wideGradient * wideGradient;
            }
        }
        if (samples < 15 || inDepth * 4 < samples) return Result.NO_SURFACE;
        if (edges < Math.max(6, inDepth / 45)) return Result.LOW_DETAIL;
        return fineEnergy >= coarseEnergy * .24 ? Result.SHARP : Result.SOFT;
    }

    private static int gradient(IntBinaryOperator luma, int x, int y, int offset) {
        return Math.max(
                Math.abs(luma.applyAsInt(x + offset, y) - luma.applyAsInt(x - offset, y)),
                Math.abs(luma.applyAsInt(x, y + offset) - luma.applyAsInt(x, y - offset)));
    }
}
