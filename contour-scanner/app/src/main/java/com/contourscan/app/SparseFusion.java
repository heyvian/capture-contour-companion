package com.contourscan.app;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

final class SparseFusion {
    private static final int GRID_CAPACITY = 1 << 19;
    private static final int MAX_CELLS = 300_000;
    static final int MAX_FACES = 550_000;
    static final int MAX_VERTICES = 1_600_000;
    private static final int MASK = GRID_CAPACITY - 1;
    private static final int OFFSET = 2048;
    private static final int COORD_MASK = 4095;
    private static final int[][] CORNERS = {
            {0, 0, 0}, {1, 0, 0}, {1, 1, 0}, {0, 1, 0},
            {0, 0, 1}, {1, 0, 1}, {1, 1, 1}, {0, 1, 1}
    };
    private static final int[][] TETRAHEDRA = {
            {0, 1, 2, 6}, {0, 2, 3, 6}, {0, 3, 7, 6},
            {0, 7, 4, 6}, {0, 4, 5, 6}, {0, 5, 1, 6}
    };

    private final float step;
    private final float radius;
    private final float radiusSquared;
    private final long[] keys = new long[GRID_CAPACITY];
    private final float[] distance = new float[GRID_CAPACITY];
    private final float[] weight = new float[GRID_CAPACITY];
    private final int[] color = new int[GRID_CAPACITY];
    private final int[] observedFrame = new int[GRID_CAPACITY];
    private final byte[] observations;
    private final int[] occupied = new int[MAX_CELLS];
    private int occupiedCount;
    private int frameIndex;
    private int frameUpdates;
    private int nearSurfaceCount;
    private float floor = Float.NEGATIVE_INFINITY;

    SparseFusion(ScanMode mode) {
        this(mode.voxel, mode.radius);
    }

    SparseFusion(float step, float radius) {
        this(step, radius, false);
    }

    SparseFusion(float step, float radius, boolean confirmSurface) {
        this.step = step;
        this.radius = radius;
        this.radiusSquared = radius * radius;
        observations = confirmSurface ? new byte[GRID_CAPACITY] : null;
    }

    void beginFrame() {
        frameIndex++;
        frameUpdates = 0;
    }

    int frameUpdates() {
        return frameUpdates;
    }

    boolean isFull() {
        return occupiedCount >= MAX_CELLS;
    }

    int surfaceSamples() {
        return nearSurfaceCount;
    }

    void cutFloor(float localY) {
        if (localY <= floor) return;
        floor = localY;
        nearSurfaceCount = 0;
        for (int i = 0; i < occupiedCount; i++) {
            int slot = occupied[i];
            if (Math.abs(distance[slot]) <= .35f && center(unpack(keys[slot] - 1, 12)) >= floor) {
                nearSurfaceCount++;
            }
        }
    }

    // Ray is expressed in scan coordinates per meter of optical-axis depth.
    void integrate(float x, float y, float z, float rayX, float rayY, float rayZ,
                   int rgb, float confidence) {
        float horizontal = x * x + z * z;
        if (y < floor || (observations != null ? Math.abs(y) > radius || horizontal > radiusSquared
                : horizontal + y * y > radiusSquared)) return;
        float rayLengthSquared = rayX * rayX + rayY * rayY + rayZ * rayZ;
        float truncation = step * 2.5f;
        float depthStride = step * 0.7f / (float) Math.sqrt(rayLengthSquared);
        float inverseTruncation = 1f / truncation;
        for (float along = -truncation; along <= truncation; along += depthStride) {
            int ix = (int) Math.floor((x + rayX * along) / step);
            int iy = (int) Math.floor((y + rayY * along) / step);
            int iz = (int) Math.floor((z + rayZ * along) / step);
            if (center(iy) < floor) continue;
            int slot = slot(ix, iy, iz, true);
            if (slot < 0 || observedFrame[slot] == frameIndex) continue;
            observedFrame[slot] = frameIndex;
            if (observations != null && observations[slot] < 2) observations[slot]++;
            frameUpdates++;
            float centerX = center(ix) - x;
            float centerY = center(iy) - y;
            float centerZ = center(iz) - z;
            float signedDepth = -(centerX * rayX + centerY * rayY + centerZ * rayZ) / rayLengthSquared;
            float measurement = Math.max(-1f, Math.min(1f, signedDepth * inverseTruncation));
            float history = weight[slot];
            boolean wasSurface = history > 0f && Math.abs(distance[slot]) <= 0.35f;
            float blend = confidence / (history + confidence);
            distance[slot] += blend * (measurement - distance[slot]);
            color[slot] = MeshData.mixColor(color[slot], rgb, blend);
            weight[slot] = Math.min(12f, history + confidence);
            boolean isSurface = Math.abs(distance[slot]) <= 0.35f;
            if (wasSurface != isSurface) nearSurfaceCount += isSurface ? 1 : -1;
        }
    }

