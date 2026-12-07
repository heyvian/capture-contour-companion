package com.contourscan.app;

import android.media.Image;
import com.google.ar.core.CameraIntrinsics;
import com.google.ar.core.Coordinates2d;
import com.google.ar.core.Frame;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

final class DepthFrame {
    private static final float[] TEXTURE_CORNERS = {0, 0, 1, 0, 0, 1, 1, 1};
    private static final int MIN_DEPTH_MM = 220;
    private final DepthPlane dense;
    private final Image color;
    private final Plane yPlane;
    private final Plane uPlane;
    private final Plane vPlane;
    private final float[] imageCorners = new float[8];
    private final float[] focal;
    private final float[] principal;
    private final int[] reference;

    DepthFrame(Frame frame, Image fullDepth, Image color) {
        CameraIntrinsics intrinsics = frame.getCamera().getTextureIntrinsics();
        dense = new DepthPlane(fullDepth);
        this.color = color;
        Image.Plane[] channels = color.getPlanes();
        yPlane = new Plane(channels[0]);
        uPlane = new Plane(channels[1]);
        vPlane = new Plane(channels[2]);
        focal = intrinsics.getFocalLength();
        principal = intrinsics.getPrincipalPoint();
        reference = intrinsics.getImageDimensions();
        frame.transformCoordinates2d(Coordinates2d.TEXTURE_NORMALIZED, TEXTURE_CORNERS,
                Coordinates2d.IMAGE_PIXELS, imageCorners);
    }

    float[] tappedSubject(Frame frame, float screenX, float screenY, float limit) {
        float[] texture = new float[2];
        frame.transformCoordinates2d(Coordinates2d.VIEW, new float[]{screenX, screenY},
                Coordinates2d.TEXTURE_NORMALIZED, texture);
        if (texture[0] < 0 || texture[0] >= 1 || texture[1] < 0 || texture[1] >= 1) return null;
        int x = (int) (texture[0] * dense.width);
        int y = (int) (texture[1] * dense.height);
        int radius = 2;
        int diameter = radius * 2 + 1;
        int[] candidates = new int[diameter * diameter];
        int count = 0;
        int center = dense.depth(x, y);
        int centerSupport = 0;
        for (int row = y - radius; row <= y + radius; row++) {
            for (int col = x - radius; col <= x + radius; col++) {
                if (row < 0 || row >= dense.height || col < 0 || col >= dense.width) continue;
                int value = dense.depth(col, row);
                if (value >= MIN_DEPTH_MM && value <= limit * 1000) {
                    candidates[count++] = value;
                    if (Math.abs(value - center) <= Math.max(45, center / 16)) centerSupport++;
                }
            }
        }
        if (count < 4) return null;
        int selected = center;
        if (center < MIN_DEPTH_MM || center > limit * 1000 || centerSupport < 3) {
            // If depth disagrees at the tapped edge, wait for a clearer view instead of locking the background.
            if (center >= MIN_DEPTH_MM && center <= limit * 1000) return null;
            Arrays.sort(candidates, 0, count);
            selected = candidates[count / 2];
            if (candidates[count * 3 / 4] - candidates[count / 4] > Math.max(75, selected / 12)) {
                return null;
            }
        }
        float d = selected / 1000f;
        float rayX = (texture[0] * reference[0] - principal[0]) / focal[0];
        float rayY = (principal[1] - texture[1] * reference[1]) / focal[1];
        return new float[]{rayX * d, rayY * d, -d};
    }

    FocusQuality.Result checkFocus(Frame frame, float u, float v, float meters) {
        float[] center = new float[2];
        frame.transformCoordinates2d(Coordinates2d.TEXTURE_NORMALIZED, new float[]{u, v},
                Coordinates2d.IMAGE_PIXELS, center);
        // The camera-to-depth mapping is affine on this frame, including crop and sensor orientation.
        float[] basis = new float[6];
        frame.transformCoordinates2d(Coordinates2d.IMAGE_PIXELS,
                new float[]{center[0], center[1], center[0] + 1, center[1], center[0], center[1] + 1},
                Coordinates2d.TEXTURE_NORMALIZED, basis);
        float duDx = basis[2] - basis[0];
        float dvDx = basis[3] - basis[1];
        float duDy = basis[4] - basis[0];
        float dvDy = basis[5] - basis[1];
        int radius = Math.max(18, Math.min(72, Math.round(color.getWidth() * .048f / meters)));
        // Allow the visible near side of the same object to cover the tapped surface as the user circles it.
        int near = Math.max(MIN_DEPTH_MM, Math.round((meters - .32f) * 1000));
        int far = Math.round((meters + Math.max(.11f, meters * .07f)) * 1000);
        return FocusQuality.measure(yPlane::byteAt, (x, y) -> {
            float dx = x - center[0];
            float dy = y - center[1];
            int col = (int) Math.floor((basis[0] + dx * duDx + dy * duDy) * dense.width);
            int row = (int) Math.floor((basis[1] + dx * dvDx + dy * dvDy) * dense.height);
            if (col < 0 || col >= dense.width || row < 0 || row >= dense.height) return false;
            int depth = dense.depth(col, row);
            return depth >= near && depth <= far;
        }, Math.round(center[0]), Math.round(center[1]), radius, color.getWidth(), color.getHeight());
    }

