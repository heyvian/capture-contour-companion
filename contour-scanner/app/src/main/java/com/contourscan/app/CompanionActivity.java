package com.contourscan.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Network;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.journeyapps.barcodescanner.ScanIntentResult;
import com.journeyapps.barcodescanner.ScanOptions;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class CompanionActivity extends Activity {
    static final String EXTRA_CAMERA_DRAFT = "camera-draft";
    private static final int BACKGROUND = 0xff101513;
    private static final int PANEL = 0xff1b2520;
    private static final int BORDER = 0xff35463d;
    private static final int TEXT = 0xffedf6ef;
    private static final int MUTED = 0xffb3c4b7;
    private static final int ACCENT = 0xffc7f990;
    private static final int PICK_PHOTOS = 112;
    private static final int SCAN_PAIRING_CODE = 114;
    private static final int PC_PHOTO_CAPTURE = 115;
    private static final int SAVE_MODEL = 113;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService work = Executors.newSingleThreadExecutor();
    private final ArrayList<Uri> photos = new ArrayList<>();
    private PhotoDraft draft;
    private int draftCount;
    private final Map<String, PcClient.Status> status = new LinkedHashMap<>();
    private final Map<PcClient.Pc, List<PcClient.Result>> recent = new LinkedHashMap<>();
    private RemoteStore store;
    private LinearLayout pcCards;
    private LinearLayout transferCards;
    private LinearLayout resultCards;
    private TextView recommendation;
    private TextView photoCount;
    private Switch wifi;
    private Switch split;
    private Spinner picker;
    private Spinner qualityPicker;
    private EditText scanTitle;
    private Button submit;
    private List<PcClient.Pc> pcs = Collections.emptyList();
    private String selected = "";
    private String savePC;
    private String saveID;
    private boolean online;
    private boolean running;
    private boolean refreshing;
    private boolean staging;
    private boolean resumeUploads;
    private Network previousWifi;
    private Network previousNetwork;
    private final Runnable polling = new Runnable() {
        @Override public void run() {
            if (!running) return;
            refresh();
            ui.postDelayed(this, 6500);
        }
    };

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        store = new RemoteStore(this);
        if (saved != null) {
            ArrayList<Uri> restored = saved.getParcelableArrayList("photos");
            if (restored != null) photos.addAll(restored);
            selected = saved.getString("selected", "");
            savePC = saved.getString("savePC");
            saveID = saved.getString("saveID");
        }
        String draftId = saved == null ? getIntent().getStringExtra(EXTRA_CAMERA_DRAFT)
                : saved.getString(EXTRA_CAMERA_DRAFT);
        draft = PhotoDraft.find(this, draftId);
        if (draft != null) draftCount = draft.photos().size();
        ScrollView scroller = new ScrollView(this);
        scroller.setBackgroundColor(BACKGROUND);
        scroller.setFillViewport(true);
        LinearLayout page = column();
        page.setPadding(dp(20), dp(14), dp(20), dp(24));
        scroller.addView(page, new ScrollView.LayoutParams(-1, -2));
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            scroller.setOnApplyWindowInsetsListener((view, insets) -> {
                var edge = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(edge.left, edge.top, edge.right, edge.bottom);
                return insets;
            });
        }
        setContentView(scroller);

        LinearLayout header = row();
        header.addView(button("Back", false, this::finish));
        TextView title = text("PC processing", 26, TEXT, true);
        title.setPadding(dp(12), 0, 0, 0);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        page.addView(header);

        add(page, text("Paired PCs", 19, TEXT, true), 15);
        pcCards = column();
        page.addView(pcCards);
        add(page, button("Pair a PC", false, this::pairDialog), 8);
        add(page, text("New photo scan", 19, TEXT, true), 20);

        LinearLayout form = card();
        add(form, text("Photograph a still subject from different angles with plenty of overlap.", 14, MUTED, false), 0);
        LinearLayout buttons = row();
        buttons.addView(button("Auto-capture photos", false, this::openCamera), new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout.LayoutParams pickSize = new LinearLayout.LayoutParams(0, -2, 1);
        pickSize.leftMargin = dp(8);
        buttons.addView(button("Choose JPEGs", false, this::pickPhotos), pickSize);
        add(form, buttons, 8);
        add(form, button("Saved camera scans", false, this::chooseCameraDraft), 4);
        photoCount = text("", 13, MUTED, false);
        add(form, photoCount, 5);
        scanTitle = new EditText(this);
        scanTitle.setHint("Scan title (optional)");
        scanTitle.setSingleLine(true);
        scanTitle.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(64)});
        scanTitle.setText(saved == null ? getIntent().getStringExtra(Intent.EXTRA_TITLE) : saved.getString("scanTitle"));
        add(form, scanTitle, 5);
        add(form, text("Processing PC", 14, TEXT, true), 10);
        picker = new Spinner(this);
        form.addView(picker, new LinearLayout.LayoutParams(-1, dp(48)));
        picker.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                selected = pos <= 0 || pos > pcs.size() ? "" : pcs.get(pos - 1).id();
                updateForm();
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
        add(form, text("Quality", 14, TEXT, true), 5);
        qualityPicker = new Spinner(this);
        List<String> qualities = new ArrayList<>();
        for (ScanQuality quality : ScanQuality.values()) qualities.add(quality.label);
        qualityPicker.setAdapter(adapter(qualities));
        qualityPicker.setSelection(saved != null ? saved.getInt("quality", 0) : draft == null ? 0 : 1);
        form.addView(qualityPicker, new LinearLayout.LayoutParams(-1, dp(48)));
        qualityPicker.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) { updateForm(); }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
        recommendation = text("", 13, MUTED, false);
        add(form, recommendation, 4);
        split = new Switch(this);
        split.setText("Split depth work across both PCs");
        split.setMinHeight(dp(48));
        form.addView(split);
        wifi = new Switch(this);
        wifi.setText("Wait for Wi-Fi");
        wifi.setMinHeight(dp(48));
        wifi.setChecked(store.wifiOnly());
        wifi.setOnCheckedChangeListener((view, checked) -> {
            store.wifiOnly(checked);
            refresh();
        });
        form.addView(wifi);
        submit = button("Queue photo scan", true, this::submit);
        add(form, submit, 8);
        add(page, form, 10);

        add(page, text("Transfers", 19, TEXT, true), 20);
        transferCards = column();
        page.addView(transferCards);
        add(page, text("PC jobs", 19, TEXT, true), 20);
        resultCards = column();
        page.addView(resultCards);
        populatePCs();
        render();
        if (draft != null) scroller.post(() -> scroller.smoothScrollTo(0, form.getTop() - dp(16)));
    }

    @Override protected void onResume() {
        super.onResume();
        running = true;
        resumeUploads = true;
        polling.run();
    }

    @Override protected void onPause() {
        running = false;
        ui.removeCallbacks(polling);
        super.onPause();
    }

    @Override protected void onDestroy() {
        work.shutdown();
        super.onDestroy();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putParcelableArrayList("photos", photos);
        out.putString("selected", selected);
        out.putString("savePC", savePC);
        out.putString("saveID", saveID);
        out.putInt("quality", qualityPicker.getSelectedItemPosition());
        out.putString("scanTitle", scanTitle.getText().toString());
        if (draft != null) out.putString(EXTRA_CAMERA_DRAFT, draft.id());
    }

    private void populatePCs() {
        List<PcClient.Pc> paired = store.pcs();
        if (paired.equals(pcs) && picker.getAdapter() != null) return;
        pcs = paired;
        List<String> choices = new ArrayList<>();
        choices.add("Suggested PC");
        int position = 0;
        for (int i = 0; i < pcs.size(); i++) {
            choices.add(pcs.get(i).name());
            if (pcs.get(i).id().equals(selected)) position = i + 1;
        }
        picker.setAdapter(adapter(choices));
        picker.setSelection(position);
        if (position == 0) selected = "";
    }

    private void refresh() {
        if (refreshing || isDestroyed()) return;
        refreshing = true;
        populatePCs();
        List<PcClient.Pc> current = pcs;
        boolean wifiOnly = store.wifiOnly();
        boolean resume = resumeUploads;
        resumeUploads = false;
        work.execute(() -> {
            Network wifiRoute = PcRouting.network(this, true, null);
            Network anyRoute = PcRouting.network(this, false, null);
            resumeTransfers(resume, wifiRoute, anyRoute);
            Network network = wifiOnly ? wifiRoute : anyRoute;
            Map<String, PcClient.Status> seen = network == null ? Collections.emptyMap() : PcRouting.scan(current, network);
            Map<PcClient.Pc, List<PcClient.Result>> jobs = new LinkedHashMap<>();
            if (network != null) for (PcClient.Pc pc : current) {
                if (!seen.containsKey(pc.id())) continue;
                try {
                    var results = PcClient.jobs(pc, network);
                    jobs.put(pc, results);
                    store.rememberCompleted(pc, results);
                } catch (IOException ignored) {
                }
            }
            ui.post(() -> {
                refreshing = false;
                if (isDestroyed()) return;
                online = network != null;
                status.clear();
                status.putAll(seen);
                recent.clear();
                recent.putAll(jobs);
                render();
            });
        });
    }

    private void resumeTransfers(boolean resume, Network wifiRoute, Network anyRoute) {
        boolean wifiAvailable = wifiRoute != null && (resume || !Objects.equals(wifiRoute, previousWifi));
        boolean networkAvailable = anyRoute != null && (resume || !Objects.equals(anyRoute, previousNetwork));
        previousWifi = wifiRoute;
        previousNetwork = anyRoute;
        if (!resume && !wifiAvailable && !networkAvailable) return;
        for (RemoteStore.Transfer transfer : store.transfers()) {
            if (!transfer.pending()) continue;
            if (resume) PcUploadService.schedule(this, transfer);
            if (transfer.wifi() ? wifiAvailable : networkAvailable) sendNow(transfer);
        }
    }

    private void render() {
        pcCards.removeAllViews();
        if (pcs.isEmpty()) add(pcCards, text("Pair each PC once using its Windows Companion code.", 14, MUTED, false), 7);
        for (var pc : pcs) {
            LinearLayout card = card();
            LinearLayout line = row();
            line.addView(text(pc.name(), 16, TEXT, true), new LinearLayout.LayoutParams(0, -2, 1));
            line.addView(button("Forget", false, () -> forget(pc)));
            card.addView(line);
            var info = status.get(pc.id());
            if (info == null) {
                add(card, text(online ? "Offline or unreachable" : "Waiting for a network", 13, MUTED, false), 3);
            } else {
                String state = info.driverUpdating() ? "Paused for NVIDIA driver update"
                        : !info.ready() ? "COLMAP setup required"
                        : info.busy() ? "Processing" : "Ready";
                add(card, text(state + " · " + info.queued() + " queued", 13, ACCENT, false), 3);
                String details = info.gpu().isEmpty() ? "GPU not reported" : info.gpu() + " · " + info.vram() + " MiB VRAM";
                add(card, text(details + " · " + info.cores() + " CPU threads", 13, MUTED, false), 3);
            }
            add(pcCards, card, 7);
        }

        transferCards.removeAllViews();
        List<RemoteStore.Transfer> transfers = store.transfers();
        if (transfers.isEmpty()) add(transferCards, text("Queued uploads will appear here.", 14, MUTED, false), 7);
        Network wifiRoute = PcRouting.network(this, true, null);
        for (int i = 0; i < Math.min(10, transfers.size()); i++) {
            var transfer = transfers.get(i);
            LinearLayout card = card();
            add(card, text(transfer.title().isEmpty() ? transfer.photos() + " photos" : transfer.title(), 15, TEXT, true), 0);
            String note = transfer.detail();
            boolean sending = PcUploadService.isSending(transfer);
            if (transfer.pending()) {
                if (sending && !transfer.state().equals("sending")) note = "Checking connection to the PC…";
                else if (!sending && transfer.wifi() && wifiRoute == null) note = "Waiting for a Wi-Fi route to your PC";
                else if (!sending && (note.isEmpty() || transfer.state().equals("sending"))) note = "Ready to retry";
            }
            add(card, text(note, 13, MUTED, false), 4);
            if (transfer.pending() && !sending && (!transfer.wifi() || wifiRoute != null)) {
                add(card, button("Retry now", false, () -> retry(transfer)), 4);
            }
            if (!transfer.state().equals("sent")) {
                add(card, button("Remove upload", false, () -> remove(transfer)), 3);
            }
            add(transferCards, card, 7);
        }

        resultCards.removeAllViews();
        boolean shown = false;
        for (var owner : recent.entrySet()) {
            for (var result : owner.getValue().subList(0, Math.min(8, owner.getValue().size()))) {
                shown = true;
                LinearLayout card = card();
                String info = owner.getKey().name() + " · " + result.photos() + " photos";
                var scan = new RemoteStore.Completed(owner.getKey(), result.id(), result.photos(), result.created(),
                        result.title(), result.quality());
                String title = store.scanTitle(scan.localId(), result.title());
                add(card, text(title.isEmpty() ? info : title, 15, TEXT, true), 0);
                if (!title.isEmpty()) add(card, text(info, 13, MUTED, false), 3);
                ScanQuality quality = ScanQuality.fromKey(result.quality());
                String state = switch (result.state()) {
                    case "done" -> "Ready";
                    case "processing" -> "Processing";
                    case "failed" -> "Failed";
                    default -> "Queued";
                };
                add(card, text(state + (quality == null ? "" : " · " + quality.label)
                        + (result.kind().isEmpty() ? "" : " · " + result.kind()), 13, ACCENT, false), 3);
                if (!result.message().isEmpty()) add(card, text(result.message(), 13, MUTED, false), 3);
                if (result.state().equals("done")) {
                    add(card, button("Save PLY", false, () -> chooseDestination(owner.getKey(), result)), 5);
                }
                add(resultCards, card, 7);
            }
        }
        if (!shown) add(resultCards, text("Jobs appear when a paired PC receives photos.", 14, MUTED, false), 7);
        updateForm();
    }

    private void updateForm() {
        if (recommendation == null || split == null || submit == null) return;
        int count = selectionCount();
        photoCount.setText(count == 0 ? "Choose or capture at least 12 photos."
                : count + (draft == null ? " photos selected" : " captured photos")
                + (count < PcClient.MIN_PHOTOS ? " · Need at least 12" : ""));
        var best = selected.isEmpty() ? PcRouting.best(status, quality(), false) : status.get(selected);
        var splitBest = selected.isEmpty() ? PcRouting.best(status, quality(), true) : best;
        boolean maximum = ScanQuality.MAXIMUM.key.equals(quality());
        boolean incompatible = best != null && !best.supports(quality());
        boolean worthwhile = !maximum && PcRouting.splitRecommended(count, splitBest, status);
        String hint = pcs.isEmpty() ? "Pair a PC to send these photos."
                : best == null ? "Contour can wait for an available PC."
                : selected.isEmpty() ? "Suggested PC · " + best.name() : "Selected PC · " + best.name();
        if (incompatible) hint = "Update " + best.name() + " to use Maximum detail.";
        if (maximum) hint += "\nMaximum detail uses one updated PC and takes longer.";
        else if (worthwhile) hint += "\nSplit suggested · " + splitBest.name() + " and "
                + status.get(splitBest.partner()).name() + " are ready.";
        else hint += "\nSplit becomes available for larger scans when both linked PCs are idle.";
        recommendation.setText(hint);
        split.setEnabled(worthwhile);
        if (!worthwhile) split.setChecked(false);
        submit.setEnabled(!staging && !incompatible && !pcs.isEmpty()
                && count >= PcClient.MIN_PHOTOS && count <= PcClient.MAX_PHOTOS);
        submit.setAlpha(submit.isEnabled() ? 1f : .52f);
    }

    private int selectionCount() {
        return draft == null ? photos.size() : draftCount;
    }

    private String quality() {
        int index = qualityPicker == null ? 0 : Math.max(0, qualityPicker.getSelectedItemPosition());
        return ScanQuality.values()[index].key;
    }

    private void pairDialog() {
        EditText code = new EditText(this);
        code.setHint("Paste a Contour pairing code");
        code.setSingleLine(true);
        code.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        LinearLayout box = column();
        box.setPadding(dp(20), 0, dp(20), 0);
        box.addView(code);
        new AlertDialog.Builder(this).setTitle("Pair a Windows PC")
                .setMessage("On that PC, open Contour Companion and choose Pair Android.")
                .setView(box).setNegativeButton("Cancel", null)
                .setNeutralButton("Scan QR code", (dialog, button) -> scanPairingCode())
                .setPositiveButton("Pair", (dialog, button) -> pair(code.getText().toString())).show();
    }

    private void scanPairingCode() {
        ScanOptions options = new ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                .setPrompt("Point the camera at Companion’s QR code.")
                .setOrientationLocked(false).setBeepEnabled(false);
        try {
            startActivityForResult(options.createScanIntent(this), SCAN_PAIRING_CODE);
        } catch (ActivityNotFoundException | SecurityException error) {
            message("QR scanner unavailable", "Allow camera access or use Copy code in Companion.");
        }
    }

    private void pair(String value) {
        if (!PcClient.isPairingCode(value)) {
            message("Pairing code required", "Scan or paste a code from Pair Android in Companion.");
            return;
        }
        toast("Connecting to Companion…");
        work.execute(() -> {
            try {
                var pc = PcClient.pair(value, Build.MODEL, PcRouting.network(this, false, null));
                store.pair(pc);
                ui.post(() -> {
                    if (isDestroyed()) return;
                    populatePCs();
                    render();
                    refresh();
                    toast("Paired with " + pc.name());
                });
            } catch (IOException error) {
                String detail = pairingError(error);
                ui.post(() -> message("Pairing failed", detail));
            }
        });
    }

    private void forget(PcClient.Pc pc) {
        new AlertDialog.Builder(this).setTitle("Forget " + pc.name() + "?")
                .setMessage("You can also revoke this phone from the Windows dashboard.")
                .setNegativeButton("Cancel", null).setPositiveButton("Forget", (dialog, button) -> {
                    store.forget(pc.id());
                    status.remove(pc.id());
                    recent.remove(pc);
                    populatePCs();
                    render();
                }).show();
    }

    private void remove(RemoteStore.Transfer transfer) {
        new AlertDialog.Builder(this).setTitle("Remove this queued upload?")
                .setMessage("This removes the copy staged by Contour on this phone.")
                .setNegativeButton("Cancel", null).setPositiveButton("Remove", (dialog, button) -> {
                    PcUploadService.cancel(this, transfer);
                    store.remove(transfer);
                    render();
                }).show();
    }

    private void openCamera() {
        if (!staging) startActivityForResult(new Intent(this, PcPhotoCaptureActivity.class), PC_PHOTO_CAPTURE);
    }

    private void chooseCameraDraft() {
        if (staging) return;
        List<PhotoDraft> drafts = PhotoDraft.list(this);
        if (drafts.isEmpty()) {
            message("No saved camera scans", "Use Auto-capture photos to save a set here.");
            return;
        }
        String[] names = new String[drafts.size()];
        DateFormat date = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT);
        for (int i = 0; i < names.length; i++) {
            PhotoDraft item = drafts.get(i);
            names[i] = item.photos().size() + " photos · " + date.format(new Date(item.updated()));
        }
        new AlertDialog.Builder(this).setTitle("Saved camera scans").setItems(names, (ignored, index) -> {
            PhotoDraft item = drafts.get(index);
            new AlertDialog.Builder(this).setTitle(names[index])
                    .setPositiveButton("Use for this scan", (dialog, button) -> selectCameraDraft(item))
                    .setNeutralButton("Delete photos", (dialog, button) -> confirmDeleteDraft(item))
                    .setNegativeButton("Cancel", null).show();
        }).setNegativeButton("Cancel", null).show();
    }

    private void selectCameraDraft(PhotoDraft item) {
        draft = item;
        draftCount = item.photos().size();
        photos.clear();
        qualityPicker.setSelection(ScanQuality.HIGH.ordinal());
        updateForm();
    }

    private void confirmDeleteDraft(PhotoDraft item) {
        new AlertDialog.Builder(this).setTitle("Delete these camera photos?")
                .setPositiveButton("Delete", (dialog, button) -> {
                    item.discard();
                    if (draft != null && draft.id().equals(item.id())) {
                        draft = null;
                        draftCount = 0;
                    }
                    updateForm();
                }).setNegativeButton("Cancel", null).show();
    }

    private void pickPhotos() {
        Intent choose = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        choose.setType("image/jpeg");
        choose.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        choose.addCategory(Intent.CATEGORY_OPENABLE);
        startActivityForResult(choose, PICK_PHOTOS);
    }

    private void submit() {
        if (staging || selectionCount() < PcClient.MIN_PHOTOS || selectionCount() > PcClient.MAX_PHOTOS) return;
        staging = true;
        updateForm();
        String target = selected;
        String quality = quality();
        String title = scanTitle.getText().toString().trim();
        boolean useSplit = split.isChecked();
        boolean wifiOnly = wifi.isChecked();
        List<Uri> chosen = new ArrayList<>(photos);
        PhotoDraft captured = draft;
        work.execute(() -> {
            try {
                RemoteStore.Transfer transfer = captured == null ? store.stage(chosen, target, quality, useSplit, wifiOnly, title)
                        : store.stageCaptured(captured, target, quality, useSplit, wifiOnly, title);
                boolean scheduled = PcUploadService.schedule(this, transfer);
                if (PcRouting.network(this, wifiOnly, null) != null) sendNow(transfer);
                ui.post(() -> {
                    staging = false;
                    if (isDestroyed()) return;
                    photos.clear();
                    if (title.equals(scanTitle.getText().toString().trim())) scanTitle.setText("");
                    draft = null;
                    draftCount = 0;
                    render();
                    toast(scheduled ? "Photo scan queued." : "Photos saved. You can retry from Transfers.");
                });
            } catch (IOException | SecurityException error) {
                ui.post(() -> {
                    staging = false;
                    if (isDestroyed()) return;
                    updateForm();
                    message("Could not prepare the photos", error.getMessage());
                });
            }
        });
    }

    private void retry(RemoteStore.Transfer transfer) {
        PcUploadService.schedule(this, transfer);
        sendNow(transfer);
        render();
    }

    private void sendNow(RemoteStore.Transfer transfer) {
        PcUploadService.sendNow(this, transfer, () -> ui.post(() -> {
            if (!isDestroyed()) render();
        }));
    }

    private void chooseDestination(PcClient.Pc pc, PcClient.Result result) {
        if (saveID != null) return;
        if (store.wifiOnly() && PcRouting.network(this, true, null) == null) {
            toast("Connect to Wi-Fi to download the model.");
            return;
        }
        savePC = pc.id();
        saveID = result.id();
        Intent save = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        save.setType("application/octet-stream");
        save.addCategory(Intent.CATEGORY_OPENABLE);
        save.putExtra(Intent.EXTRA_TITLE, "contour-" + result.id().substring(0, 6) + ".ply");
        startActivityForResult(save, SAVE_MODEL);
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == PC_PHOTO_CAPTURE) {
            if (result == RESULT_OK && data != null) {
                PhotoDraft captured = PhotoDraft.find(this, data.getStringExtra(EXTRA_CAMERA_DRAFT));
                if (captured != null) selectCameraDraft(captured);
            }
            return;
        }
        if (request == SCAN_PAIRING_CODE) {
            String code = ScanIntentResult.parseActivityResult(result, data).getContents();
            if (code != null) pair(code);
            else if (checkSelfPermission(android.Manifest.permission.CAMERA)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                message("Camera access required", "Allow camera access in Android Settings or paste the pairing code.");
            }
            return;
        }
        if (request == PICK_PHOTOS && result == RESULT_OK && data != null) {
            draft = null;
            draftCount = 0;
            photos.clear();
            ClipData picked = data.getClipData();
            if (picked != null) {
                for (int i = 0; i < picked.getItemCount(); i++) photos.add(picked.getItemAt(i).getUri());
            } else if (data.getData() != null) photos.add(data.getData());
            for (Uri photo : photos) {
                try {
                    getContentResolver().takePersistableUriPermission(photo, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (SecurityException ignored) {
                }
            }
            updateForm();
        }
        if (request == SAVE_MODEL) {
            String pcId = savePC;
            String id = saveID;
            savePC = null;
            saveID = null;
            if (result != RESULT_OK || data == null || data.getData() == null || id == null) return;
            for (var pc : store.pcs()) {
                if (pc.id().equals(pcId)) {
                    download(pc, id, data.getData());
                    break;
                }
            }
        }
    }

    private void download(PcClient.Pc pc, String id, Uri target) {
        boolean wifiOnly = store.wifiOnly();
        work.execute(() -> {
            File temporary = null;
            try {
                Network network = PcRouting.network(this, wifiOnly, null);
                if (network == null && wifiOnly) throw new IOException("Connect to Wi-Fi and try again.");
                temporary = File.createTempFile("contour-", ".ply", getCacheDir());
                try (OutputStream out = new FileOutputStream(temporary)) {
                    PcClient.download(pc, network, id, out);
                }
                try (OutputStream out = getContentResolver().openOutputStream(target, "wt")) {
                    if (out == null) throw new IOException("The selected file could not be opened.");
                    Files.copy(temporary.toPath(), out);
                }
                ui.post(() -> toast("PLY saved."));
            } catch (IOException | SecurityException error) {
                ui.post(() -> message("Could not save the model", wifiError(error)));
            } finally {
                if (temporary != null) temporary.delete();
            }
        });
    }

    private String wifiError(Exception error) {
        if (error instanceof PcClient.ResponseError) return error.getMessage();
        if (error.getCause() == null && error.getMessage() != null) return error.getMessage();
        return "Check that the PC is open and reachable on your network, then try again.";
    }

    private String pairingError(IOException error) {
        if (error instanceof java.net.UnknownHostException) {
            return "Android could not find the PC address. Check that Tailscale is connected on both devices if you used its address.";
        }
        if (error instanceof java.net.ConnectException || error instanceof java.net.SocketTimeoutException
                || error instanceof java.net.NoRouteToHostException) {
            return "Android could not reach Companion. Keep it open and check that Windows allows incoming TCP port 47653 on the network you are using.";
        }
        if (error instanceof javax.net.ssl.SSLException) {
            return "Android could not verify the PC's certificate. Generate a fresh code in Companion.";
        }
        return error.getMessage() == null ? wifiError(error) : error.getMessage();
    }

    private void toast(String message) { Toast.makeText(this, message, Toast.LENGTH_SHORT).show(); }

    private void message(String title, String message) {
        if (!isFinishing() && !isDestroyed()) new AlertDialog.Builder(this)
                .setTitle(title).setMessage(message).setPositiveButton("OK", null).show();
    }

    private ArrayAdapter<String> adapter(List<String> names) {
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, names);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        return adapter;
    }

    private LinearLayout column() {
        LinearLayout view = new LinearLayout(this);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    private LinearLayout row() {
        LinearLayout view = new LinearLayout(this);
        view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }

    private LinearLayout card() {
        LinearLayout view = column();
        view.setPadding(dp(14), dp(10), dp(14), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(PANEL);
        bg.setCornerRadius(dp(12));
        bg.setStroke(dp(1), BORDER);
        view.setBackground(bg);
        return view;
    }

    private TextView text(String value, int size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    private Button button(String text, boolean primary, Runnable run) {
        Button button = new Button(this);
        button.setText(text);
        button.setAllCaps(false);
        button.setMinHeight(dp(46));
        button.setTextColor(primary ? Color.rgb(22, 36, 15) : TEXT);
        button.setBackgroundTintList(android.content.res.ColorStateList.valueOf(primary ? ACCENT : BORDER));
        button.setOnClickListener(view -> run.run());
        return button;
    }

    private void add(LinearLayout parent, View view, int margin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(margin);
        parent.addView(view, params);
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