    MeshData points(int limit) {
        return points(limit, observations != null);
    }

    private MeshData points(int limit, boolean confirmedOnly) {
        int eligible = nearSurfaceCount;
        if (confirmedOnly) {
            eligible = 0;
            for (int i = 0; i < occupiedCount; i++) {
                int slot = occupied[i];
                if (observations[slot] >= 2 && Math.abs(distance[slot]) <= .35f
                        && center(unpack(keys[slot] - 1, 12)) >= floor) eligible++;
            }
        }
        int count = Math.min(limit, eligible);
        float[] positions = new float[count * 3];
        int[] colors = new int[count];
        int index = 0;
        int seen = 0;
        for (int i = 0; i < occupiedCount && index < count; i++) {
            int slot = occupied[i];
            if (Math.abs(distance[slot]) > 0.35f) continue;
            if (confirmedOnly && observations[slot] < 2) continue;
            long key = keys[slot] - 1;
            if (center(unpack(key, 12)) < floor) continue;
            if ((long) seen++ * count / eligible != index) continue;
            positions[index * 3] = center(unpack(key, 24));
            positions[index * 3 + 1] = center(unpack(key, 12));
            positions[index * 3 + 2] = center(unpack(key, 0));
            colors[index++] = color[slot];
        }
        return new MeshData(positions, colors, new int[0]);
    }

    MeshData mesh() {
        SurfaceBuilder output = new SurfaceBuilder();
        int[] cube = new int[8];
        for (int i = 0; i < occupiedCount && output.triangles.size / 3 < MAX_FACES - 12
                && output.colors.size < MAX_VERTICES - 24; i++) {
            int first = occupied[i];
            long key = keys[first] - 1;
            int x = unpack(key, 24);
            int y = unpack(key, 12);
            int z = unpack(key, 0);
            if (center(y) < floor) continue;
            cube[0] = first;
            int positives = distance[first] > 0f ? 1 : 0;
            boolean complete = true;
            for (int corner = 1; corner < cube.length; corner++) {
                int[] delta = CORNERS[corner];
                int slot = slot(x + delta[0], y + delta[1], z + delta[2], false);
                if (slot < 0) {
                    complete = false;
                    break;
                }
                cube[corner] = slot;
                if (distance[slot] > 0f) positives++;
            }
            if (!complete || positives == 0 || positives == cube.length) continue;
            if (observations != null) {
                int supported = 0;
                for (int slot : cube) if (observations[slot] >= 2) supported++;
                if (supported < 4) continue;
            }
            for (int[] tetra : TETRAHEDRA) output.tetrahedron(cube, tetra);
        }
        if (output.triangles.size == 0) return points(MAX_CELLS);
        return new MeshData(output.positions.copy(), output.colors.copy(), output.triangles.copy());
    }

    private float center(int axis) {
        return (axis + 0.5f) * step;
    }

    private int slot(int x, int y, int z, boolean create) {
        if (x < -OFFSET || x >= OFFSET || y < -OFFSET || y >= OFFSET || z < -OFFSET || z >= OFFSET) {
            return -1;
        }
        long key = ((long) (x + OFFSET) << 24) | ((long) (y + OFFSET) << 12) | (z + OFFSET);
        long stored = key + 1;
        long mixed = key;
        mixed = (mixed ^ (mixed >>> 30)) * 0xbf58476d1ce4e5b9L;
        mixed = (mixed ^ (mixed >>> 27)) * 0x94d049bb133111ebL;
        int index = (int) (mixed ^ (mixed >>> 31)) & MASK;
        while (keys[index] != 0 && keys[index] != stored) index = (index + 1) & MASK;
        if (keys[index] == stored) return index;
        if (!create || occupiedCount >= MAX_CELLS) return -1;
        keys[index] = stored;
        occupied[occupiedCount++] = index;
        return index;
    }

