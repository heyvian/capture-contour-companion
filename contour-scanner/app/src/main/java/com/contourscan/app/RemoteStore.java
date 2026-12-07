package com.contourscan.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.util.AtomicFile;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

final class RemoteStore {
    private static final Object LOCK = new Object();
    private final Context context;
    private final File directory;
    private final SharedPreferences prefs;

    record Completed(PcClient.Pc pc, String job, int photos, long created, String title, String quality) {
        String localId() {
            return UUID.nameUUIDFromBytes(("contour-pc/" + pc.id() + "/" + job)
                    .getBytes(StandardCharsets.UTF_8)).toString();
        }

        String name() {
            return title.isEmpty() ? pc.name() + " photo scan" : title;
        }
    }

    record Transfer(String id, int schedule, long created, int photos, String target, String quality,
                    boolean split, boolean wifi, String state, String detail, String title) {
        JSONObject json() throws JSONException {
            return new JSONObject().put("id", id).put("schedule", schedule).put("created", created)
                    .put("photos", photos).put("target", target).put("quality", quality).put("split", split)
                    .put("wifi", wifi).put("state", state).put("detail", detail).put("title", title);
        }

        static Transfer parse(JSONObject v) throws JSONException {
            return new Transfer(v.getString("id"), v.getInt("schedule"), v.getLong("created"),
                    v.getInt("photos"), v.getString("target"), v.getString("quality"), v.getBoolean("split"),
                    v.getBoolean("wifi"), v.getString("state"), v.getString("detail"), v.optString("title"));
        }

        Transfer update(String target, String state, String detail) {
            return new Transfer(id, schedule, created, photos, target, quality, split, wifi, state, detail, title);
        }

        boolean pending() {
            return !state.equals("sent") && !state.equals("error");
        }
    }

    RemoteStore(Context context) {
        this.context = context.getApplicationContext();
        directory = new File(context.getNoBackupFilesDir(), "pc-uploads");
        prefs = context.getSharedPreferences("companion", Context.MODE_PRIVATE);
    }

    String scanTitle(String id, String fallback) {
        return prefs.getString("title." + id, fallback);
    }

    void setScanTitle(String id, String title) {
        prefs.edit().putString("title." + id, title).apply();
    }

    List<PcClient.Pc> pcs() {
        synchronized (LOCK) {
            List<PcClient.Pc> pcs = new ArrayList<>();
            for (Map.Entry<String, ?> item : prefs.getAll().entrySet()) {
                if (!item.getKey().startsWith("pc.")) continue;
                try {
                    pcs.add(PcClient.Pc.parse(new JSONObject((String) item.getValue())));
                } catch (JSONException | ClassCastException ignored) {
                }
            }
            pcs.sort(Comparator.comparing(PcClient.Pc::name, String.CASE_INSENSITIVE_ORDER));
            return pcs;
        }
    }

    void pair(PcClient.Pc pc) throws IOException {
        synchronized (LOCK) {
            try {
                if (!prefs.edit().putString("pc." + pc.id(), pc.json().toString()).commit()) {
                    throw new IOException("Could not save the pairing on this phone.");
                }
            } catch (JSONException error) {
                throw new IOException(error);
            }
        }
    }

    void forget(String id) {
        synchronized (LOCK) {
            prefs.edit().remove("pc." + id).remove("results." + id).apply();
        }
    }

    void rememberCompleted(PcClient.Pc pc, List<PcClient.Result> results) {
        synchronized (LOCK) {
            JSONArray completed = new JSONArray();
            try {
                String paired = prefs.getString("pc." + pc.id(), null);
                if (paired == null || !pc.equals(PcClient.Pc.parse(new JSONObject(paired)))) return;
                for (PcClient.Result result : results) {
                    if (!result.state().equals("done")) continue;
                    completed.put(new JSONObject().put("job", result.id()).put("photos", result.photos())
                            .put("created", result.created()).put("title", result.title()).put("quality", result.quality()));
                }
                String key = "results." + pc.id();
                String value = completed.toString();
                if (!value.equals(prefs.getString(key, ""))) prefs.edit().putString(key, value).apply();
            } catch (JSONException ignored) {
            }
        }
    }

