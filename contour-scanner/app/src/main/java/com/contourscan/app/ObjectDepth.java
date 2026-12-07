package com.contourscan.app;

/** Gravity-aligned bounds for a subject selected in the camera view. */
final class ObjectDepth {
    static final float SUPPORT_CLEARANCE = .008f;
    private static final float HEIGHT_BIN = .008f;
    private static final float SUPPORT_RANGE = 1.4f;

    static float[] captureCenter(float[] tap, float[] camera, float radius) {
        float x = tap[0] - camera[0];
        float z = tap[2] - camera[2];
        float groundDistance = (float) Math.hypot(x, z);
        // A steep viewing angle gives little information about the object's horizontal center.
        float inset = Math.min(Math.min(.45f * radius, .14f), .28f * groundDistance);
        float scale = groundDistance > 0f ? inset / groundDistance : 0f;
        return new float[]{tap[0] + x * scale, tap[1], tap[2] + z * scale};
    }

    static boolean plausibleSupport(float belowTap, float radius) {
        return belowTap >= .014f && belowTap <= SUPPORT_RANGE * radius;
    }

    static final class SupportSamples {
        private final float selectedY;
        private final float radius;
        private final int[][] sectors;
        private final float[] heights;

        SupportSamples(float selectedY, float radius) {
            this.selectedY = selectedY;
            this.radius = radius;
            int bins = Math.round(radius * SUPPORT_RANGE / HEIGHT_BIN) + 2;
            sectors = new int[bins][4];
            heights = new float[bins];
        }

        boolean nearSubject(float x, float y, float z) {
            float radial = x * x + z * z;
            return radial >= .72f * radius * radius && radial <= 3.3f * radius * radius
                    && plausibleSupport(selectedY - y, radius);
        }

        void add(float x, float y, float z) {
            int bin = Math.round((selectedY - y) / HEIGHT_BIN);
            int sector = Math.abs(x) > Math.abs(z) ? (x > 0 ? 0 : 1) : (z > 0 ? 2 : 3);
            sectors[bin][sector]++;
            heights[bin] += y;
        }

        float height() {
            float best = Float.NEGATIVE_INFINITY;
            int strongest = 15;
            for (int bin = 1; bin < sectors.length - 1; bin++) {
                int[] counts = new int[4];
                for (int i = 0; i < counts.length; i++) {
                    counts[i] = sectors[bin - 1][i] + sectors[bin][i] + sectors[bin + 1][i];
                }
                boolean spansSubject = counts[0] >= 3 && counts[1] >= 3 || counts[2] >= 3 && counts[3] >= 3;
                int total = counts[0] + counts[1] + counts[2] + counts[3];
                if (!spansSubject || total <= strongest) continue;
                strongest = total;
                best = (heights[bin - 1] + heights[bin] + heights[bin + 1]) / total;
            }
            return best;
        }
    }
}