    private static int unpack(long key, int shift) {
        return ((int) (key >>> shift) & COORD_MASK) - OFFSET;
    }

    private final class SurfaceBuilder {
        final FloatList positions = new FloatList();
        final IntList colors = new IntList();
        final IntList triangles = new IntList();
        final Map<Long, Integer> edgeVertices = new HashMap<>();
        final int[] positive = new int[4];
        final int[] negative = new int[4];

        void tetrahedron(int[] cube, int[] tetra) {
            int pos = 0;
            int neg = 0;
            for (int corner : tetra) {
                int cell = cube[corner];
                if (distance[cell] > 0f) positive[pos++] = cell;
                else negative[neg++] = cell;
            }
            if (pos == 0 || neg == 0) return;
            if (pos == 1) {
                int outside = positive[0];
                triangle(vertex(outside, negative[0]), vertex(outside, negative[1]),
                        vertex(outside, negative[2]), outside, negative[0]);
            } else if (neg == 1) {
                int inside = negative[0];
                triangle(vertex(positive[0], inside), vertex(positive[1], inside),
                        vertex(positive[2], inside), positive[0], inside);
            } else {
                int a = vertex(positive[0], negative[0]);
                int b = vertex(positive[0], negative[1]);
                int c = vertex(positive[1], negative[0]);
                int d = vertex(positive[1], negative[1]);
                triangle(a, b, c, positive[0], negative[0]);
                triangle(b, d, c, positive[0], negative[0]);
            }
        }

        private int vertex(int outside, int inside) {
            if (distance[inside] == 0f) outside = inside;
            long key = ((long) Math.min(outside, inside) << 32) | Math.max(outside, inside);
            Integer known = edgeVertices.get(key);
            if (known != null) return known;
            int index = colors.size;
            edgeVertices.put(key, index);
            long a = keys[outside] - 1;
            long b = keys[inside] - 1;
            float t = outside == inside ? 0f : distance[outside] / (distance[outside] - distance[inside]);
            for (int shift = 24; shift >= 0; shift -= 12) {
                float start = center(unpack(a, shift));
                float end = center(unpack(b, shift));
                positions.add(start + (end - start) * t);
            }
            colors.add(MeshData.mixColor(color[outside], color[inside], t));
            return index;
        }

        private void triangle(int a, int b, int c, int outside, int inside) {
            if (a == b || a == c || b == c) return;
            float[] p = positions.values;
            int ai = a * 3;
            int bi = b * 3;
            int ci = c * 3;
            float abx = p[bi] - p[ai];
            float aby = p[bi + 1] - p[ai + 1];
            float abz = p[bi + 2] - p[ai + 2];
            float acx = p[ci] - p[ai];
            float acy = p[ci + 1] - p[ai + 1];
            float acz = p[ci + 2] - p[ai + 2];
            float nx = aby * acz - abz * acy;
            float ny = abz * acx - abx * acz;
            float nz = abx * acy - aby * acx;
            if (nx * nx + ny * ny + nz * nz < 1e-18f) return;
            long positiveKey = keys[outside] - 1;
            long negativeKey = keys[inside] - 1;
            float side = nx * (unpack(positiveKey, 24) - unpack(negativeKey, 24))
                    + ny * (unpack(positiveKey, 12) - unpack(negativeKey, 12))
                    + nz * (unpack(positiveKey, 0) - unpack(negativeKey, 0));
            triangles.add(a);
            triangles.add(side >= 0 ? b : c);
            triangles.add(side >= 0 ? c : b);
        }
    }

    private static final class FloatList {
        float[] values = new float[4096];
        int size;

        void add(float value) {
            if (size == values.length) values = Arrays.copyOf(values, size * 2);
            values[size++] = value;
        }

        float[] copy() {
            return Arrays.copyOf(values, size);
        }
    }

    private static final class IntList {
        int[] values = new int[4096];
        int size;

        void add(int value) {
            if (size == values.length) values = Arrays.copyOf(values, size * 2);
            values[size++] = value;
        }

        int[] copy() {
            return Arrays.copyOf(values, size);
        }
    }
}
