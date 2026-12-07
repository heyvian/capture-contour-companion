package com.contourscan.app;

final class MeshData {
    final float[] positions;
    final int[] colors;
    final int[] triangles;
    final float[] min = {Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY};
    final float[] max = {Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY};
    private float[] normals;

    MeshData(float[] positions, int[] colors, int[] triangles) {
        this.positions = positions;
        this.colors = colors;
        this.triangles = triangles;
        for (int i = 0; i < positions.length; i++) {
            int axis = i % 3;
            min[axis] = Math.min(min[axis], positions[i]);
            max[axis] = Math.max(max[axis], positions[i]);
        }
    }

    int vertices() {
        return colors.length;
    }

    int faces() {
        return triangles.length / 3;
    }

    float extent(int axis) {
        return vertices() == 0 ? 0 : max[axis] - min[axis];
    }

    synchronized float[] normals() {
        if (normals != null) return normals;
        float[] result = new float[positions.length];
        for (int t = 0; t < triangles.length; t += 3) {
            int a = triangles[t] * 3;
            int b = triangles[t + 1] * 3;
            int c = triangles[t + 2] * 3;
            float abx = positions[b] - positions[a];
            float aby = positions[b + 1] - positions[a + 1];
            float abz = positions[b + 2] - positions[a + 2];
            float acx = positions[c] - positions[a];
            float acy = positions[c + 1] - positions[a + 1];
            float acz = positions[c + 2] - positions[a + 2];
            float nx = aby * acz - abz * acy;
            float ny = abz * acx - abx * acz;
            float nz = abx * acy - aby * acx;
            for (int corner = t; corner < t + 3; corner++) {
                int i = triangles[corner] * 3;
                result[i] += nx;
                result[i + 1] += ny;
                result[i + 2] += nz;
            }
        }
        for (int i = 0; i < result.length; i += 3) {
            float x = result[i];
            float y = result[i + 1];
            float z = result[i + 2];
            float length = (float) Math.sqrt(x * x + y * y + z * z);
            if (length > 0f) {
                result[i] /= length;
                result[i + 1] /= length;
                result[i + 2] /= length;
            } else {
                result[i + 1] = 1f;
            }
        }
        normals = result;
        return normals;
    }

    static int mixColor(int left, int right, float t) {
        int r = lerpChannel(left >> 16 & 255, right >> 16 & 255, t);
        int g = lerpChannel(left >> 8 & 255, right >> 8 & 255, t);
        int b = lerpChannel(left & 255, right & 255, t);
        return r << 16 | g << 8 | b;
    }

    private static int lerpChannel(int left, int right, float t) {
        return Math.round(left + (right - left) * t);
    }
}
