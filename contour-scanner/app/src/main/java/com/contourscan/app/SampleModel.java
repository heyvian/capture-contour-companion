package com.contourscan.app;

import android.content.Context;
import android.util.AtomicFile;
import android.util.Log;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Random;

final class SampleModel {
    private static final String CUSTOM_ASSET = "contour-sample.ply";
    private static final String IMPORTED_SAMPLE = "imported-sample.ply";
    private static final long MAX_CUSTOM_BYTES = 16L << 20;

    record Sample(MeshData mesh, String name, boolean metric) {}

    static Sample load(Context context) {
        AtomicFile imported = new AtomicFile(new File(context.getFilesDir(), IMPORTED_SAMPLE));
        try (InputStream in = imported.openRead()) {
            return custom(PlyImport.read(in, null).mesh());
        } catch (FileNotFoundException absent) {
            // Use the bundled or cached sample until the user imports a model.
        } catch (IOException error) {
            Log.w("Contour", "Could not read the imported sample", error);
        }
        AtomicFile saved = new AtomicFile(new File(context.getFilesDir(), CUSTOM_ASSET));
        try (InputStream in = context.getAssets().open(CUSTOM_ASSET)) {
            MeshData mesh = PlyImport.read(in, null).mesh();
            if (!matchesPackagedSample(context, saved)) saveCustom(context, saved);
            return custom(mesh);
        } catch (FileNotFoundException absent) {
            // A standard update can reuse a sample installed by an earlier build.
        } catch (IOException error) {
            Log.w("Contour", "Could not read the packaged sample", error);
        }

        try (InputStream in = saved.openRead()) {
            return custom(PlyImport.read(in, null).mesh());
        } catch (FileNotFoundException absent) {
            // A fresh standard installation uses the procedural sample.
        } catch (IOException error) {
            Log.w("Contour", "Could not read the saved sample", error);
        }
        return new Sample(create(), "Field sample", true);
    }

    private static Sample custom(MeshData mesh) {
        return new Sample(mesh, "3D scan sample", false);
    }

    static Sample importPly(Context context, InputStream source) throws IOException {
        File temporary = File.createTempFile("sample-", ".ply", context.getCacheDir());
        try {
            try (FileOutputStream output = new FileOutputStream(temporary)) {
                PcClient.copy(source, output, MAX_CUSTOM_BYTES, null);
            }
            MeshData mesh;
            try (InputStream input = new FileInputStream(temporary)) {
                mesh = PlyImport.read(input, null).mesh();
            }
            try (InputStream input = new FileInputStream(temporary)) {
                writeSaved(new AtomicFile(new File(context.getFilesDir(), IMPORTED_SAMPLE)), input);
            }
            return custom(mesh);
        } finally {
            temporary.delete();
        }
    }

    private static boolean matchesPackagedSample(Context context, AtomicFile saved) {
        try (InputStream local = saved.openRead(); InputStream packaged = context.getAssets().open(CUSTOM_ASSET)) {
            return Arrays.equals(digest(local), digest(packaged));
        } catch (IOException | NoSuchAlgorithmException error) {
            return false;
        }
    }

    private static byte[] digest(InputStream input) throws IOException, NoSuchAlgorithmException {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[16 * 1024];
        long total = 0;
        for (int read; (read = input.read(buffer)) != -1;) {
            total += read;
            if (total > MAX_CUSTOM_BYTES) throw new IOException("Sample exceeds the size limit");
            digest.update(buffer, 0, read);
        }
        return digest.digest();
    }

    private static void saveCustom(Context context, AtomicFile saved) {
        try (InputStream in = context.getAssets().open(CUSTOM_ASSET)) {
            writeSaved(saved, in);
        } catch (IOException error) {
            Log.w("Contour", "Could not keep the custom sample for future updates", error);
        }
    }

    private static void writeSaved(AtomicFile saved, InputStream in) throws IOException {
        FileOutputStream out = saved.startWrite();
        try {
            PcClient.copy(in, out, MAX_CUSTOM_BYTES, null);
            saved.finishWrite(out);
        } catch (IOException error) {
            saved.failWrite(out);
            throw error;
        }
    }

    private static MeshData create() {
        int rings = 14;
        int sides = 27;
        int bottom = (rings - 1) * sides + 1;
        float[] positions = new float[(bottom + 1) * 3];
        int[] colors = new int[bottom + 1];
        int[] faces = new int[(rings - 1) * sides * 6];
        Random noise = new Random(63);
        positions[1] = .211f;
        colors[0] = 0xb5c9a1;
        for (int ring = 1; ring < rings; ring++) {
            double latitude = Math.PI * ring / rings;
            for (int side = 0; side < sides; side++) {
                double angle = 2 * Math.PI * (side + .32 * (ring % 2)) / sides;
                double r = 1 + .13 * Math.sin(angle * 3 + latitude * 2)
                        + .06 * Math.cos(angle * 8 - latitude * 5) + noise.nextDouble() * .085;
                int vertex = (ring - 1) * sides + side + 1;
                positions[vertex * 3] = (float) (.285 * r * Math.sin(latitude) * Math.cos(angle));
                positions[vertex * 3 + 1] = (float) (.21 * r * Math.cos(latitude)
                        + .035 * Math.sin(latitude) * Math.cos(angle));
                positions[vertex * 3 + 2] = (float) (.205 * r * Math.sin(latitude) * Math.sin(angle));
                float shade = (float) (.43 + .18 * Math.cos(angle * 2 - latitude * 5)
                        + .22 * noise.nextDouble());
                int base = MeshData.mixColor(0x3d5746, 0xb9d2a1, shade);
                colors[vertex] = MeshData.mixColor(base, 0xd3b48a,
                        (float) Math.max(0, .8 * Math.sin(latitude * 10 - angle * .8) - .46));
            }
        }
        positions[bottom * 3 + 1] = -.217f;
        colors[bottom] = 0x526b52;
        int index = 0;
        for (int side = 0; side < sides; side++) {
            int next = (side + 1) % sides;
            faces[index++] = 0;
            faces[index++] = next + 1;
            faces[index++] = side + 1;
            for (int ring = 0; ring < rings - 2; ring++) {
                int a = ring * sides + side + 1;
                int b = ring * sides + next + 1;
                faces[index++] = a;
                faces[index++] = b;
                faces[index++] = a + sides;
                faces[index++] = b;
                faces[index++] = b + sides;
                faces[index++] = a + sides;
            }
            faces[index++] = bottom;
            faces[index++] = bottom - sides + side;
            faces[index++] = bottom - sides + next;
        }
        return new MeshData(positions, colors, faces);
    }
}
