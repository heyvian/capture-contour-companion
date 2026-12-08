package com.contourscan.app;

import android.graphics.Matrix;
import android.graphics.Rect;
import androidx.annotation.NonNull;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;

import java.util.function.Consumer;

final class PhotoPreviewAnalyzer implements ImageAnalysis.Analyzer {
    record Selection(float x, float y, boolean follow) {}
    record Point(float x, float y, float scale) {}
    record Sample(Selection selection, Point point, FocusQuality.Result sharpness, byte[] scene, boolean moving) {}

    private static final int MAX_EDGE = 176;
    private final PhotoSubjectTracker tracker = new PhotoSubjectTracker();
    private final Consumer<Sample> listener;
    private volatile Matrix sensorToView;
    private volatile Selection selection;
    private Selection analyzedSelection;
    private byte[] previousScene;
    private long lastSample;

    PhotoPreviewAnalyzer(Consumer<Sample> listener) {
        this.listener = listener;
    }

    void select(Selection target) {
        selection = target;
    }

    @Override public int getTargetCoordinateSystem() {
        return ImageAnalysis.COORDINATE_SYSTEM_VIEW_REFERENCED;
    }

    @Override public void updateTransform(Matrix transform) {
        sensorToView = transform == null ? null : new Matrix(transform);
    }

    @Override public void analyze(@NonNull ImageProxy image) {
        try (image) {
            long now = image.getImageInfo().getTimestamp();
            Matrix transform = sensorToView;
            if (transform == null || (now > lastSample && now - lastSample < 90_000_000)) return;
            lastSample = now;
            Matrix bufferToView = new Matrix();
            if (!image.getImageInfo().getSensorToBufferTransformMatrix().invert(bufferToView)) return;
            bufferToView.postConcat(transform);
            Sample sample = measure(image, bufferToView, selection);
            if (sample != null) listener.accept(sample);
        }
    }

    private Sample measure(ImageProxy image, Matrix bufferToView, Selection selected) {
        Rect crop = image.getCropRect();
        int w = crop.width();
        int h = crop.height();
        if (w < 16 || h < 16) return null;
        ImageProxy.PlaneProxy plane = image.getPlanes()[0];
        var buffer = plane.getBuffer();
        int base = buffer.position();
        int row = plane.getRowStride();
        int pixel = plane.getPixelStride();
        if (base + (long) (crop.bottom - 1) * row + (long) (crop.right - 1) * pixel >= buffer.limit()) return null;
        int width = Math.max(1, w * MAX_EDGE / Math.max(w, h));
        int height = Math.max(1, h * MAX_EDGE / Math.max(w, h));
        byte[] luma = new byte[width * height];
        for (int y = 0; y < height; y++) {
            int start = base + (crop.top + y * h / height) * row + crop.left * pixel;
            for (int x = 0; x < width; x++) {
                luma[y * width + x] = buffer.get(start + x * w / width * pixel);
            }
        }
        byte[] scene = scene(luma, width, height);
        boolean moving = previousScene != null && difference(previousScene, scene) > 15;
        previousScene = scene;
        float[] at = {crop.exactCenterX(), crop.exactCenterY()};
        Point point = null;
        if (selected != null) {
            Matrix viewToBuffer = new Matrix();
            if (!bufferToView.invert(viewToBuffer)) return null;
            at[0] = selected.x();
            at[1] = selected.y();
            viewToBuffer.mapPoints(at);
            if (selected.follow()) {
                int x = Math.round((at[0] - crop.left) * width / w);
                int y = Math.round((at[1] - crop.top) * height / h);
                var found = selected == analyzedSelection ? tracker.follow(luma, width, height)
                        : tracker.select(luma, width, height, x, y);
                if (found == null) {
                    return new Sample(selected, null, FocusQuality.Result.NO_SURFACE, scene, moving);
                }
                analyzedSelection = selected;
                at[0] = crop.left + found.x() * w / (float) width;
                at[1] = crop.top + found.y() * h / (float) height;
                float[] screen = at.clone();
                bufferToView.mapPoints(screen);
                point = new Point(screen[0], screen[1], found.scale());
            } else {
                point = new Point(selected.x(), selected.y(), 1);
            }
        }
        FocusQuality.Result sharpness = FocusQuality.measure(
                (x, y) -> buffer.get(base + (y + crop.top) * row + (x + crop.left) * pixel) & 255,
                (x, y) -> true, Math.round(at[0] - crop.left), Math.round(at[1] - crop.top),
                Math.min(w, h) / 10, w, h);
        return new Sample(selected, point, sharpness, scene, moving);
    }

    private static byte[] scene(byte[] luma, int width, int height) {
        int columns = 10;
        int rows = 8;
        byte[] result = new byte[columns * rows];
        for (int row = 0; row < rows; row++) {
            for (int col = 0; col < columns; col++) {
                int sum = 0;
                int count = 0;
                for (int y = row * height / rows; y < (row + 1) * height / rows; y++) {
                    for (int x = col * width / columns; x < (col + 1) * width / columns; x++) {
                        sum += luma[y * width + x] & 255;
                        count++;
                    }
                }
                result[row * columns + col] = (byte) (count == 0 ? 0 : sum / count);
            }
        }
        return result;
    }

    static double difference(byte[] oldScene, byte[] newScene) {
        int brightnessShift = 0;
        for (int i = 0; i < oldScene.length; i++) {
            brightnessShift += (newScene[i] & 255) - (oldScene[i] & 255);
        }
        brightnessShift /= oldScene.length;
        int difference = 0;
        for (int i = 0; i < oldScene.length; i++) {
            difference += Math.abs((newScene[i] & 255) - (oldScene[i] & 255) - brightnessShift);
        }
        return difference / (double) oldScene.length;
    }
}
