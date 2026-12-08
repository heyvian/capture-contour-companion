package com.contourscan.app;

import android.Manifest;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

import androidx.activity.ComponentActivity;
import androidx.annotation.NonNull;
import androidx.camera.core.FocusMeteringAction;
import androidx.camera.core.ImageCapture;
import androidx.camera.core.ImageCaptureException;
import androidx.camera.view.CameraController;
import androidx.camera.view.LifecycleCameraController;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;

import java.io.File;
import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class PcPhotoCaptureActivity extends ComponentActivity {
    private static final int CAMERA_PERMISSION = 115;
    private static final int PANEL = 0xf21b2520;
    private static final int TEXT = 0xffedf6ef;
    private static final int MUTED = 0xffb3c4b7;
    private static final int ACCENT = 0xffc7f990;

    private enum Focus { AUTO, PENDING, LOCKED, FAILED, UNSUPPORTED }
    private final ExecutorService analysis = Executors.newSingleThreadExecutor();
    private final PhotoPreviewAnalyzer analyzer = new PhotoPreviewAnalyzer(sample -> runOnUiThread(() -> analyze(sample)));
    private Executor main;
    private LifecycleCameraController camera;
    private PreviewView preview;
    private Reticle reticle;
    private TextView status;
    private TextView progress;
    private Switch tracking;
    private Button primary;
    private PhotoDraft draft;
    private PhotoPreviewAnalyzer.Selection target;
    private PhotoPreviewAnalyzer.Point current;
    private PhotoPreviewAnalyzer.Point metered;
    private Focus focus = Focus.AUTO;
    private long focusRequested;
    private int focusRequest;
    private int photos;
    private long lastShot;
    private byte[] previousView;
    private boolean foreground;
    private boolean recording;
    private boolean shooting;
    private boolean storageFailed;
    private boolean cameraFailed;
    private MotionEvent activeTap;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        main = ContextCompat.getMainExecutor(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (saved != null) draft = PhotoDraft.find(this, saved.getString(CompanionActivity.EXTRA_CAMERA_DRAFT));
        if (draft != null) photos = draft.photos().size();
        if (saved != null && draft != null) {
            recording = saved.getBoolean("recording");
            previousView = saved.getByteArray("lastPhotoView");
        }
        buildScreen(saved == null || saved.getBoolean("track", true));
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            openCamera();
        } else {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, CAMERA_PERMISSION);
        }
    }

    @Override protected void onSaveInstanceState(@NonNull Bundle out) {
        super.onSaveInstanceState(out);
        if (draft != null) out.putString(CompanionActivity.EXTRA_CAMERA_DRAFT, draft.id());
        out.putBoolean("track", tracking.isChecked());
        out.putBoolean("recording", recording);
        out.putByteArray("lastPhotoView", previousView);
    }

    @Override protected void onResume() {
        super.onResume();
        foreground = true;
        if (camera == null && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            openCamera();
        }
    }

    @Override protected void onPause() {
        foreground = false;
        focusRequest++;
        metered = null;
        focus = Focus.AUTO;
        super.onPause();
    }

    @Override protected void onDestroy() {
        if (camera != null) {
            camera.clearImageAnalysisAnalyzer();
            preview.setController(null);
            camera.unbind();
        }
        analysis.shutdown();
        if (isFinishing()) discardEmptyDraft();
        super.onDestroy();
    }

    @Override public void onRequestPermissionsResult(int request, @NonNull String[] permissions,
                                                      @NonNull int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request != CAMERA_PERMISSION) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) openCamera();
        else status.setText("Allow camera access in Android Settings to take scan photos.");
    }

    private void buildScreen(boolean follow) {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xff101513);
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            root.setOnApplyWindowInsetsListener((view, insets) -> {
                var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return insets;
            });
        }
        setContentView(root);
        preview = new PreviewView(this);
        preview.setImplementationMode(PreviewView.ImplementationMode.COMPATIBLE);
        preview.setScaleType(PreviewView.ScaleType.FIT_CENTER);
        root.addView(preview, new FrameLayout.LayoutParams(-1, -1));
        reticle = new Reticle();
        root.addView(reticle, new FrameLayout.LayoutParams(-1, -1));
        preview.setContentDescription("Camera preview. Tap to set autofocus.");
        preview.setOnClickListener(view -> select(activeTap == null ? preview.getWidth() * .5f : activeTap.getX(),
                activeTap == null ? preview.getHeight() * .5f : activeTap.getY()));
        preview.setOnTouchListener((view, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_UP && event.getPointerCount() == 1) {
                activeTap = event;
                view.performClick();
                activeTap = null;
            }
            return true;
        });
        preview.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            if (target != null && (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop)) {
                clearTarget();
            }
        });

        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(6), 0, dp(8), 0);
        top.setBackground(panel());
        top.addView(button("Back", this::finish), new LinearLayout.LayoutParams(-2, dp(48)));
        TextView name = label("PC photo scan", 17, TEXT);
        name.setGravity(Gravity.CENTER);
        top.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
        Button options = button("⋮", this::cameraOptions);
        options.setContentDescription("Camera options");
        top.addView(options, new LinearLayout.LayoutParams(dp(46), dp(48)));
        overlay(root, top, Gravity.TOP);

        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);
        bottom.setPadding(dp(16), dp(12), dp(16), dp(10));
        bottom.setBackground(panel());
        status = label("Starting camera…", 16, TEXT);
        status.setMinLines(2);
        bottom.addView(status);
        progress = label("", 13, ACCENT);
        bottom.addView(progress);
        tracking = new Switch(this);
        tracking.setText(R.string.subject_tracking);
        tracking.setTextColor(TEXT);
        tracking.setChecked(follow);
        tracking.setOnCheckedChangeListener((view, checked) -> {
            if (current != null) select(current.x(), current.y());
            else clearTarget();
            updateProgress();
        });
        bottom.addView(tracking, new LinearLayout.LayoutParams(-1, dp(48)));
        primary = button("Start scan", this::startOrReview);
        primary.setTextColor(0xff172313);
        primary.setBackgroundTintList(android.content.res.ColorStateList.valueOf(ACCENT));
        bottom.addView(primary, new LinearLayout.LayoutParams(-1, dp(52)));
        overlay(root, bottom, Gravity.BOTTOM);
        updateProgress();
    }

    private void openCamera() {
        if (camera != null) return;
        try {
            camera = new LifecycleCameraController(this);
            camera.setEnabledUseCases(CameraController.IMAGE_CAPTURE | CameraController.IMAGE_ANALYSIS);
            camera.setTapToFocusEnabled(false);
            camera.setPinchToZoomEnabled(false);
            camera.setImageAnalysisAnalyzer(analysis, analyzer);
            preview.setController(camera);
            camera.bindToLifecycle(this);
            var initialized = camera.getInitializationFuture();
            initialized.addListener(() -> {
                if (isDestroyed()) return;
                try {
                    initialized.get();
                } catch (ExecutionException | RuntimeException error) {
                    showCameraFailure();
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                }
            }, main);
            preview.getPreviewStreamState().observe(this, stream -> {
                updateProgress();
                if (stream == PreviewView.StreamState.STREAMING && !recording && photos == 0) {
                    status.setText("Tap a detail on your subject to set focus.");
                }
            });
        } catch (RuntimeException error) {
            showCameraFailure();
        }
    }

    private void showCameraFailure() {
        cameraFailed = true;
        String message = "This camera could not start with subject autofocus. You can still use the AR camera.";
        status.setText(message);
        updateProgress();
        if (!isFinishing() && !isDestroyed()) new AlertDialog.Builder(this).setTitle("Camera unavailable")
                .setMessage(message).setNegativeButton("Dismiss", null)
                .setPositiveButton("Use AR camera", (dialog, which) -> startArCamera()).show();
    }

    private void cameraOptions() {
        new AlertDialog.Builder(this).setTitle("Camera options")
                .setItems(new String[]{"Use AR camera"}, (dialog, which) -> {
                    if (photos == 0 && !shooting) {
                        startArCamera();
                    } else {
                        new AlertDialog.Builder(this).setTitle("Switch to the AR camera?")
                                .setMessage("This set will be kept under Saved camera scans.")
                                .setNegativeButton("Cancel", null)
                                .setPositiveButton("Switch camera", (confirm, button) -> startArCamera()).show();
                    }
                }).show();
    }

    private void startArCamera() {
        recording = false;
        if (camera != null) camera.unbind();
        startActivity(new Intent(this, MainActivity.class).putExtra(MainActivity.EXTRA_START_PC_SCAN, true));
        finish();
    }

    private void select(float x, float y) {
        if (cameraFailed || camera == null || camera.getCameraControl() == null) return;
        target = new PhotoPreviewAnalyzer.Selection(x, y, false);
        analyzer.select(target);
        current = new PhotoPreviewAnalyzer.Point(x, y, 1);
        reticle.show(current, false);
        meter(current);
        updateProgress();
    }

    private void clearTarget() {
        target = null;
        analyzer.select(null);
        current = null;
        metered = null;
        focus = Focus.AUTO;
        focusRequest++;
        reticle.show(null, false);
        var control = camera == null ? null : camera.getCameraControl();
        if (control != null) control.cancelFocusAndMetering();
    }

    private void meter(PhotoPreviewAnalyzer.Point point) {
        var control = camera.getCameraControl();
        var info = camera.getCameraInfo();
        if (control == null || info == null) return;
        var region = preview.getMeteringPointFactory().createPoint(point.x(), point.y(), .15f);
        var request = new FocusMeteringAction.Builder(region, FocusMeteringAction.FLAG_AF)
                .disableAutoCancel().build();
        metered = point;
        focusRequested = SystemClock.elapsedRealtime();
        int version = ++focusRequest;
        if (!info.isFocusMeteringSupported(request)) {
            focus = Focus.UNSUPPORTED;
            startFollowing();
            return;
        }
        focus = Focus.PENDING;
        var result = control.startFocusAndMetering(request);
        result.addListener(() -> {
            if (version != focusRequest || isDestroyed()) return;
            try {
                focus = result.get().isFocusSuccessful() ? Focus.LOCKED : Focus.FAILED;
            } catch (ExecutionException | RuntimeException error) {
                focus = Focus.FAILED;
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                focus = Focus.FAILED;
            }
            startFollowing();
        }, main);
    }

    private void startFollowing() {
        if (target == null || target.follow() || !tracking.isChecked()) return;
        // Seed the tracker after the initial autofocus sweep, from the focused preview.
        target = new PhotoPreviewAnalyzer.Selection(target.x(), target.y(), true);
        analyzer.select(target);
    }

    private void analyze(PhotoPreviewAnalyzer.Sample sample) {
        if (!foreground || isFinishing() || cameraFailed || sample.selection() != target) return;
        PhotoPreviewAnalyzer.Point point = sample.point();
        boolean following = tracking.isChecked();
        if (!inView(point)) point = null;
        current = point;
        if (target != null && point != null) maintainFocus(point, sample.sharpness());
        boolean soft = sample.sharpness() == FocusQuality.Result.SOFT;
        boolean focused = focus == Focus.LOCKED || focus == Focus.AUTO || focus == Focus.UNSUPPORTED
                || focus == Focus.FAILED && sample.sharpness() == FocusQuality.Result.SHARP;
        reticle.show(point, focus == Focus.LOCKED && !soft);

        if (storageFailed) {
            setStatus("Couldn’t save photos. Check storage. Your earlier photos are saved.");
        } else if (photos >= PhotoRecorder.CAPTURE_LIMIT) {
            setStatus("Photo set complete");
        } else if (following && point == null) {
            setStatus(target == null ? "Tap a detail on your subject to set focus."
                    : "Subject lost. Bring it back into view or tap it again.");
        } else if (focus == Focus.PENDING) {
            setStatus("Focusing on the selected area…");
        } else if (soft || !focused) {
            setStatus("Soft focus. Hold steady or move back a little.");
        } else if (recording && sample.moving()) {
            setStatus("Move more slowly to keep the photos sharp.");
        } else if (recording) {
            setStatus("Circle the subject at different heights.");
            maybeTakePhoto(sample);
        } else {
            setStatus(focus == Focus.LOCKED ? "Focus acquired. Tap Start scan when ready."
                    : focus == Focus.UNSUPPORTED ? "This lens uses automatic focus. Tap Start scan when ready."
                    : "Tap Start scan when ready.");
        }
        updateProgress();
    }

    private void maintainFocus(PhotoPreviewAnalyzer.Point point, FocusQuality.Result sharpness) {
        if (metered == null) {
            meter(point);
            return;
        }
        if (!tracking.isChecked() || focus == Focus.UNSUPPORTED || focus == Focus.PENDING) return;
        long now = SystemClock.elapsedRealtime();
        boolean moved = Math.hypot(point.x() - metered.x(), point.y() - metered.y())
                > Math.min(preview.getWidth(), preview.getHeight()) * .055;
        boolean changedDistance = Math.abs(Math.log(point.scale() / metered.scale())) > .16;
        boolean needsFocus = sharpness == FocusQuality.Result.SOFT || focus == Focus.FAILED;
        if (now - focusRequested > 800 && (moved || changedDistance || needsFocus && now - focusRequested > 1600)) {
            meter(point);
        }
    }

    private boolean inView(PhotoPreviewAnalyzer.Point point) {
        return point != null && point.x() >= 0 && point.y() >= 0
                && point.x() < preview.getWidth() && point.y() < preview.getHeight();
    }

    private void startOrReview() {
        if (recording || photos >= PcClient.MIN_PHOTOS && (cameraFailed || storageFailed)) {
            if (photos < PcClient.MIN_PHOTOS || shooting) return;
            recording = false;
            setResult(RESULT_OK, new Intent().putExtra(CompanionActivity.EXTRA_CAMERA_DRAFT, draft.id()));
            finish();
            return;
        }
        if (tracking.isChecked() && target == null) return;
        if (draft == null) try {
            draft = PhotoDraft.create(this);
        } catch (IOException error) {
            status.setText("Couldn’t save photos. Check available storage.");
            return;
        }
        recording = true;
        updateProgress();
    }

    private void maybeTakePhoto(PhotoPreviewAnalyzer.Sample sample) {
        long time = SystemClock.elapsedRealtime();
        if (shooting || time - lastShot < 550 || preview.getPreviewStreamState().getValue() != PreviewView.StreamState.STREAMING
                || previousView != null && PhotoPreviewAnalyzer.difference(previousView, sample.scene()) < 5) return;
        File temporary;
        try {
            temporary = File.createTempFile("camera-", ".part", draft.directory());
        } catch (IOException error) {
            storageFailed = true;
            return;
        }
        shooting = true;
        lastShot = time;
        try {
            camera.takePicture(new ImageCapture.OutputFileOptions.Builder(temporary).build(), main,
                new ImageCapture.OnImageSavedCallback() {
                    @Override public void onImageSaved(@NonNull ImageCapture.OutputFileResults results) {
                        if (!isFinishing() && !isDestroyed()) {
                            File file = new File(draft.directory(), String.format(Locale.ROOT, "%04d.jpg", photos + 1));
                            if (temporary.renameTo(file)) {
                                photos++;
                                previousView = sample.scene();
                            } else {
                                storageFailed = true;
                            }
                        }
                        finishPhoto(temporary);
                    }

                    @Override public void onError(@NonNull ImageCaptureException error) {
                        finishPhoto(temporary);
                        if (foreground && !isFinishing()) {
                            if (error.getImageCaptureError() == ImageCapture.ERROR_FILE_IO) storageFailed = true;
                            else showCameraFailure();
                        }
                    }
                });
        } catch (IllegalStateException error) {
            finishPhoto(temporary);
            showCameraFailure();
        }
    }

    private void finishPhoto(File temporary) {
        temporary.delete();
        shooting = false;
        if (isFinishing()) discardEmptyDraft();
        else if (!isDestroyed()) updateProgress();
    }

    private void discardEmptyDraft() {
        if (draft != null && photos == 0 && !shooting) draft.discard();
    }

    private void updateProgress() {
        boolean review = recording || photos >= PcClient.MIN_PHOTOS && (cameraFailed || storageFailed);
        String count = recording && photos < PcClient.MIN_PHOTOS
                ? getString(R.string.photos_needed_to_send, photos, PcClient.MIN_PHOTOS)
                : photos == 0 ? "" : getResources().getQuantityString(R.plurals.photo_count, photos, photos);
        if (!count.contentEquals(progress.getText())) progress.setText(count);
        String action = getString(review ? R.string.review_send : R.string.start_scan);
        if (!action.contentEquals(primary.getText())) primary.setText(action);
        boolean ready = preview.getPreviewStreamState().getValue() == PreviewView.StreamState.STREAMING;
        primary.setEnabled(review ? photos >= PcClient.MIN_PHOTOS && !shooting
                : ready && !cameraFailed && (!tracking.isChecked() || target != null));
    }

    private void setStatus(String message) {
        if (!message.contentEquals(status.getText())) status.setText(message);
    }

    private void overlay(FrameLayout root, View view, int gravity) {
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(-1, -2, gravity);
        params.setMargins(dp(12), dp(10), dp(12), dp(10));
        root.addView(view, params);
    }

    private GradientDrawable panel() {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(PANEL);
        shape.setCornerRadius(dp(16));
        return shape;
    }

    private TextView label(String value, int size, int color) {
        TextView text = new TextView(this);
        text.setText(value);
        text.setTextSize(size);
        text.setTextColor(color);
        return text;
    }

    private Button button(String label, Runnable action) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextColor(TEXT);
        button.setOnClickListener(view -> action.run());
        return button;
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private final class Reticle extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private PhotoPreviewAnalyzer.Point point;
        private boolean focused;

        Reticle() {
            super(PcPhotoCaptureActivity.this);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(2));
        }

        void show(PhotoPreviewAnalyzer.Point at, boolean locked) {
            if (point == null ? at == null : point.equals(at) && focused == locked) return;
            point = at;
            focused = locked;
            invalidate();
        }

        @Override protected void onDraw(@NonNull Canvas canvas) {
            if (point == null) return;
            paint.setColor(focused ? ACCENT : MUTED);
            canvas.drawCircle(point.x(), point.y(), dp(24), paint);
        }
    }
}