    SubjectAppearance appearance(float u, float v, float meters) {
        int seedX = Math.round(u * dense.width);
        int seedY = Math.round(v * dense.height);
        int reach = Math.max(2, Math.min(8, Math.round(.018f * focal[0] * dense.width / (meters * reference[0]))));
        int[] samples = new int[(2 * reach + 1) * (2 * reach + 1)];
        int count = 0;
        for (int y = Math.max(0, seedY - reach); y <= Math.min(dense.height - 1, seedY + reach); y++) {
            for (int x = Math.max(0, seedX - reach); x <= Math.min(dense.width - 1, seedX + reach); x++) {
                int depth = dense.depth(x, y);
                if (Math.abs(depth - meters * 1000) > Math.max(18, meters * 30)) continue;
                samples[count++] = yuvAt((x + .5f) / dense.width, (y + .5f) / dense.height);
            }
        }
        return SubjectAppearance.from(samples, count);
    }

    float supportHeight(float[] matrix, float selectedY, float radius) {
        ObjectDepth.SupportSamples samples = new ObjectDepth.SupportSamples(selectedY, radius);
        int stride = Math.max(2, dense.width / 96);
        float sx = (float) reference[0] / dense.width / focal[0];
        float sy = (float) reference[1] / dense.height / focal[1];
        float cx = principal[0] / focal[0];
        float cy = principal[1] / focal[1];
        for (int y = 0; y + stride < dense.height; y += stride) {
            float rayY = cy - y * sy;
            for (int x = 0; x + stride < dense.width; x += stride) {
                int mm = dense.depth(x, y);
                if (mm < MIN_DEPTH_MM) continue;
                float depth = mm / 1000f;
                float rayX = x * sx - cx;
                float px = depth * rayX;
                float py = depth * rayY;
                float lx = matrix[12] + matrix[0] * px + matrix[4] * py - matrix[8] * depth;
                float ly = matrix[13] + matrix[1] * px + matrix[5] * py - matrix[9] * depth;
                float lz = matrix[14] + matrix[2] * px + matrix[6] * py - matrix[10] * depth;
                if (!samples.nearSubject(lx, ly, lz)) continue;
                float right = dense.depth(x + stride, y) / 1000f;
                float down = dense.depth(x, y + stride) / 1000f;
                if (Math.abs(right - depth) > .07f || Math.abs(down - depth) > .07f) continue;
                if (isLevel(matrix, (right - depth) * rayX + right * stride * sx,
                        (right - depth) * rayY, depth - right)
                        && isLevel(matrix, (down - depth) * rayX,
                        (down - depth) * rayY - down * stride * sy, depth - down)) {
                    samples.add(lx, ly, lz);
                }
            }
        }
        return samples.height();
    }

    private static boolean isLevel(float[] matrix, float x, float y, float z) {
        float rise = matrix[1] * x + matrix[5] * y + matrix[9] * z;
        return rise * rise <= .045f * (x * x + y * y + z * z);
    }

    ForegroundMask foreground(float[] cameraToScan, SubjectTracker.Projection selected, float selectedY,
                              float radius, float floor, float farDepth, SubjectAppearance appearance) {
        int width = dense.width;
        int height = dense.height;
        int[] depth = new int[width * height];
        float meters = selected.meters();
        float scaleX = (float) reference[0] / width;
        float scaleY = (float) reference[1] / height;
        int seedX = (int) (selected.u() * width);
        int seedY = (int) (selected.v() * height);

        float limit = radius * radius;
        for (int y = 0; y < height; y++) {
            float dy = (principal[1] - y * scaleY) / focal[1];
            for (int x = 0; x < width; x++) {
                int mm = dense.depth(x, y);
                if (mm < MIN_DEPTH_MM || mm > farDepth * 1000) continue;
                float d = mm / 1000f;
                float dx = (x * scaleX - principal[0]) / focal[0];
                float lx = cameraToScan[12] + d * (cameraToScan[0] * dx + cameraToScan[4] * dy - cameraToScan[8]);
                float ly = cameraToScan[13] + d * (cameraToScan[1] * dx + cameraToScan[5] * dy - cameraToScan[9]);
                float lz = cameraToScan[14] + d * (cameraToScan[2] * dx + cameraToScan[6] * dy - cameraToScan[10]);
                if (ly >= floor && Math.abs(ly - selectedY) <= radius && lx * lx + lz * lz <= limit
                        && appearance.includes(yuvAt((x + .5f) / width, (y + .5f) / height))) {
                    depth[y * width + x] = mm;
                }
            }
        }
        int search = Math.round(.26f * radius * focal[0] / (meters * scaleX));
        int behind = Math.round((meters + Math.min(.045f, radius * .24f)) * 1000);
        return ForegroundMask.around(width, height, depth, seedX, seedY, Math.max(2, search), behind);
    }

