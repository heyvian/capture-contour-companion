package com.contourscan.app;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.media.Image;
import android.util.Log;

import com.google.ar.core.Pose;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

final class PhotoRecorder {
    static final int CAPTURE_LIMIT = 160;
    private static final long SHOT_INTERVAL = 340_000_000L;
    private static final long RETRY_INTERVAL = 120_000_000L;
    private final PhotoDraft draft;
    private final ExecutorService writer = Executors.newSingleThreadExecutor();
    private volatile boolean saving;
    private volatile boolean storageFailed;
    private volatile int count;
    private long lastShot;
    private long lastAttempt;
    private Pose lastPosition;
    private Pose previousPose;
    private long previousTime;
    private boolean movingTooFast;

    PhotoRecorder(PhotoDraft draft) {
        this.draft = draft;
    }

    boolean wantsFrame(long time, Pose pose) {
        if (previousPose != null) {
            double seconds = (time - previousTime) / 1_000_000_000.0;
            if (seconds > 0 && seconds < .25) {
                movingTooFast = distanceSquared(previousPose, pose) > .8 * .8 * seconds * seconds
                        || rotationRadians(previousPose, pose) > 1.55 * seconds;
            } else {
                movingTooFast = false;
            }
        }
        previousPose = pose;
        previousTime = time;
        if (storageFailed || saving || movingTooFast || count >= CAPTURE_LIMIT
                || time - lastAttempt < RETRY_INTERVAL
                || lastPosition != null && time - lastShot < SHOT_INTERVAL) return false;
        // Translation provides the parallax needed for photogrammetry.
        if (lastPosition != null && distanceSquared(lastPosition, pose) < .04f * .04f) return false;
        lastAttempt = time;
        return true;
    }

    FocusQuality.Result save(Image image, Pose pose, long time, int focusX, int focusY, boolean tracked,
                             FocusQuality.Result checked) {
        Rect crop = image.getCropRect();
        Image.Plane[] planes = image.getPlanes();
        if (image.getFormat() != ImageFormat.YUV_420_888 || planes.length < 3) return null;
        FocusQuality.Result quality = checked == null ? focusQuality(image, planes[0], focusX, focusY, tracked) : checked;
        if (quality == FocusQuality.Result.SOFT || quality == FocusQuality.Result.NO_SURFACE) return quality;
        int x = (crop.left + 1) & ~1;
        int y = (crop.top + 1) & ~1;
        int width = (crop.right - x) & ~1;
        int height = (crop.bottom - y) & ~1;
        if (width < 320 || height < 320) return null;
        int pixels = width * height;
        byte[] nv21 = new byte[pixels + pixels / 2];
        if (!copyPlane(planes[0], x, y, width, height, nv21, 0, width, 1)
                || !copyPlane(planes[2], x / 2, y / 2, width / 2, height / 2, nv21, pixels, width, 2)
                || !copyPlane(planes[1], x / 2, y / 2, width / 2, height / 2, nv21, pixels + 1, width, 2)) return null;
        lastPosition = pose;
        lastShot = time;
        saving = true;
        writer.execute(() -> writeJpeg(nv21, width, height));
        return quality;
    }

    private static FocusQuality.Result focusQuality(Image image, Image.Plane luma, int x, int y, boolean tracked) {
        ByteBuffer pixels = luma.getBuffer();
        int start = pixels.position();
        int row = luma.getRowStride();
        int pixel = luma.getPixelStride();
        int width = image.getWidth();
        int height = image.getHeight();
        int radius = Math.min(width, height) / (tracked ? 14 : 8);
        return FocusQuality.measure(
                (px, py) -> pixels.get(start + py * row + px * pixel) & 255,
                (px, py) -> true, x, y, radius, width, height);
    }

    private void writeJpeg(byte[] pixels, int width, int height) {
        File target = new File(draft.directory(), String.format(Locale.ROOT, "%04d.jpg", count + 1));
        File temporary = new File(draft.directory(), target.getName() + ".part");
        try {
            try (var output = new BufferedOutputStream(new FileOutputStream(temporary))) {
                YuvImage image = new YuvImage(pixels, ImageFormat.NV21, width, height, null);
                if (!image.compressToJpeg(new Rect(0, 0, width, height), 94, output)) {
                    throw new IOException("JPEG encoding failed");
                }
            }
            if (!temporary.renameTo(target)) throw new IOException("Could not save camera photo");
            count++;
        } catch (IOException | RuntimeException error) {
            storageFailed = true;
            Log.e("Contour", "Camera photo could not be saved", error);
        } finally {
            temporary.delete();
            saving = false;
        }
    }

    private static boolean copyPlane(Image.Plane plane, int x, int y, int width, int height,
                                     byte[] target, int offset, int outputRow, int outputPixel) {
        ByteBuffer buffer = plane.getBuffer().duplicate();
        int start = buffer.position();
        int row = plane.getRowStride();
        int pixel = plane.getPixelStride();
        long first = start + (long) y * row + (long) x * pixel;
        long last = first + (long) (height - 1) * row + (long) (width - 1) * pixel;
        if (first < start || last >= buffer.limit()) return false;
        for (int j = 0; j < height; j++) {
            int input = (int) first + j * row;
            int output = offset + j * outputRow;
            if (pixel == 1 && outputPixel == 1) {
                buffer.position(input);
                buffer.get(target, output, width);
            } else {
                for (int i = 0; i < width; i++) {
                    target[output + i * outputPixel] = buffer.get(input + i * pixel);
                }
            }
        }
        return true;
    }

    private static float distanceSquared(Pose a, Pose b) {
        float x = a.tx() - b.tx();
        float y = a.ty() - b.ty();
        float z = a.tz() - b.tz();
        return x * x + y * y + z * z;
    }

    private static double rotationRadians(Pose a, Pose b) {
        float[] q = a.getRotationQuaternion();
        float[] p = b.getRotationQuaternion();
        double dot = q[0] * p[0] + q[1] * p[1] + q[2] * p[2] + q[3] * p[3];
        return 2 * Math.acos(Math.min(1, Math.abs(dot)));
    }

    int count() { return count; }
    boolean storageFailed() { return storageFailed; }
    boolean movingTooFast() { return movingTooFast; }

    void flush(Consumer<PhotoDraft> callback) {
        writer.execute(() -> callback.accept(draft));
    }

    void close(boolean discard) {
        writer.execute(() -> {
            if (discard || count == 0) draft.discard();
        });
        writer.shutdown();
    }
}
