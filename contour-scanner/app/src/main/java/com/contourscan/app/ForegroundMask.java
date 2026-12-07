package com.contourscan.app;

/** Connected depth surface seeded where the selected subject projects into the image. */
final class ForegroundMask {
    private final int width;
    private final int height;
    private final int[] connected;

    private ForegroundMask(int width, int height, int[] connected) {
        this.width = width;
        this.height = height;
        this.connected = connected;
    }

    // Ineligible pixels must have depth zero. The remaining values are camera-axis millimeters.
    static ForegroundMask around(int width, int height, int[] depth, int seedX, int seedY, int search, int behind) {
        int[] connected = new int[depth.length];
        int start = -1;
        int closest = Integer.MAX_VALUE;
        for (int y = Math.max(0, seedY - search); y <= Math.min(height - 1, seedY + search); y++) {
            for (int x = Math.max(0, seedX - search); x <= Math.min(width - 1, seedX + search); x++) {
                int index = y * width + x;
                if (depth[index] == 0 || depth[index] > behind) continue;
                int dx = x - seedX;
                int dy = y - seedY;
                int distance = dx * dx + dy * dy;
                if (distance < closest) {
                    closest = distance;
                    start = index;
                }
            }
        }
        if (start < 0) return new ForegroundMask(width, height, connected);
        int[] queue = new int[depth.length];
        connected[start] = depth[start];
        queue[0] = start;
        int end = 1;
        for (int i = 0; i < end; i++) {
            int index = queue[i];
            int x = index % width;
            int y = index / width;
            int current = depth[index];
            if (x > 0) end = add(depth, connected, queue, end, index - 1, current);
            if (x + 1 < width) end = add(depth, connected, queue, end, index + 1, current);
            if (y > 0) end = add(depth, connected, queue, end, index - width, current);
            if (y + 1 < height) end = add(depth, connected, queue, end, index + width, current);
        }
        return new ForegroundMask(width, height, connected);
    }

    private static int add(int[] depth, int[] connected, int[] queue, int end, int index, int nearby) {
        int value = depth[index];
        if (value == 0 || connected[index] != 0 || Math.abs(value - nearby) > Math.max(16, nearby / 40)) {
            return end;
        }
        connected[index] = value;
        queue[end] = index;
        return end + 1;
    }

    boolean accepts(int x, int y, int imageWidth, int imageHeight, int depth) {
        int sample = connected[(y * height / imageHeight) * width + x * width / imageWidth];
        return sample > 0 && Math.abs(sample - depth) <= Math.max(28, sample / 24);
    }
}