    void integrate(SparseFusion fusion, Image rawDepth, Image rawConfidence, float[] cameraToScan,
                   float farDepth, ForegroundMask mask) {
        DepthPlane raw = new DepthPlane(rawDepth);
        Plane confidence = new Plane(rawConfidence.getPlanes()[0]);
        fusion.beginFrame();
        integratePlane(fusion, cameraToScan, farDepth, raw, confidence, mask);
        // Smoothed depth can bridge the gap between an object and its support surface.
        if (mask == null) integratePlane(fusion, cameraToScan, farDepth, dense, null, null);
    }

    private void integratePlane(SparseFusion fusion, float[] matrix, float farDepth,
                                DepthPlane plane, Plane confidence, ForegroundMask mask) {
        boolean isRaw = confidence != null;
        int width = plane.width;
        int height = plane.height;
        int limit = Math.round(farDepth * 1000);
        int budget = mask == null ? 25_000 : 80_000;
        int stride = Math.max(1, (int) Math.ceil(Math.sqrt(width * (double) height / budget)));
        int margin = isRaw ? 0 : 1;
        float scaleX = (float) reference[0] / width;
        float scaleY = (float) reference[1] / height;
        for (int y = margin; y < height - margin; y += stride) {
            float dy = (principal[1] - y * scaleY) / focal[1];
            for (int x = margin; x < width - margin; x += stride) {
                int millimeters = plane.depth(x, y);
                if (millimeters < MIN_DEPTH_MM || millimeters > limit) continue;
                if (mask != null && !mask.accepts(x, y, width, height, millimeters)) continue;
                float sampleWeight;
                if (isRaw) {
                    int quality = confidence.byteAt(x, y);
                    if (quality < (mask == null ? 96 : 128)) continue;
                    sampleWeight = quality / 255f;
                } else {
                    int edgeLimit = Math.max(28, millimeters / 28);
                    if (Math.abs(plane.depth(x - 1, y) - millimeters) > edgeLimit
                            || Math.abs(plane.depth(x + 1, y) - millimeters) > edgeLimit
                            || Math.abs(plane.depth(x, y - 1) - millimeters) > edgeLimit
                            || Math.abs(plane.depth(x, y + 1) - millimeters) > edgeLimit) continue;
                    sampleWeight = .20f;
                }
                float dx = (x * scaleX - principal[0]) / focal[0];
                float rx = matrix[0] * dx + matrix[4] * dy - matrix[8];
                float ry = matrix[1] * dx + matrix[5] * dy - matrix[9];
                float rz = matrix[2] * dx + matrix[6] * dy - matrix[10];
                float depth = millimeters / 1000f;
                int rgb = rgb(yuvAt((x + .5f) / width, (y + .5f) / height));
                fusion.integrate(matrix[12] + rx * depth, matrix[13] + ry * depth,
                        matrix[14] + rz * depth, rx, ry, rz, rgb, sampleWeight);
            }
        }
    }

    private int yuvAt(float u, float v) {
        float topX = imageCorners[0] + u * (imageCorners[2] - imageCorners[0]);
        float bottomX = imageCorners[4] + u * (imageCorners[6] - imageCorners[4]);
        float topY = imageCorners[1] + u * (imageCorners[3] - imageCorners[1]);
        float bottomY = imageCorners[5] + u * (imageCorners[7] - imageCorners[5]);
        int x = Math.max(0, Math.min(color.getWidth() - 1, (int) (topX + v * (bottomX - topX))));
        int y = Math.max(0, Math.min(color.getHeight() - 1, (int) (topY + v * (bottomY - topY))));
        return (yPlane.byteAt(x, y) << 16) | (uPlane.byteAt(x / 2, y / 2) << 8)
                | vPlane.byteAt(x / 2, y / 2);
    }

    private static int rgb(int yuv) {
        int luma = yuv >> 16;
        int cb = (yuv >> 8 & 255) - 128;
        int cr = (yuv & 255) - 128;
        int red = clamp(luma + ((359 * cr) >> 8));
        int green = clamp(luma - ((88 * cb + 183 * cr) >> 8));
        int blue = clamp(luma + ((454 * cb) >> 8));
        return (red << 16) | (green << 8) | blue;
    }

    private static int clamp(int channel) {
        return Math.max(0, Math.min(255, channel));
    }

    private static class Plane {
        final ByteBuffer bytes;
        final int row;
        final int pixel;
        final int start;

        Plane(Image.Plane plane) {
            bytes = plane.getBuffer().order(ByteOrder.LITTLE_ENDIAN);
            row = plane.getRowStride();
            pixel = plane.getPixelStride();
            start = bytes.position();
        }

        int byteAt(int x, int y) {
            return bytes.get(start + y * row + x * pixel) & 255;
        }
    }

    private static final class DepthPlane extends Plane {
        final int width;
        final int height;

        DepthPlane(Image depth) {
            super(depth.getPlanes()[0]);
            width = depth.getWidth();
            height = depth.getHeight();
        }

        int depth(int x, int y) {
            return bytes.getShort(start + y * row + x * pixel) & 0xffff;
        }
    }
}
