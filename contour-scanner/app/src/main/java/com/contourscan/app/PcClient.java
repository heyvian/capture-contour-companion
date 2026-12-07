package com.contourscan.app;

import android.annotation.SuppressLint;
import android.net.Network;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

final class PcClient {
    static final int MIN_PHOTOS = 12;
    static final int MAX_PHOTOS = 250;
    static final long MAX_UPLOAD = 750L << 20;
    static final long MAX_RESULT = 1L << 30;
    private static final int MAX_JSON = 2 << 20;
    private static final String FULL_PREFIX = "contour:v1:";
    private static final String QR_PREFIX = "contour:v2:";

    private record Invitation(String endpoint, String pin, String ca, String token) {}

    record Pc(String id, String name, String url, String pin, String ca, String key) {
        JSONObject json() throws JSONException {
            return new JSONObject().put("id", id).put("name", name).put("url", url)
                    .put("pin", pin).put("ca", ca).put("key", key);
        }

        static Pc parse(JSONObject data) throws JSONException {
            return new Pc(data.getString("id"), data.getString("name"), data.getString("url"),
                    data.getString("pin"), data.getString("ca"), data.getString("key"));
        }
    }

    record Status(String id, String name, boolean ready, boolean busy, int queued,
                  String gpu, int vram, int cores, String partner, double medium, double high,
                  boolean driverUpdating, boolean extreme, double extremeSeconds) {
        int load() {
            return queued + (busy ? 1 : 0);
        }

        double seconds(String quality) {
            return switch (quality) {
                case "high" -> high;
                case "extreme" -> extremeSeconds;
                default -> medium;
            };
        }

        boolean supports(String quality) {
            return !ScanQuality.MAXIMUM.key.equals(quality) || extreme;
        }
    }

    record Result(String id, int photos, String state, String message, String kind, String mode, String quality,
                  long created, String title) {
        static Result parse(JSONObject data) throws JSONException {
            long time = 0;
            try {
                time = Instant.parse(data.optString("created")).toEpochMilli();
            } catch (DateTimeParseException | ArithmeticException ignored) {
            }
            return new Result(data.getString("id"), data.getInt("photos"), data.getString("status"),
                    data.optString("message"), data.optString("resultKind"), data.optString("mode"),
                    data.optString("quality"), time, data.optString("title"));
        }
    }

    static final class ResponseError extends IOException {
        final int status;
        ResponseError(int status, String message) {
            super(message);
            this.status = status;
        }

        boolean permanent() {
            return status >= 400 && status < 500 && status != 408 && status != 425 && status != 429;
        }
    }

    static final class Cancel {
        private volatile boolean stopped;
        private volatile HttpsURLConnection connection;
        private BooleanSupplier routeAvailable;
        private long lastRouteCheck;

        void stop() {
            stopped = true;
            HttpsURLConnection current = connection;
            if (current != null) current.disconnect();
        }

        void check() throws IOException {
            if (stopped()) throw new IOException("Transfer paused.");
            long now = System.nanoTime();
            if (routeAvailable != null && now - lastRouteCheck >= 250_000_000L) {
                lastRouteCheck = now;
                if (!routeAvailable.getAsBoolean()) throw new IOException("The Wi-Fi route changed.");
            }
        }

        void requireRoute(BooleanSupplier available) throws IOException {
            routeAvailable = available;
            lastRouteCheck = System.nanoTime() - 250_000_000L;
            check();
        }

        void clearRouteCheck() {
            routeAvailable = null;
        }

        boolean stopped() {
            return stopped || Thread.currentThread().isInterrupted();
        }

        void attach(HttpsURLConnection current) throws IOException {
            connection = current;
            if (stopped) {
                current.disconnect();
                check();
            }
        }
    }

    static boolean isPairingCode(String value) {
        if (value == null) return false;
        String code = value.trim();
        return code.startsWith(FULL_PREFIX) || code.startsWith(QR_PREFIX);
    }

