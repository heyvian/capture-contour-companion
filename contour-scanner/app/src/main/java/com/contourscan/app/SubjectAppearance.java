package com.contourscan.app;

import java.util.Arrays;

/** Broad color limits learned from nearby pixels on the tapped surface. */
record SubjectAppearance(int darkest, int bluest, int leastBlue, int leastRed, int reddest) {
    static SubjectAppearance from(int[] samples, int count) {
        if (count < 6) return null;
        int[] luma = new int[count];
        int[] blue = new int[count];
        int[] red = new int[count];
        for (int i = 0; i < count; i++) {
            luma[i] = samples[i] >> 16;
            blue[i] = samples[i] >> 8 & 255;
            red[i] = samples[i] & 255;
        }
        Arrays.sort(luma);
        Arrays.sort(blue);
        Arrays.sort(red);
        int low = count / 10;
        int high = count - 1 - low;
        return new SubjectAppearance(luma[low] - Math.max(44, luma[low] / 3),
                Math.max(blue[high], 128) + 21, blue[low] - 24,
                Math.min(red[low], 128) - 21, red[high] + 24);
    }

    boolean includes(int yuv) {
        int y = yuv >> 16;
        int u = yuv >> 8 & 255;
        int v = yuv & 255;
        return y >= darkest && u >= leastBlue && u <= bluest && v >= leastRed && v <= reddest;
    }
}