    List<Completed> completed() {
        synchronized (LOCK) {
            List<Completed> scans = new ArrayList<>();
            for (PcClient.Pc pc : pcs()) {
                try {
                    JSONArray items = new JSONArray(prefs.getString("results." + pc.id(), "[]"));
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject item = items.getJSONObject(i);
                        scans.add(new Completed(pc, item.getString("job"), item.getInt("photos"),
                                item.optLong("created"), item.optString("title"), item.optString("quality")));
                    }
                } catch (JSONException ignored) {
                }
            }
            scans.sort(Comparator.comparingLong(Completed::created).reversed());
            return scans;
        }
    }

    boolean wifiOnly() {
        return prefs.getBoolean("wifi-only", true);
    }

    void wifiOnly(boolean wifi) {
        prefs.edit().putBoolean("wifi-only", wifi).apply();
    }

    List<Transfer> transfers() {
        synchronized (LOCK) {
            File[] files = directory.listFiles((ignored, name) -> name.endsWith(".json"));
            List<Transfer> items = new ArrayList<>();
            if (files != null) for (File file : files) {
                try {
                    byte[] data = new AtomicFile(file).readFully();
                    items.add(Transfer.parse(new JSONObject(new String(data, StandardCharsets.UTF_8))));
                } catch (IOException | JSONException ignored) {
                }
            }
            items.sort(Comparator.comparingLong(Transfer::created).reversed());
            return items;
        }
    }

    Transfer transfer(String id) {
        if (id == null) return null;
        synchronized (LOCK) {
            try {
                byte[] data = new AtomicFile(new File(directory, id + ".json")).readFully();
                return Transfer.parse(new JSONObject(new String(data, StandardCharsets.UTF_8)));
            } catch (IOException | JSONException error) {
                return null;
            }
        }
    }

    Transfer stage(List<Uri> photos, String target, String quality, boolean split, boolean wifi, String title)
            throws IOException {
        return stagePhotos(photos.size(), index -> context.getContentResolver().openInputStream(photos.get(index)),
                target, quality, split, wifi, title);
    }

    Transfer stageCaptured(PhotoDraft draft, String target, String quality, boolean split, boolean wifi, String title)
            throws IOException {
        List<File> photos = draft.photos();
        return stagePhotos(photos.size(), index -> new FileInputStream(photos.get(index)),
                target, quality, split, wifi, title);
    }

    @FunctionalInterface
    private interface PhotoSource {
        InputStream open(int index) throws IOException;
    }

    private Transfer stagePhotos(int count, PhotoSource source, String target, String quality, boolean split,
                                 boolean wifi, String title) throws IOException {
        if (count < PcClient.MIN_PHOTOS || count > PcClient.MAX_PHOTOS) {
            throw new IOException("Choose between 12 and 250 JPEG photos.");
        }
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("Could not create the upload folder.");
        }
        String id = UUID.randomUUID().toString();
        File temporary = new File(directory, id + ".part");
        File archive = archive(id);
        try {
            try (ZipOutputStream output = new ZipOutputStream(
                    new BufferedOutputStream(new FileOutputStream(temporary)))) {
                output.setLevel(1);
                long remaining = PcClient.MAX_UPLOAD - (256 * 1024);
                for (int i = 0; i < count; i++) {
                    try (InputStream input = source.open(i)) {
                        if (input == null) throw new IOException("A selected photo could not be read.");
                        output.putNextEntry(new ZipEntry(String.format(Locale.ROOT, "%04d.jpg", i + 1)));
                        remaining -= PcClient.copy(input, output, Math.min(remaining, 40L << 20), null);
                        output.closeEntry();
                    }
                }
            }
            if (temporary.length() > PcClient.MAX_UPLOAD || !temporary.renameTo(archive)) {
                throw new IOException("Could not store the photo package.");
            }
            synchronized (LOCK) {
                int number = prefs.getInt("next-job", 6100);
                if (!prefs.edit().putInt("next-job", number + 1).commit()) throw new IOException("Could not reserve an upload.");
                Transfer staged = new Transfer(id, number, System.currentTimeMillis(), count,
                        target, quality, split, wifi, "waiting", "", title);
                save(staged);
                return staged;
            }
        } catch (IOException | RuntimeException error) {
            archive.delete();
            throw error;
        } finally {
            temporary.delete();
        }
    }

    void save(Transfer transfer) throws IOException {
        synchronized (LOCK) {
            AtomicFile file = new AtomicFile(new File(directory, transfer.id() + ".json"));
            FileOutputStream out = file.startWrite();
            try {
                out.write(transfer.json().toString().getBytes(StandardCharsets.UTF_8));
                file.finishWrite(out);
            } catch (IOException | JSONException error) {
                file.failWrite(out);
                throw new IOException("Could not record the upload.", error);
            }
        }
    }

    boolean updatePending(Transfer transfer) throws IOException {
        synchronized (LOCK) {
            Transfer previous = transfer(transfer.id());
            if (previous == null || !previous.pending()) return false;
            save(transfer);
            return true;
        }
    }

    File archive(String id) {
        return new File(directory, id + ".zip");
    }

    void remove(Transfer transfer) {
        synchronized (LOCK) {
            new AtomicFile(new File(directory, transfer.id() + ".json")).delete();
            archive(transfer.id()).delete();
        }
    }
}