    private static Invitation invitation(String input) throws JSONException {
        if (!isPairingCode(input) || input.length() > 4096) throw new IllegalArgumentException();
        String code = input.trim();
        Invitation parsed;
        if (code.startsWith(QR_PREFIX)) {
            String[] fields = code.substring(QR_PREFIX.length()).split("\\|", -1);
            if (fields.length != 3 || !fields[1].matches("[A-Za-z0-9_-]{43}")) {
                throw new IllegalArgumentException();
            }
            byte[] hash = Base64.getUrlDecoder().decode(fields[1]);
            if (hash.length != 32) throw new IllegalArgumentException();
            StringBuilder pin = new StringBuilder(64);
            for (byte element : hash) {
                pin.append(Character.forDigit((element >> 4) & 15, 16));
                pin.append(Character.forDigit(element & 15, 16));
            }
            parsed = new Invitation("https://" + fields[0], pin.toString(), "", fields[2]);
        } else {
            byte[] decoded = Base64.getUrlDecoder().decode(code.substring(FULL_PREFIX.length()));
            JSONObject value = new JSONObject(new String(decoded, StandardCharsets.UTF_8));
            if (!"phone".equals(value.getString("role"))) throw new IllegalArgumentException();
            parsed = new Invitation(value.getString("url"), value.getString("pin"),
                    value.getString("ca"), value.getString("token"));
        }
        URI url = URI.create(parsed.endpoint());
        if (!parsed.pin().matches("[a-f0-9]{64}") || !parsed.token().matches("[A-Za-z0-9_-]{43}")
                || !"https".equals(url.getScheme()) || url.getHost() == null || url.getPort() <= 0
                || url.getPort() > 65535 || !url.getRawPath().isEmpty() || url.getRawQuery() != null
                || url.getRawFragment() != null || url.getRawUserInfo() != null) throw new IllegalArgumentException();
        return parsed;
    }

    static Pc pair(String code, String phoneName, Network network) throws IOException {
        try {
            Invitation invite = invitation(code);
            String ca = invite.ca().isEmpty() ? fetchPinnedCertificate(invite, network) : invite.ca();
            byte[] secret = new byte[32];
            new SecureRandom().nextBytes(secret);
            String key = Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
            Pc pending = new Pc("", "", invite.endpoint(), invite.pin(), ca, key);
            byte[] body = new JSONObject().put("token", invite.token()).put("key", key)
                    .put("name", phoneName).toString().getBytes(StandardCharsets.UTF_8);
            HttpsURLConnection request = open(pending, network, "/api/v1/pair", 4500, null);
            try {
                request.setRequestMethod("POST");
                request.setDoOutput(true);
                request.setRequestProperty("Content-Type", "application/json");
                request.setFixedLengthStreamingMode(body.length);
                try (OutputStream out = request.getOutputStream()) { out.write(body); }
                JSONObject response = readJson(request);
                return new Pc(checkedID(response.getString("id")), response.getString("name"),
                        pending.url(), pending.pin(), ca, key);
            } finally {
                request.disconnect();
            }
        } catch (IllegalArgumentException | JSONException invalid) {
            throw new IOException("Use a code generated by Pair Android.");
        }
    }

    static Status status(Pc pc, Network network) throws IOException {
        JSONObject data = get(pc, network, "/api/v1/status", 2000);
        try {
            JSONObject hardware = data.getJSONObject("hardware");
            String id = checkedID(data.getString("id"));
            if (!pc.id().equals(id)) throw new IOException("This companion identity changed. Pair again.");
            return new Status(id, data.getString("name"), data.getBoolean("ready"),
                    data.getBoolean("busy"), data.getInt("queued"), hardware.optString("gpu"),
                    hardware.optInt("vram"), hardware.optInt("cores"), data.optString("partner"),
                    data.optDouble("mediumSeconds", 0), data.optDouble("highSeconds", 0),
                    data.optBoolean("driverUpdating"), data.optBoolean("extreme"),
                    data.optDouble("extremeSeconds", 0));
        } catch (JSONException error) {
            throw new IOException("The PC returned an invalid status.");
        }
    }

    static List<Result> jobs(Pc pc, Network network) throws IOException {
        JSONObject data = get(pc, network, "/api/v1/jobs", 3500);
        try {
            JSONArray values = data.getJSONArray("jobs");
            List<Result> result = new ArrayList<>();
            for (int i = 0; i < values.length(); i++) result.add(Result.parse(values.getJSONObject(i)));
            return result;
        } catch (JSONException error) {
            throw new IOException("The PC returned an invalid job list.");
        }
    }

