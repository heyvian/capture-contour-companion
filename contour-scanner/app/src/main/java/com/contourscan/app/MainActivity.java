package com.contourscan.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.opengl.GLSurfaceView;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import androidx.core.view.ViewCompat;
import com.google.ar.core.ArCoreApk;
import com.google.ar.core.CameraConfig;
import com.google.ar.core.CameraConfigFilter;
import com.google.ar.core.Config;
import com.google.ar.core.Session;
import com.google.ar.core.exceptions.CameraNotAvailableException;
import com.google.ar.core.exceptions.UnavailableException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    static final String EXTRA_START_PC_SCAN = "pc-photo-scan";
    private static final int BG = Color.rgb(16, 21, 19);
    private static final int PANEL = Color.rgb(27, 37, 32);
    private static final int BORDER = Color.rgb(53, 70, 61);
    private static final int TEXT = Color.rgb(237, 246, 239);
    private static final int MUTED = Color.rgb(173, 190, 178);
    private static final int ACCENT = Color.rgb(199, 249, 144);
    private static final int INK = Color.rgb(22, 36, 15);
    private static final int CAMERA_PERMISSION = 81;
    private static final int SAVE_DOCUMENT = 82;
    private static final int PC_PHOTO_CAPTURE = 84;

    private final ExecutorService work = Executors.newSingleThreadExecutor();
    private final ExecutorService pcLookup = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable pollPcScans = this::refreshPcScans;
    private FrameLayout root;
    private AppUpdates appUpdates;
    private TextView updateAction;
    private ScanStore store;
    private RemoteStore remote;
    private LinearLayout scanLibrary;
    private List<RemoteStore.Completed> completed = List.of();
    private boolean checkingPcScans;
    private boolean reprocessing;
    private PcClient.Cancel pcDownload;
    private GLSurfaceView surface;
    private Session arSession;
    private CaptureView capture;
    private ScanMode pendingMode;
    private ScanMode captureMode;
    private ObjectSize objectSize = ObjectSize.MEDIUM;
    private boolean discardCapturePhotos;
    private String reviewName;
    private MeshData reviewMesh;
    private ScanStore.Entry reviewEntry;
    private String openingEntryId;
    private MeshExport.Format pendingExport;
    private boolean foreground;
    private boolean surfaceActive;
    private boolean arActive;
    private boolean installRequested;
    private boolean checkingDevice;
    private boolean startedCapture;
    private boolean processing;
    private boolean loadingEntry;
    private TextView statusTitle;
    private TextView statusHint;
    private TextView statusCount;
    private TextView captureButton;
    private Switch subjectTracking;

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        if (Build.VERSION.SDK_INT >= 29) getWindow().setNavigationBarContrastEnforced(false);
        store = new ScanStore(getFilesDir());
        remote = new RemoteStore(this);
        root = new FrameLayout(this);
        root.setBackgroundColor(BG);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            } else {
                view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        else root.setOnApplyWindowInsetsListener(null);
        setContentView(root);
        appUpdates = new AppUpdates(this, available -> {
            if (updateAction != null) updateAction.setText(available ? R.string.update_available : R.string.updates);
        });
        showHome();
        if (saved == null) return;
        String export = saved.getString("export");
        if (export != null) pendingExport = MeshExport.Format.valueOf(export);
        String id = saved.getString("entry");
        if (id != null) openEntry(id);
    }

    @Override protected void onResume() {
        super.onResume();
        foreground = true;
        if (arSession != null) {
            try {
                arSession.resume();
                arActive = true;
            } catch (CameraNotAvailableException error) {
                showHome();
                message("Camera unavailable", "Close other apps using the camera, then start a new scan.");
                return;
            }
        }
        startSurface();
        if (atLibrary()) {
            completed = remote.completed();
            renderScans();
        }
        refreshPcScans();
        if (capture == null && reviewMesh == null) appUpdates.atHome();
        if (installRequested && pendingMode != null) installAndOpen();
        if (getIntent().getBooleanExtra(EXTRA_START_PC_SCAN, false)) {
            getIntent().removeExtra(EXTRA_START_PC_SCAN);
            checkDevice(ScanMode.PHOTO);
        }
    }

    @Override protected void onPause() {
        foreground = false;
        ui.removeCallbacks(pollPcScans);
        pauseSurface();
        if (arActive) {
            arSession.pause();
            arActive = false;
        }
        super.onPause();
    }

    @Override protected void onDestroy() {
        if (appUpdates != null) appUpdates.close();
        releaseScene();
        if (pcDownload != null) pcDownload.stop();
        pcLookup.shutdownNow();
        work.shutdown();
        super.onDestroy();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (reviewEntry != null) out.putString("entry", reviewEntry.id());
        else if (openingEntryId != null) out.putString("entry", openingEntryId);
        if (pendingExport != null) out.putString("export", pendingExport.name());
    }

    @Override public void onBackPressed() {
        if (capture != null) {
            leaveCapture();
        } else if (reviewMesh != null) {
            showHome();
        } else {
            super.onBackPressed();
        }
    }

    private void showHome() {
        releaseScene();
        root.removeAllViews();
        reviewMesh = null;
        reviewEntry = null;
        reviewName = null;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        scroll.setVerticalScrollBarEnabled(false);
        root.addView(scroll, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout page = column();
        page.setPadding(dp(22), dp(18), dp(22), dp(28));
        scroll.addView(page, new ScrollView.LayoutParams(-1, -2));

        LinearLayout brandBar = row();
        TextView brand = label("CONTOUR", 13, ACCENT, true);
        brand.setLetterSpacing(.18f);
        brandBar.addView(brand, new LinearLayout.LayoutParams(0, -2, 1));
        TextView help = action("Help", false, this::showHelp);
        updateAction = action(getString(R.string.updates), false, appUpdates::show);
        brandBar.addView(updateAction, new LinearLayout.LayoutParams(dp(118), dp(48)));
        brandBar.addView(help, new LinearLayout.LayoutParams(dp(72), dp(48)));
        page.addView(brandBar);

        TextView title = label("3D scanner", 39, TEXT, true);
        add(page, title, 4, -2);
        add(page, label("Capture, review and export 3D models on your phone.", 15, MUTED, false), 7, -2);
        add(page, action("New scan", true, this::chooseMode), 22, 56);
        add(page, action("PC processing", false,
                () -> startActivity(new Intent(this, CompanionActivity.class))), 8, 50);

        add(page, label("Your scans", 21, TEXT, true), 24, -2);
        scanLibrary = column();
        page.addView(scanLibrary);
        completed = remote.completed();
        renderScans();
        refreshPcScans();
    }

    private void renderScans() {
        scanLibrary.removeAllViews();
        List<ScanStore.Entry> entries = store.entries();
        if (entries.isEmpty() && completed.isEmpty()) {
            TextView empty = label("Saved scans will appear here.", 14, MUTED, false);
            empty.setPadding(dp(14), dp(13), dp(14), dp(13));
            empty.setBackground(shape(PANEL, 12, BORDER));
            add(scanLibrary, empty, 9, -2);
        }
        var savedIds = new HashSet<String>();
        for (ScanStore.Entry entry : entries) {
            savedIds.add(entry.id());
            String date = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                    .format(new Date(entry.time()));
            addScanCard(remote.scanTitle(entry.id(), entry.name()), qualityPrefix(pcScan(entry.id())) + date,
                    () -> openEntry(entry.id()));
        }
        for (RemoteStore.Completed scan : completed) {
            if (savedIds.contains(scan.localId())) continue;
            String date = scan.created() > 0 ? " · " + DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                    .format(new Date(scan.created())) : "";
            addScanCard(remote.scanTitle(scan.localId(), scan.name()),
                    qualityPrefix(scan) + scan.photos() + " photos" + date + " · Download to view", () -> openPcScan(scan));
        }
    }

    private RemoteStore.Completed pcScan(String localId) {
        for (RemoteStore.Completed scan : completed) {
            if (scan.localId().equals(localId)) return scan;
        }
        return null;
    }

    private static String qualityPrefix(RemoteStore.Completed scan) {
        ScanQuality quality = scan == null ? null : ScanQuality.fromKey(scan.quality());
        return quality == null ? "" : quality.label + " · ";
    }

    private void addScanCard(String title, String subtitle, Runnable open) {
        LinearLayout card = column();
        card.setPadding(dp(14), dp(11), dp(14), dp(11));
        card.setBackground(ripple(PANEL, 12, BORDER));
        makeButton(card, open);
        card.addView(label(title, 16, TEXT, true));
        add(card, label(subtitle, 13, MUTED, false), 3, -2);
        add(scanLibrary, card, 9, -2);
    }

    private boolean atLibrary() {
        return foreground && scanLibrary != null && scanLibrary.isAttachedToWindow();
    }

    private void refreshPcScans() {
        ui.removeCallbacks(pollPcScans);
        if (!atLibrary()) return;
        List<PcClient.Pc> paired = remote.pcs();
        // Keep refreshing while Home is open so a PC scan can appear when it finishes.
        if (paired.isEmpty()) return;
        ui.postDelayed(pollPcScans, 7000);
        if (checkingPcScans) return;
        checkingPcScans = true;
        pcLookup.execute(() -> {
            var network = PcRouting.network(this, remote.wifiOnly(), null);
            if (network != null) for (PcClient.Pc pc : paired) {
                if (Thread.currentThread().isInterrupted()) break;
                try {
                    remote.rememberCompleted(pc, PcClient.jobs(pc, network));
                } catch (IOException ignored) {
                    // Previously discovered results stay in the library while a PC is away.
                }
            }
            List<RemoteStore.Completed> found = remote.completed();
            ui.post(() -> {
                checkingPcScans = false;
                if (atLibrary() && !isDestroyed() && !completed.equals(found)) {
                    completed = found;
                    renderScans();
                }
            });
        });
    }

    private void showHelp() {
        message("How to scan",
                "Use a phone that supports ARCore Depth. Move slowly around a still subject in good light. "
                + "Start about an arm’s length away and include different heights. Tap Finish to build "
                + "your model, then Export to save it as GLB or PLY.");
    }

    private void chooseMode() {
        if (checkingDevice || installRequested) return;
        List<ScanChoice> options = new ArrayList<>();
        for (ScanMode mode : ScanMode.values()) {
            Runnable next = switch (mode) {
                case PHOTO -> () -> startActivityForResult(new Intent(this, PcPhotoCaptureActivity.class), PC_PHOTO_CAPTURE);
                case OBJECT -> this::chooseObjectSize;
                case SPACE -> () -> checkDevice(mode);
            };
            options.add(new ScanChoice(mode.title, mode.description, mode.icon, next));
        }
        showScanChoices("Choose scan mode", options, false);
    }

    private void chooseObjectSize() {
        List<ScanChoice> options = new ArrayList<>();
        for (ObjectSize size : ObjectSize.values()) {
            options.add(new ScanChoice(size.width, size.description, 0, () -> {
                objectSize = size;
                checkDevice(ScanMode.OBJECT);
            }));
        }
        showScanChoices("Object width", options, true);
    }

    private record ScanChoice(String title, String detail, int icon, Runnable select) {}

    private void showScanChoices(String title, List<ScanChoice> options, boolean choosingSize) {
        Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(!choosingSize);
        if (choosingSize) dialog.setOnCancelListener(ignored -> chooseMode());

        ScrollView scroll = new ScrollView(this);
        scroll.setBackground(shape(BG, 24, BORDER));
        scroll.setClipToOutline(true);
        LinearLayout content = column();
        content.setPadding(dp(16), dp(20), dp(16), dp(14));
        scroll.addView(content, new ScrollView.LayoutParams(-1, -2));
        TextView heading = label(title, 23, TEXT, true);
        ViewCompat.setAccessibilityHeading(heading, true);
        heading.setPadding(dp(4), 0, dp(4), dp(7));
        content.addView(heading);
        for (ScanChoice choice : options) {
            LinearLayout option = row();
            option.setPadding(dp(12), dp(12), dp(12), dp(12));
            option.setMinimumHeight(dp(62));
            option.setBackground(ripple(PANEL, 14, BORDER));
            if (choice.icon() != 0) {
                ImageView icon = new ImageView(this);
                icon.setImageResource(choice.icon());
                icon.setColorFilter(ACCENT);
                icon.setPadding(dp(8), dp(8), dp(8), dp(8));
                icon.setBackground(shape(0xff293a2e, 10, 0));
                LinearLayout.LayoutParams iconSize = new LinearLayout.LayoutParams(dp(38), dp(38));
                iconSize.setMarginEnd(dp(12));
                option.addView(icon, iconSize);
            }
            LinearLayout caption = column();
            caption.addView(label(choice.title(), 16, TEXT, true));
            add(caption, label(choice.detail(), 13, MUTED, false), 4, -2);
            option.addView(caption, new LinearLayout.LayoutParams(0, -2, 1));
            TextView arrow = label("›", 23, ACCENT, false);
            arrow.setPaddingRelative(dp(8), 0, 0, 0);
            option.addView(arrow);
            for (int i = 0; i < option.getChildCount(); i++) {
                option.getChildAt(i).setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            }
            option.setContentDescription(choice.title() + ". " + choice.detail());
            makeButton(option, () -> {
                dialog.dismiss();
                choice.select().run();
            });
            add(content, option, 8, -2);
        }
        TextView dismiss = action(choosingSize ? "Back" : "Cancel", false, dialog::cancel);
        dismiss.setMinHeight(dp(48));
        dismiss.setPadding(dp(16), dp(8), dp(16), dp(8));
        LinearLayout.LayoutParams footer = new LinearLayout.LayoutParams(-2, -2);
        footer.topMargin = dp(12);
        footer.gravity = Gravity.END;
        content.addView(dismiss, footer);

        dialog.setContentView(scroll);
        Window window = dialog.getWindow();
        window.setTitle(title);
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.setDimAmount(.62f);
        dialog.show();
        int available = getResources().getConfiguration().screenWidthDp;
        window.setLayout(dp(Math.min(440, available - 32)), WindowManager.LayoutParams.WRAP_CONTENT);
    }

    private void checkDevice(ScanMode mode) {
        checkingDevice = true;
        ArCoreApk.getInstance().checkAvailabilityAsync(this, availability -> runOnUiThread(() -> {
            checkingDevice = false;
            if (isFinishing() || isDestroyed() || !foreground) return;
            if (!availability.isSupported()) {
                if (availability.isUnknown()) {
                    message("Couldn’t check camera support",
                            "Check that Google Play Services for AR is available, then try again.");
                } else {
                    message("Depth scanning unavailable",
                            "Object and Space scans require ARCore Depth support.");
                }
                return;
            }
            pendingMode = mode;
            if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                installAndOpen();
            } else {
                requestPermissions(new String[]{Manifest.permission.CAMERA}, CAMERA_PERMISSION);
            }
        }));
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] result) {
        super.onRequestPermissionsResult(request, permissions, result);
        if (request != CAMERA_PERMISSION || pendingMode == null) return;
        if (result.length > 0 && result[0] == PackageManager.PERMISSION_GRANTED) {
            installAndOpen();
        } else {
            pendingMode = null;
            new AlertDialog.Builder(this).setTitle("Camera access required")
                    .setMessage("Allow camera access in Settings to capture a scan.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Settings", (dialog, button) -> startActivity(new Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()))))
                    .show();
        }
    }

    private void installAndOpen() {
        try {
            ArCoreApk.InstallStatus status = ArCoreApk.getInstance().requestInstall(this, !installRequested);
            if (status == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
                installRequested = true;
                return;
            }
            installRequested = false;
            Session session = new Session(this);
            boolean opened = false;
            PhotoDraft draft = null;
            try {
                ScanMode mode = pendingMode;
                if (mode.savesPhotos()) preferPhotoResolution(session, mode);
                if (mode != ScanMode.PHOTO && !session.isDepthModeSupported(Config.DepthMode.AUTOMATIC)) {
                    message("ARCore Depth unavailable",
                            "Choose PC photo scan to capture images on this phone.");
                    return;
                }
                Config config = new Config(session);
                config.setDepthMode(session.isDepthModeSupported(Config.DepthMode.AUTOMATIC)
                        ? Config.DepthMode.AUTOMATIC : Config.DepthMode.DISABLED);
                config.setFocusMode(Config.FocusMode.AUTO);
                config.setPlaneFindingMode(mode == ScanMode.OBJECT ? Config.PlaneFindingMode.HORIZONTAL
                        : Config.PlaneFindingMode.DISABLED);
                session.configure(config);
                if (mode.savesPhotos()) {
                    try {
                        draft = PhotoDraft.create(this);
                    } catch (IOException error) {
                        if (mode == ScanMode.PHOTO) throw error;
                        toast("Camera photos could not be saved. You can still build a model on the phone.");
                    }
                }
                if (foreground) session.resume();
                showCapture(session, mode, draft);
                opened = true;
            } finally {
                if (!opened) {
                    if (draft != null) draft.discard();
                    session.close();
                }
            }
        } catch (IOException error) {
            message("Could not save camera photos", "Check the available storage on the phone and try again.");
        } catch (UnavailableException | CameraNotAvailableException | RuntimeException error) {
            installRequested = false;
            Log.w("Contour", "Unable to start ARCore", error);
            message("Scanner could not start", "Check camera access and Google Play Services for AR, then try again.");
        } finally {
            if (capture != null || !installRequested) pendingMode = null;
            if (capture != null || pendingMode == null) installRequested = false;
        }
    }

    private void preferPhotoResolution(Session session, ScanMode mode) {
        CameraConfig initial = session.getCameraConfig();
        CameraConfig best = initial;
        CameraConfigFilter filter = new CameraConfigFilter(session)
                .setTargetFps(EnumSet.of(CameraConfig.TargetFps.TARGET_FPS_30));
        for (CameraConfig config : session.getSupportedCameraConfigs(filter)) {
            if (!config.getCameraId().equals(initial.getCameraId())) continue;
            if (mode == ScanMode.OBJECT && config.getDepthSensorUsage() != initial.getDepthSensorUsage()) continue;
            if (photoPixels(config) > photoPixels(best)) best = config;
        }
        if (best == initial) return;
        try {
            session.setCameraConfig(best);
            if (mode == ScanMode.OBJECT && !session.isDepthModeSupported(Config.DepthMode.AUTOMATIC)) {
                session.setCameraConfig(initial);
            }
        } catch (IllegalArgumentException error) {
            Log.w("Contour", "Keeping the default camera configuration", error);
            session.setCameraConfig(initial);
        }
    }

    private static long photoPixels(CameraConfig config) {
        return (long) config.getImageSize().getWidth() * config.getImageSize().getHeight();
    }

    private void showCapture(Session session, ScanMode mode, PhotoDraft draft) {
        releaseScene();
        root.removeAllViews();
        arSession = session;
        arActive = foreground;
        captureMode = mode;
        startedCapture = false;
        processing = false;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        Reticle guide = new Reticle();
        final CaptureView[] current = new CaptureView[1];
        current[0] = new CaptureView(this, session, mode, objectSize, draft, status -> {
            if (capture == current[0]) {
                if (mode == ScanMode.OBJECT && status.frames() > 0) guide.selectionLocked = true;
                updateCapture(status);
            }
        }, marker -> {
            if (capture == current[0]) guide.setMarker(marker);
        });
        capture = current[0];
        surface = capture;
        root.addView(capture, new FrameLayout.LayoutParams(-1, -1));

        root.addView(guide, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout toolbar = row();
        toolbar.setPadding(dp(10), 0, dp(13), 0);
        toolbar.setBackground(shape(0xe719231d, 16, BORDER));
        toolbar.setClickable(true);
        toolbar.addView(action("Back", false, this::leaveCapture),
                new LinearLayout.LayoutParams(dp(66), dp(48)));
        TextView modeLabel = label(mode == ScanMode.PHOTO ? mode.title : mode.title + " scan", 16, TEXT, true);
        modeLabel.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        toolbar.addView(modeLabel, new LinearLayout.LayoutParams(0, -1, 1));
        FrameLayout.LayoutParams top = new FrameLayout.LayoutParams(-1, dp(52), Gravity.TOP);
        top.setMargins(dp(12), dp(10), dp(12), 0);
        root.addView(toolbar, top);

        LinearLayout panel = column();
        panel.setPadding(dp(16), dp(12), dp(16), dp(14));
        panel.setBackground(shape(0xf219231d, 18, BORDER));
        panel.setClickable(true);
        statusTitle = label("Starting camera", 20, TEXT, true);
        statusHint = label("Point your camera at the subject.", 14, MUTED, false);
        statusCount = label("", 12, ACCENT, true);
        statusCount.setVisibility(View.GONE);
        panel.addView(statusTitle);
        add(panel, statusHint, 4, -2);
        add(panel, statusCount, 7, -2);
        subjectTracking = new Switch(this);
        if (mode == ScanMode.OBJECT) {
            guide.setTracking(true);
            subjectTracking.setText("Pause on blurry views");
        } else if (mode == ScanMode.PHOTO) {
            subjectTracking.setText("Track selected focus area");
        } else {
            subjectTracking.setText(R.string.subject_tracking);
        }
        subjectTracking.setTextColor(TEXT);
        subjectTracking.setMinHeight(dp(48));
        subjectTracking.setOnCheckedChangeListener((view, enabled) -> {
            if (mode != ScanMode.OBJECT) guide.setTracking(enabled);
            current[0].setSubjectTracking(enabled);
        });
        add(panel, subjectTracking, 4, 48);
        captureButton = action("Start scan", true, () -> {
            if (!startedCapture) {
                startedCapture = true;
                capture.begin();
                if (mode == ScanMode.PHOTO) captureButton.setText(R.string.review_send);
                else captureButton.setText(R.string.finish_scan);
                setEnabled(captureButton, false);
            } else {
                finishCapture();
            }
        });
        add(panel, captureButton, 4, 52);
        FrameLayout.LayoutParams bottom = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        bottom.setMargins(dp(12), 0, dp(12), dp(10));
        root.addView(panel, bottom);
        startSurface();
    }

    private void updateCapture(CaptureView.Status status) {
        if (processing) return;
        statusTitle.setText(status.title());
        statusHint.setText(status.hint());
        statusCount.setVisibility(startedCapture ? View.VISIBLE : View.GONE);
        String points = String.format(Locale.getDefault(), "%,d surface samples", status.samples());
        String photos = String.format(Locale.getDefault(), "%,d photos", status.photos());
        statusCount.setText(switch (captureMode) {
            case PHOTO -> photos;
            case OBJECT -> points + "  ·  " + (status.photoError() ? "Photo saving stopped" : photos);
            case SPACE -> points + "  ·  " + status.frames() + " viewpoints";
        });
        if (startedCapture) {
            boolean hasDepth = status.samples() >= 40 && (captureMode != ScanMode.OBJECT || status.frames() >= 3);
            setEnabled(captureButton, status.photos() >= PcClient.MIN_PHOTOS || hasDepth);
        }
    }

    private void finishCapture() {
        if (processing || capture == null) return;
        processing = true;
        setEnabled(captureButton, false);
        subjectTracking.setEnabled(false);
        if (captureMode == ScanMode.PHOTO) {
            statusTitle.setText(R.string.saving_camera_photos);
            statusHint.setText("");
        } else {
            statusTitle.setText(R.string.building_model);
            statusHint.setText(R.string.combining_surfaces);
        }
        CaptureView origin = capture;
        ScanMode mode = captureMode;
        String name = captureMode.title + " scan";
        capture.take(scan -> {
            if (capture != origin || isDestroyed()) return;
            if (mode == ScanMode.PHOTO) {
                showHome();
                reviewCameraPhotos(scan.draft());
                return;
            }
            work.execute(() -> {
                SparseFusion data = scan.fusion();
                MeshData mesh = data == null ? null : data.mesh();
                if (mesh == null || mesh.vertices() == 0) {
                    runOnUiThread(() -> {
                        if (capture != origin || isDestroyed()) return;
                        if (scan.draft() != null && scan.draft().photos().size() >= PcClient.MIN_PHOTOS) {
                            showHome();
                            reviewCameraPhotos(scan.draft());
                            return;
                        }
                        processing = false;
                        subjectTracking.setEnabled(true);
                        statusTitle.setText(R.string.more_depth_needed);
                        statusHint.setText(R.string.capture_more_detail);
                        origin.returnToScan();
                    });
                    return;
                }
                ScanStore.Entry entry = null;
                try {
                    entry = store.save(name, mesh);
                    if (scan.draft() != null && !scan.draft().photos().isEmpty()) {
                        getSharedPreferences("scan-photos", MODE_PRIVATE).edit()
                                .putString(entry.id(), scan.draft().id()).apply();
                    }
                } catch (IOException error) {
                    Log.e("Contour", "Saving scan failed", error);
                }
                ScanStore.Entry saved = entry;
                runOnUiThread(() -> {
                    if (capture != origin || isDestroyed()) return;
                    showReview(mesh, name, saved, scan.draft());
                    if (saved == null) toast("Couldn’t save to the library. You can still export this model.");
                });
            });
        });
    }

    private void leaveCapture() {
        if (processing) {
            toast("The scan is being saved.");
            return;
        }
        if (startedCapture) {
            AlertDialog.Builder dialog = new AlertDialog.Builder(this).setTitle("Leave this scan?")
                    .setNegativeButton("Keep scanning", null)
                    .setPositiveButton("Discard", (ignored, button) -> {
                        discardCapturePhotos = true;
                        showHome();
                    });
            if (captureMode.savesPhotos()) {
                dialog.setNeutralButton("Keep photos", (ignored, button) -> showHome());
            }
            dialog.show();
        } else showHome();
    }

    private void openEntry(String id) {
        if (loadingEntry || isDestroyed()) return;
        loadingEntry = true;
        openingEntryId = id;
        work.execute(() -> {
            try {
                ScanStore.Entry entry = store.entry(id);
                MeshData mesh = store.load(id);
                runOnUiThread(() -> {
                    loadingEntry = false;
                    openingEntryId = null;
                    if (!isDestroyed() && capture == null) showReview(mesh, entry.name(), entry);
                });
            } catch (IOException error) {
                runOnUiThread(() -> {
                    loadingEntry = false;
                    openingEntryId = null;
                    if (!isDestroyed()) toast("Couldn’t open the saved scan.");
                });
            }
        });
    }

    private void openPcScan(RemoteStore.Completed scan) {
        if (loadingEntry || pcDownload != null || !atLibrary()) return;
        boolean wifiOnly = remote.wifiOnly();
        var network = PcRouting.network(this, wifiOnly, null);
        if (network == null) {
            toast(wifiOnly ? "Connect to Wi-Fi to open this PC scan." : "Connect to a network to open this PC scan.");
            return;
        }
        PcClient.Cancel cancel = new PcClient.Cancel();
        pcDownload = cancel;
        AlertDialog progress = new AlertDialog.Builder(this).setTitle("Opening PC scan")
                .setMessage("Downloading the model from " + scan.pc().name() + "…")
                .setNegativeButton("Cancel", (dialog, button) -> cancel.stop())
                .setOnCancelListener(dialog -> cancel.stop()).show();
        work.execute(() -> {
            File temporary = null;
            try {
                if (wifiOnly) cancel.requireRoute(() -> network.equals(PcRouting.network(this, true, null)));
                temporary = File.createTempFile("pc-model-", ".ply", getCacheDir());
                try (FileOutputStream out = new FileOutputStream(temporary)) {
                    PcClient.download(scan.pc(), network, scan.job(), out, cancel);
                }
                cancel.clearRouteCheck();
                ui.post(() -> {
                    if (progress.isShowing()) progress.setMessage("Preparing the model for the viewer…");
                });
                PlyImport.Result model;
                try (FileInputStream input = new FileInputStream(temporary)) {
                    model = PlyImport.read(input, cancel);
                }
                cancel.check();
                ScanStore.Entry entry = store.savePcScan(scan, model.mesh());
                ui.post(() -> {
                    pcDownload = null;
                    progress.dismiss();
                    if (isDestroyed() || !atLibrary()) return;
                    if (cancel.stopped()) {
                        renderScans();
                        return;
                    }
                    showReview(model.mesh(), entry.name(), entry);
                    if (model.reduced()) toast("Point cloud preview saved. Get the full PLY from PC processing.");
                });
            } catch (IOException error) {
                ui.post(() -> {
                    pcDownload = null;
                    progress.dismiss();
                    if (isDestroyed() || !atLibrary() || cancel.stopped()) return;
                    String detail = error instanceof java.net.SocketTimeoutException
                            ? scan.pc().name() + " did not respond. Check that Companion is open and try again."
                            : error.getMessage();
                    message("Couldn’t open the PC scan", detail);
                });
            } finally {
                if (temporary != null) temporary.delete();
            }
        });
    }

    private void showReview(MeshData mesh, String name, ScanStore.Entry entry) {
        String id = getSharedPreferences("scan-photos", MODE_PRIVATE).getString(entry.id(), null);
        showReview(mesh, name, entry, PhotoDraft.find(this, id));
    }

    private void showReview(MeshData mesh, String name, ScanStore.Entry entry, PhotoDraft draft) {
        releaseScene();
        root.removeAllViews();
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        reviewMesh = mesh;
        reviewName = entry == null ? name : remote.scanTitle(entry.id(), name);
        reviewEntry = entry;

        LinearLayout page = column();
        page.setPadding(dp(16), dp(8), dp(16), dp(12));
        root.addView(page, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout header = row();
        header.addView(action("Back", false, this::showHome),
                new LinearLayout.LayoutParams(dp(70), dp(48)));
        TextView title = label(reviewName, 21, TEXT, true);
        title.setMaxLines(2);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setPadding(dp(9), 0, 0, 0);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        if (entry != null) {
            TextView options = action("⋮", false, () -> scanOptions(entry, title));
            options.setContentDescription("Scan options");
            header.addView(options, new LinearLayout.LayoutParams(dp(48), dp(48)));
        }
        page.addView(header);

        FrameLayout stage = new FrameLayout(this);
        stage.setBackground(shape(PANEL, 16, BORDER));
        stage.setClipToOutline(true);
        ModelView viewer = new ModelView(this, mesh);
        stage.addView(viewer, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout.LayoutParams stageSize = new LinearLayout.LayoutParams(-1, 0, 1);
        stageSize.topMargin = dp(10);
        page.addView(stage, stageSize);
        surface = viewer;
        startSurface();

        LinearLayout details = column();
        details.setPadding(dp(14), dp(11), dp(14), dp(11));
        details.setBackground(shape(PANEL, 14, BORDER));
        String topology = mesh.faces() == 0
                ? String.format(Locale.getDefault(), "Point cloud  ·  %,d points", mesh.vertices())
                : String.format(Locale.getDefault(), "Mesh  ·  %,d triangles", mesh.faces());
        details.addView(label(topology, 15, TEXT, true));
        if (draft != null) add(details, label("On-device depth preview", 13, MUTED, false), 4, -2);
        boolean metric = entry == null || !entry.pcScan();
        String spans = String.format(Locale.getDefault(), "Bounds  %.2f × %.2f × %.2f%s",
                mesh.extent(0), mesh.extent(1), mesh.extent(2), metric ? " m" : "");
        add(details, label(spans, 13, MUTED, false), 4, -2);
        add(page, details, 10, -2);
        boolean canSend = draft != null && draft.photos().size() >= PcClient.MIN_PHOTOS;
        if (canSend) add(page, action("Send captured photos to PC", true, () -> reviewCameraPhotos(draft)), 10, 52);
        add(page, action("Export model", !canSend, this::chooseFormat), 8, 48);
    }

    private void reviewCameraPhotos(PhotoDraft draft) {
        Intent intent = new Intent(this, CompanionActivity.class);
        if (draft != null) intent.putExtra(CompanionActivity.EXTRA_CAMERA_DRAFT, draft.id());
        if (reviewMesh != null) intent.putExtra(Intent.EXTRA_TITLE, reviewName);
        startActivity(intent);
    }

    private void scanOptions(ScanStore.Entry entry, TextView title) {
        RemoteStore.Completed pc = pcScan(entry.id());
        List<String> options = new ArrayList<>();
        options.add("Rename scan");
        if (pc != null && !ScanQuality.MAXIMUM.key.equals(pc.quality())) options.add("Reprocess at higher quality");
        options.add("Delete");
        new AlertDialog.Builder(this).setTitle("Scan options")
                .setItems(options.toArray(new String[0]), (dialog, index) -> {
                    switch (options.get(index)) {
                        case "Rename scan" -> renameScan(entry.id(), title);
                        case "Reprocess at higher quality" -> chooseReprocessQuality(pc);
                        case "Delete" -> confirmDelete();
                    }
                }).show();
    }

    private void renameScan(String id, TextView title) {
        android.widget.EditText input = new android.widget.EditText(this);
        input.setSingleLine(true);
        input.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(64)});
        input.setText(reviewName);
        input.selectAll();
        new AlertDialog.Builder(this).setTitle("Scan title").setView(input)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save", (dialog, button) -> {
                    String name = input.getText().toString().trim();
                    if (name.isEmpty()) {
                        toast("Enter a scan title.");
                        return;
                    }
                    remote.setScanTitle(id, name);
                    reviewName = name;
                    title.setText(name);
                }).show();
    }

    private void chooseReprocessQuality(RemoteStore.Completed scan) {
        if (reprocessing) return;
        ScanQuality original = ScanQuality.fromKey(scan.quality());
        ScanQuality[] choices = original == ScanQuality.BALANCED
                ? new ScanQuality[]{ScanQuality.HIGH, ScanQuality.MAXIMUM}
                : new ScanQuality[]{ScanQuality.MAXIMUM};
        String[] labels = java.util.Arrays.stream(choices).map(quality -> quality.label).toArray(String[]::new);
        new AlertDialog.Builder(this).setTitle("Reprocess a copy")
                .setItems(labels, (dialog, index) -> reprocessScan(scan, choices[index])).show();
    }

    private void reprocessScan(RemoteStore.Completed scan, ScanQuality quality) {
        var network = PcRouting.network(this, remote.wifiOnly(), null);
        if (network == null) {
            toast(remote.wifiOnly() ? "Connect to Wi-Fi to reprocess this scan." : "Connect to a network to reprocess.");
            return;
        }
        reprocessing = true;
        String title = remote.scanTitle(scan.localId(), scan.title());
        pcLookup.execute(() -> {
            try {
                if (!PcClient.status(scan.pc(), network).extreme()) {
                    throw new IOException("Update Companion on " + scan.pc().name() + " to reprocess this scan.");
                }
                PcClient.Result result = PcClient.reprocess(scan.pc(), network, scan.job(), quality, title);
                ui.post(() -> {
                    reprocessing = false;
                    if (!isDestroyed()) toast(result.state().equals("done") ? "This quality is already in Your scans."
                            : quality.label + " copy queued on " + scan.pc().name() + ".");
                });
            } catch (IOException error) {
                ui.post(() -> {
                    reprocessing = false;
                    if (!isDestroyed()) message("Couldn’t reprocess the scan", error.getMessage());
                });
            }
        });
    }

    private void confirmDelete() {
        ScanStore.Entry selected = reviewEntry;
        if (selected == null) return;
        new AlertDialog.Builder(this).setTitle("Delete this scan?")
                .setMessage(selected.pcScan() ? "This removes the copy on your phone. You can download it again from the PC."
                        : "This removes the scan from your library.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Delete", (dialog, button) -> {
                    if (store.delete(selected.id())) showHome();
                    else toast("Couldn’t delete the scan.");
                }).show();
    }

    private void chooseFormat() {
        if (pendingExport != null) return;
        String[] names = {"GLB · 3D apps and web viewers", "PLY · point-cloud and mesh tools"};
        new AlertDialog.Builder(this).setTitle("Export format")
                .setItems(names, (dialog, index) -> {
                    MeshExport.Format format = MeshExport.Format.values()[index];
                    pendingExport = format;
                    Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType(format.mime);
                    intent.putExtra(Intent.EXTRA_TITLE,
                            reviewName.toLowerCase(Locale.ROOT).replace(' ', '-') + "." + format.extension);
                    try {
                        startActivityForResult(intent, SAVE_DOCUMENT);
                    } catch (android.content.ActivityNotFoundException error) {
                        pendingExport = null;
                        toast("A document picker is required to export.");
                    }
                }).setNegativeButton("Cancel", null).show();
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == PC_PHOTO_CAPTURE) {
            if (result == RESULT_OK && data != null) {
                PhotoDraft draft = PhotoDraft.find(this, data.getStringExtra(CompanionActivity.EXTRA_CAMERA_DRAFT));
                if (draft != null) reviewCameraPhotos(draft);
            }
            return;
        }
        if (request == AppUpdates.ALLOW_INSTALL) {
            appUpdates.installerSettingsReturned();
            return;
        }
        if (request != SAVE_DOCUMENT) return;
        MeshExport.Format format = pendingExport;
        pendingExport = null;
        if (result != RESULT_OK || data == null || data.getData() == null || format == null) return;
        MeshData mesh = reviewMesh;
        ScanStore.Entry current = reviewEntry;
        String restoredId = current != null ? current.id() : openingEntryId;
        Uri target = data.getData();
        if (mesh == null && restoredId == null) {
            toast("Open the scan and try exporting again.");
            return;
        }
        work.execute(() -> {
            try (OutputStream stream = getContentResolver().openOutputStream(target, "wt")) {
                if (stream == null) throw new IOException("The file could not be opened");
                ScanStore.Entry entry = current == null && restoredId != null ? store.entry(restoredId) : current;
                MeshExport.write(stream, mesh == null ? store.load(restoredId) : mesh, format,
                        entry == null || !entry.pcScan());
            } catch (IOException | SecurityException error) {
                Log.w("Contour", "Export failed", error);
                runOnUiThread(() -> toast("Couldn’t write the export."));
                return;
            }
            runOnUiThread(() -> toast(format.extension.toUpperCase(Locale.ROOT) + " saved."));
        });
    }

    private void startSurface() {
        if (foreground && surface != null && !surfaceActive) {
            surface.onResume();
            surfaceActive = true;
        }
    }

    private void pauseSurface() {
        if (surface != null && surfaceActive) {
            surface.onPause();
            surfaceActive = false;
        }
    }

    private void releaseScene() {
        pauseSurface();
        if (capture != null) capture.closePhotos(discardCapturePhotos);
        discardCapturePhotos = false;
        if (surface != null) {
            root.removeView(surface);
            surface = null;
        }
        capture = null;
        if (arSession != null) {
            if (arActive) arSession.pause();
            arSession.close();
            arSession = null;
            arActive = false;
        }
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private LinearLayout row() {
        LinearLayout layout = new LinearLayout(this);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    private void add(LinearLayout parent, View child, int top, int height) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, height < 0 ? height : dp(height));
        params.topMargin = dp(top);
        parent.addView(child, params);
    }

    private TextView label(String text, float size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setIncludeFontPadding(false);
        if (bold) view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    private TextView action(String text, boolean primary, Runnable run) {
        TextView button = label(text, primary ? 16 : 14, primary ? INK : TEXT, true);
        button.setGravity(Gravity.CENTER);
        button.setBackground(ripple(primary ? ACCENT : PANEL, 12, primary ? 0 : BORDER));
        makeButton(button, run);
        return button;
    }

    private void makeButton(View view, Runnable run) {
        view.setFocusable(true);
        view.setOnClickListener(ignored -> run.run());
        view.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host,
                    android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName("android.widget.Button");
            }
        });
    }

    private void setEnabled(View button, boolean enabled) {
        button.setEnabled(enabled);
        button.setAlpha(enabled ? 1f : .49f);
    }

    private GradientDrawable shape(int color, int radius, int stroke) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radius));
        if (stroke != 0) drawable.setStroke(dp(1), stroke);
        return drawable;
    }

    private RippleDrawable ripple(int color, int radius, int stroke) {
        return new RippleDrawable(ColorStateList.valueOf(0x32ffffff), shape(color, radius, stroke), null);
    }

    private void message(String title, String description) {
        if (isFinishing() || isDestroyed()) return;
        new AlertDialog.Builder(this).setTitle(title).setMessage(description).setPositiveButton("OK", null).show();
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private final class Reticle extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int touchSlop;
        private boolean tracking;
        private boolean selectionLocked;
        private CaptureView.Marker marker;
        private float touchX;
        private float touchY;
        private SubjectTracker.ScreenPoint tap;

        Reticle() {
            super(MainActivity.this);
            touchSlop = ViewConfiguration.get(MainActivity.this).getScaledTouchSlop();
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            paint.setColor(0xc7dcffce);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(1.5f));
        }

        void setTracking(boolean enabled) {
            tracking = enabled;
            marker = null;
            setClickable(enabled);
            setFocusable(enabled);
            setContentDescription(enabled ? getString(R.string.choose_scan_subject) : null);
            setImportantForAccessibility(enabled ? IMPORTANT_FOR_ACCESSIBILITY_YES : IMPORTANT_FOR_ACCESSIBILITY_NO);
            invalidate();
        }

        void setMarker(CaptureView.Marker update) {
            if (!tracking) return;
            marker = update;
            invalidate();
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            if (!tracking || processing || selectionLocked) return false;
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> {
                    touchX = event.getX();
                    touchY = event.getY();
                    return true;
                }
                case MotionEvent.ACTION_UP -> {
                    float x = event.getX();
                    float y = event.getY();
                    if (getWidth() > 0 && getHeight() > 0 && x >= 0 && x < getWidth()
                            && y >= 0 && y < getHeight()
                            && Math.hypot(x - touchX, y - touchY) < touchSlop) {
                        tap = new SubjectTracker.ScreenPoint(x / getWidth(), y / getHeight());
                        performClick();
                    }
                    return true;
                }
                default -> { return true; }
            }
        }

        @Override public boolean performClick() {
            super.performClick();
            if (!tracking || processing || selectionLocked || capture == null) return false;
            SubjectTracker.ScreenPoint point = tap == null ? new SubjectTracker.ScreenPoint(.5f, .5f) : tap;
            tap = null;
            setMarker(new CaptureView.Marker(point, null));
            capture.selectSubject(point.x(), point.y());
            return true;
        }

        @Override protected void onDraw(Canvas canvas) {
            if (tracking && marker == null) return;
            float cx = tracking ? marker.point().x() * getWidth() : getWidth() / 2f;
            float cy = tracking ? marker.point().y() * getHeight() : getHeight() / 2f;
            paint.setColor(!tracking || marker.quality() == FocusQuality.Result.SHARP ? 0xc7dcffce : 0xf2ffd18a);
            float edge = dp(31);
            float tick = dp(11);
            for (int x = -1; x <= 1; x += 2) {
                for (int y = -1; y <= 1; y += 2) {
                    float px = cx + x * edge;
                    float py = cy + y * edge;
                    canvas.drawLine(px, py, px - x * tick, py, paint);
                    canvas.drawLine(px, py, px, py - y * tick, paint);
                }
            }
            canvas.drawCircle(cx, cy, dp(2), paint);
        }
    }
}
