package com.contourscan.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Network;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.Toast;
import androidx.core.content.FileProvider;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.DigestOutputStream;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import javax.net.ssl.HttpsURLConnection;

final class AppUpdates {
    static final int ALLOW_INSTALL = 148;
    private static final String RELEASES = "https://github.com/heyvian/capture-contour-companion/releases/";
    private static final String UPDATE_CHANNEL = "https://raw.githubusercontent.com/heyvian/capture-contour-companion/app-updates/";
    private static final int MAX_MANIFEST = 8192;
    private static final long CHECK_INTERVAL = 6 * 60 * 60 * 1000L;
    private static final long MAX_APK = 150L << 20;
    private final Activity activity;
    private final Consumer<Boolean> available;
    private final SharedPreferences preferences;
    private final ExecutorService work = Executors.newSingleThreadExecutor();
    private final File folder;
    private final String installedVersion;
    private final long installedCode;
    private AlertDialog dialog;
    private Release candidate;
    private File downloaded;
    private boolean running;
    private boolean settingsPending;
    private boolean automaticReady;
    private String status = "";

    private record Release(String version, long code, String file, String digest, long size, byte[] manifest) {}

    AppUpdates(Activity activity, Consumer<Boolean> available) {
        this.activity = activity;
        this.available = available;
        preferences = activity.getSharedPreferences("app-updates", Activity.MODE_PRIVATE);
        folder = new File(activity.getFilesDir(), "app-updates");
        String version = "";
        long code = 0;
        try {
            PackageInfo info = activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0);
            version = info.versionName;
            code = Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
        } catch (PackageManager.NameNotFoundException ignored) {
        }
        installedVersion = version;
        installedCode = code;
    }

    void atHome() {
        if (automaticReady && downloaded == null && candidate != null && !running
                && PcRouting.network(activity, true, null) != null) {
            download(true);
            return;
        }
        boolean automatic = preferences.getBoolean("automatic", false);
        long last = preferences.getLong("checked", 0);
        if (candidate != null && last > 0 && System.currentTimeMillis() - last < CHECK_INTERVAL) return;
        if (!running) check(false);
    }

    void show() {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        if (dialog != null) dialog.dismiss();
        Switch automatic = new Switch(activity);
        automatic.setText("Download updates automatically on Wi-Fi");
        automatic.setChecked(preferences.getBoolean("automatic", false));
        automatic.setOnCheckedChangeListener((view, enabled) -> {
            preferences.edit().putBoolean("automatic", enabled).apply();
            automaticReady = enabled;
            if (enabled) atHome();
        });
        var controls = new LinearLayout(activity);
        int pad = Math.round(activity.getResources().getDisplayMetrics().density * 20);
        controls.setPadding(pad, pad / 2, pad, 0);
        controls.addView(automatic);
        String line = "Installed version " + installedVersion;
        if (!status.isEmpty()) line += "\n\n" + status;
        if (status.isEmpty() && candidate != null) line += "\n\nVersion " + candidate.version() + " is available.";
        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
                .setTitle("Contour updates").setMessage(line).setView(controls)
                .setNegativeButton("Close", null)
                .setNeutralButton("Check now", (ignored, button) -> { check(true); show(); });
        if (candidate != null && !running) {
            builder.setPositiveButton(downloaded != null ? "Install update" : "Download update",
                    (ignored, button) -> {
                        if (downloaded != null) install();
                        else { download(false); show(); }
                    });
        }
        dialog = builder.create();
        dialog.show();
        if (running) dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setEnabled(false);
    }

    private void updateDialog() {
        available.accept(candidate != null);
        if (dialog != null && dialog.isShowing()) show();
    }

    private void check(boolean manual) {
        if (running) return;
        running = true;
        status = "Checking GitHub Releases…";
        boolean automatic = preferences.getBoolean("automatic", false);
        boolean recent = System.currentTimeMillis() - preferences.getLong("checked", 0) < CHECK_INTERVAL;
        work.execute(() -> {
            try {
                Release found = null;
                File cachedManifest = new File(folder, "manifest.json");
                if (!manual && recent && cachedManifest.isFile() && cachedManifest.length() <= MAX_MANIFEST) {
                    try {
                        found = verifyManifest(Files.readAllBytes(cachedManifest.toPath()));
                    } catch (IOException ignored) {
                    }
                }
                if (found == null && (manual || !recent)) {
                    byte[] data = getManifest();
                    found = verifyManifest(data);
                    storeManifest(data);
                    preferences.edit().putLong("checked", System.currentTimeMillis()).apply();
                }
                if (found != null && found.code() <= installedCode) found = null;
                Release result = found;
                File apk = result == null ? null : new File(folder, result.file());
                boolean downloadedAlready = result != null && validFile(apk, result);
                activity.runOnUiThread(() -> {
                    running = false;
                    if (activity.isDestroyed()) return;
                    candidate = result;
                    downloaded = downloadedAlready ? apk : null;
                    automaticReady = automatic;
                    status = result == null ? "Contour is up to date."
                            : downloadedAlready ? "Version " + result.version() + " is ready to install."
                            : "Version " + result.version() + " is available.";
                    if (result != null && !downloadedAlready && automatic
                            && PcRouting.network(activity, true, null) == null) {
                        status += " Download will wait for Wi-Fi.";
                    }
                    updateDialog();
                    if (result != null && !downloadedAlready && preferences.getBoolean("automatic", false)
                            && PcRouting.network(activity, true, null) != null) {
                        download(true);
                    }
                });
            } catch (IOException error) {
                activity.runOnUiThread(() -> {
                    running = false;
                    if (activity.isDestroyed()) return;
                    status = error.getMessage() == null ? "Could not check for updates." : error.getMessage();
                    updateDialog();
                });
            }
        });
    }

    private void download(boolean wifiOnly) {
        if (running || candidate == null) return;
        Network network = wifiOnly ? PcRouting.network(activity, true, null) : null;
        if (wifiOnly && network == null) return;
        Release release = candidate;
        running = true;
        status = "Downloading Contour " + release.version() + "…";
        work.execute(() -> {
            try {
                File file = downloadApk(release, network);
                activity.runOnUiThread(() -> {
                    running = false;
                    if (activity.isDestroyed()) return;
                    downloaded = file;
                    status = "Version " + release.version() + " is ready to install.";
                    updateDialog();
                    if (wifiOnly && (dialog == null || !dialog.isShowing())) {
                        Toast.makeText(activity, "Contour update ready. Open Updates to install.", Toast.LENGTH_LONG).show();
                    }
                });
            } catch (IOException error) {
                activity.runOnUiThread(() -> {
                    running = false;
                    if (activity.isDestroyed()) return;
                    status = error.getMessage() == null ? "Could not download the update." : error.getMessage();
                    updateDialog();
                });
            }
        });
    }

    void installerSettingsReturned() {
        if (!settingsPending) return;
        settingsPending = false;
        if (activity.getPackageManager().canRequestPackageInstalls()) install();
    }

    private void install() {
        if (downloaded == null || candidate == null) return;
        if (!activity.getPackageManager().canRequestPackageInstalls()) {
            settingsPending = true;
            try {
                activity.startActivityForResult(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + activity.getPackageName())), ALLOW_INSTALL);
            } catch (android.content.ActivityNotFoundException error) {
                settingsPending = false;
                Toast.makeText(activity, "Allow Contour to install updates in Android Settings.", Toast.LENGTH_LONG).show();
            }
            return;
        }
        Uri apk = FileProvider.getUriForFile(activity, activity.getPackageName() + ".updates", downloaded);
        Intent intent = new Intent(Intent.ACTION_VIEW).setDataAndType(apk, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            activity.startActivity(intent);
        } catch (android.content.ActivityNotFoundException | SecurityException error) {
            Toast.makeText(activity, "Android could not open the package installer.", Toast.LENGTH_LONG).show();
        }
    }

    void close() {
        if (dialog != null) dialog.dismiss();
        work.shutdownNow();
    }

    private Release verifyManifest(byte[] data) throws IOException {
        try (InputStream keyFile = activity.getResources().openRawResource(R.raw.update_public_key);
             ByteArrayOutputStream keyText = new ByteArrayOutputStream()) {
            PcClient.copy(keyFile, keyText, 1024, null);
            byte[] key = Base64.getDecoder().decode(keyText.toString(StandardCharsets.US_ASCII.name()).trim());
            JSONObject envelope = new JSONObject(new String(data, StandardCharsets.UTF_8));
            byte[] payload = Base64.getUrlDecoder().decode(envelope.getString("payload"));
            byte[] sig = Base64.getUrlDecoder().decode(envelope.getString("signature"));
            Signature verifier = Signature.getInstance("SHA256withECDSA");
            verifier.initVerify(KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(key)));
            verifier.update(payload);
            if (!verifier.verify(sig)) throw new IOException("The release signature could not be verified.");
            JSONObject json = new JSONObject(new String(payload, StandardCharsets.UTF_8));
            JSONObject apk = json.getJSONObject("android");
            String version = json.getString("version");
            long code = json.getLong("androidCode");
            String file = apk.getString("file");
            String digest = apk.getString("sha256");
            long size = apk.getLong("bytes");
            if (!version.matches("\\d{1,4}\\.\\d{1,4}\\.\\d{1,4}") || code <= 0 || code > Integer.MAX_VALUE
                    || !file.equals("Contour-Scanner-" + version + ".apk")
                    || !digest.matches("[a-f0-9]{64}") || size <= 0 || size > MAX_APK) {
                throw new IOException("The signed release data is invalid.");
            }
            return new Release(version, code, file, digest, size, data);
        } catch (JSONException | GeneralSecurityException | IllegalArgumentException error) {
            throw new IOException("The release metadata could not be verified.", error);
        }
    }

    private byte[] getManifest() throws IOException {
        HttpsURLConnection request = releaseOrChannel("latest/download/update.json", "update.json", null);
        try (InputStream in = request.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PcClient.copy(in, out, MAX_MANIFEST, null);
            return out.toByteArray();
        } finally {
            request.disconnect();
        }
    }

    private File downloadApk(Release release, Network network) throws IOException {
        prepareFolder();
        File destination = new File(folder, release.file());
        if (validFile(destination, release)) return destination;
        File temporary = File.createTempFile("download-", ".part", folder);
        String versioned = "v" + release.version() + "/" + release.file();
        HttpsURLConnection request = releaseOrChannel("download/" + versioned, versioned, network);
        try {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            try (InputStream in = request.getInputStream();
                 DigestOutputStream out = new DigestOutputStream(new FileOutputStream(temporary), hash)) {
                long count = PcClient.copy(in, out, release.size(), null);
                if (count != release.size() || !toHex(hash.digest()).equals(release.digest())) {
                    throw new IOException("The APK download did not match the signed release.");
                }
            }
            Files.move(temporary.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING);
            return destination;
        } catch (GeneralSecurityException error) {
            throw new IOException("The APK checksum could not be verified.", error);
        } finally {
            request.disconnect();
            temporary.delete();
        }
    }

    private void prepareFolder() throws IOException {
        if (!folder.isDirectory() && !folder.mkdirs() && !folder.isDirectory()) {
            throw new IOException("Could not create the updates folder.");
        }
    }

    private void storeManifest(byte[] bytes) throws IOException {
        prepareFolder();
        android.util.AtomicFile manifest = new android.util.AtomicFile(new File(folder, "manifest.json"));
        FileOutputStream out = manifest.startWrite();
        try {
            out.write(bytes);
            manifest.finishWrite(out);
        } catch (IOException error) {
            manifest.failWrite(out);
            throw error;
        }
    }

    private static boolean validFile(File file, Release release) {
        if (!file.isFile() || file.length() != release.size()) return false;
        try (InputStream input = new FileInputStream(file)) {
            var hash = MessageDigest.getInstance("SHA-256");
            byte[] bytes = new byte[65536];
            int n;
            while ((n = input.read(bytes)) != -1) hash.update(bytes, 0, n);
            return toHex(hash.digest()).equals(release.digest());
        } catch (IOException | GeneralSecurityException error) {
            return false;
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            out.append(Character.forDigit((value >> 4) & 15, 16)).append(Character.forDigit(value & 15, 16));
        }
        return out.toString();
    }

    private static HttpsURLConnection github(String initial, Network network) throws IOException {
        String route = initial;
        for (int redirects = 0; redirects < 5; redirects++) {
            URI uri = URI.create(route);
            String host = uri.getHost();
            if (!"https".equals(uri.getScheme()) || uri.getUserInfo() != null
                    || !("github.com".equals(host) || "release-assets.githubusercontent.com".equals(host)
                    || "objects.githubusercontent.com".equals(host) || "raw.githubusercontent.com".equals(host))) break;
            URL url = uri.toURL();
            HttpsURLConnection request = (HttpsURLConnection) (network == null ? url.openConnection()
                    : network.openConnection(url));
            request.setInstanceFollowRedirects(false);
            request.setConnectTimeout(8000);
            request.setReadTimeout(25000);
            int response = request.getResponseCode();
            if (response == 200) return request;
            String redirect = request.getHeaderField("Location");
            request.disconnect();
            if (response < 300 || response >= 400 || redirect == null) {
                throw new IOException("GitHub Releases returned HTTP " + response + ".");
            }
            route = uri.resolve(redirect).toString();
        }
        throw new IOException("Unexpected GitHub Releases redirect.");
    }

    private static HttpsURLConnection releaseOrChannel(String releasePath, String channelPath, Network network)
            throws IOException {
        try {
            return github(RELEASES + releasePath, network);
        } catch (IOException releaseUnavailable) {
            return github(UPDATE_CHANNEL + channelPath, network);
        }
    }
}