    static Result upload(Pc pc, Network network, File file, RemoteStore.Transfer transfer, Cancel cancel)
            throws IOException {
        HttpsURLConnection request = open(pc, network, "/api/v1/jobs", 120_000, cancel);
        try {
            request.setRequestMethod("POST");
            request.setDoOutput(true);
            request.setRequestProperty("Content-Type", "application/zip");
            request.setRequestProperty("X-Contour-Upload", transfer.id());
            request.setRequestProperty("X-Contour-Quality", transfer.quality());
            setTitle(request, transfer.title());
            request.setRequestProperty("X-Contour-Mode", transfer.split() ? "split" : "single");
            request.setFixedLengthStreamingMode(file.length());
            try (InputStream in = new FileInputStream(file); OutputStream out = request.getOutputStream()) {
                copy(in, out, MAX_UPLOAD, cancel);
            }
            try {
                return Result.parse(readJson(request));
            } catch (JSONException error) {
                throw new IOException("The job was sent but the confirmation was unreadable.");
            }
        } finally {
            request.disconnect();
        }
    }

    static Result reprocess(Pc pc, Network network, String id, ScanQuality quality, String title) throws IOException {
        HttpsURLConnection request = open(pc, network, "/api/v1/jobs/" + checkedID(id) + "/reprocess", 120_000, null);
        try {
            request.setRequestMethod("POST");
            request.setRequestProperty("X-Contour-Quality", quality.key);
            setTitle(request, title);
            return Result.parse(readJson(request));
        } catch (JSONException error) {
            throw new IOException("The PC returned an invalid job confirmation.", error);
        } finally {
            request.disconnect();
        }
    }

    private static void setTitle(HttpsURLConnection request, String title) {
        if (title.isEmpty()) return;
        request.setRequestProperty("X-Contour-Title", Base64.getUrlEncoder().withoutPadding()
                .encodeToString(title.getBytes(StandardCharsets.UTF_8)));
    }

    static void download(Pc pc, Network network, String id, OutputStream out) throws IOException {
        download(pc, network, id, out, null);
    }

    static void download(Pc pc, Network network, String id, OutputStream out, Cancel cancel) throws IOException {
        HttpsURLConnection request = open(pc, network, "/api/v1/jobs/" + checkedID(id) + "/result", 120_000, cancel);
        try {
            requireSuccess(request);
            try (InputStream input = request.getInputStream()) {
                copy(input, out, MAX_RESULT, cancel);
            }
        } finally {
            request.disconnect();
        }
    }

    private static JSONObject get(Pc pc, Network network, String path, int timeout) throws IOException {
        HttpsURLConnection request = open(pc, network, path, timeout, null);
        try {
            return readJson(request);
        } finally {
            request.disconnect();
        }
    }

    private static HttpsURLConnection open(Pc pc, Network network, String path, int timeout, Cancel cancel)
            throws IOException {
        HttpsURLConnection request = connection(pc.url() + path, network, timeout);
        request.setRequestProperty("Authorization", "Bearer " + pc.key());
        try {
            byte[] encoded = Base64.getUrlDecoder().decode(pc.ca());
            verifyFingerprint(encoded, pc.pin());
            X509Certificate certificate = (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(encoded));
            certificate.checkValidity();
            SSLContext tls = SSLContext.getInstance("TLS");
            tls.init(null, trustAnchor(certificate), null);
            request.setSSLSocketFactory(tls.getSocketFactory());
        } catch (GeneralSecurityException | IllegalArgumentException error) {
            request.disconnect();
            throw new IOException("The pairing certificate could not be verified.", error);
        }
        if (cancel != null) cancel.attach(request);
        return request;
    }

    private static HttpsURLConnection connection(String endpoint, Network network, int timeout) throws IOException {
        URL url = new URL(endpoint);
        HttpsURLConnection request = (HttpsURLConnection) (network == null ? url.openConnection()
                : network.openConnection(url));
        request.setInstanceFollowRedirects(false);
        request.setConnectTimeout(Math.min(timeout, 6000));
        request.setReadTimeout(timeout);
        // The paired certificate authenticates this connection even when the PC uses a LAN IP.
        request.setHostnameVerifier((hostname, session) -> url.getHost().equalsIgnoreCase(hostname));
        return request;
    }

    private static TrustManager[] trustAnchor(X509Certificate certificate)
            throws GeneralSecurityException, IOException {
        KeyStore anchors = KeyStore.getInstance(KeyStore.getDefaultType());
        anchors.load(null, null);
        anchors.setCertificateEntry("contour-pc", certificate);
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(anchors);
        return trust.getTrustManagers();
    }

    private static void verifyFingerprint(byte[] encoded, String fingerprint) throws GeneralSecurityException {
        byte[] expected = new byte[32];
        for (int i = 0; i < expected.length; i++) {
            expected[i] = (byte) Integer.parseInt(fingerprint.substring(i * 2, i * 2 + 2), 16);
        }
        byte[] actual = MessageDigest.getInstance("SHA-256").digest(encoded);
        if (encoded.length > 2048 || !MessageDigest.isEqual(actual, expected)) {
            throw new CertificateException("The PC certificate differs from the pairing code.");
        }
    }

    @SuppressLint("CustomX509TrustManager") // The QR supplies the exact leaf pin before the TLS connection.
    private static String fetchPinnedCertificate(Invitation invite, Network network) throws IOException {
        HttpsURLConnection probe = connection(invite.endpoint() + "/api/v1/pair", network, 4500);
        AtomicReference<byte[]> authenticated = new AtomicReference<>();
        try {
            SSLContext tls = SSLContext.getInstance("TLS");
            tls.init(null, new TrustManager[]{new X509TrustManager() {
                @Override public void checkServerTrusted(X509Certificate[] chain, String authType)
                        throws CertificateException {
                    if (chain == null || chain.length != 1) throw new CertificateException("Unexpected PC certificate chain.");
                    try {
                        byte[] encoded = chain[0].getEncoded();
                        verifyFingerprint(encoded, invite.pin());
                        chain[0].checkValidity();
                        for (TrustManager manager : trustAnchor(chain[0])) {
                            if (manager instanceof X509TrustManager standardTrust) {
                                standardTrust.checkServerTrusted(chain, authType);
                                authenticated.set(encoded);
                                return;
                            }
                        }
                        throw new CertificateException("No X.509 trust provider available.");
                    } catch (GeneralSecurityException | IOException error) {
                        throw new CertificateException(error);
                    }
                }

                @Override public void checkClientTrusted(X509Certificate[] chain, String authType)
                        throws CertificateException {
                    throw new CertificateException("Client certificates are not used for pairing.");
                }

                @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            }}, null);
            probe.setSSLSocketFactory(tls.getSocketFactory());
            // This request carries no invitation token or device key.
            requireSuccess(probe);
            byte[] encoded = authenticated.get();
            if (encoded == null) throw new CertificateException("The PC certificate was not authenticated.");
            return Base64.getUrlEncoder().withoutPadding().encodeToString(encoded);
        } catch (javax.net.ssl.SSLHandshakeException | GeneralSecurityException error) {
            throw new IOException("The PC certificate could not be verified. Make a fresh pairing code on the PC.", error);
        } finally {
            probe.disconnect();
        }
    }

    private static JSONObject readJson(HttpsURLConnection request) throws IOException {
        requireSuccess(request);
        try (InputStream input = request.getInputStream(); ByteArrayOutputStream response = new ByteArrayOutputStream()) {
            copy(input, response, MAX_JSON, null);
            return new JSONObject(response.toString(StandardCharsets.UTF_8.name()));
        } catch (JSONException error) {
            throw new IOException("The PC returned an invalid response.");
        }
    }

    private static void requireSuccess(HttpsURLConnection request) throws IOException {
        int status = request.getResponseCode();
        if (status >= 200 && status < 300) return;
        String message = "PC returned HTTP " + status + ".";
        try (InputStream error = request.getErrorStream(); ByteArrayOutputStream response = new ByteArrayOutputStream()) {
            if (error != null) {
                copy(error, response, 4096, null);
                message = new JSONObject(response.toString(StandardCharsets.UTF_8.name())).optString("error", message);
            }
        } catch (IOException | JSONException ignored) {
        }
        throw new ResponseError(status, message);
    }

    private static String checkedID(String id) throws IOException {
        if (!id.matches("[A-Za-z0-9_-]{22}")) throw new IOException("The PC returned an invalid ID.");
        return id;
    }

    static long copy(InputStream in, OutputStream out, long limit, Cancel cancel) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        long total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            if (cancel != null) cancel.check();
            if (total + read > limit) throw new IOException("The file exceeds the transfer limit.");
            out.write(buffer, 0, read);
            total += read;
        }
        return total;
    }
}
