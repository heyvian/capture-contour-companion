package com.contourscan.app;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

final class ScanStore {
    private static final int MAGIC = 0x43544f31;
    private static final int PC_MAGIC = 0x43544f32;
    private static final String SUFFIX = ".contour";
    private final File directory;

    record Entry(String id, String name, long time, int vertices, int faces, boolean pcScan) {}

    ScanStore(File filesDir) {
        directory = new File(filesDir, "scans");
    }

    List<Entry> entries() {
        List<Entry> entries = new ArrayList<>();
        File[] files = directory.listFiles((ignored, name) -> name.endsWith(SUFFIX));
        if (files == null) return entries;
        for (File file : files) {
            String name = file.getName();
            String id = name.substring(0, name.length() - SUFFIX.length());
            try (DataInputStream input = open(file)) {
                entries.add(readHeader(input, id));
            } catch (IOException ignored) {
                // An unreadable entry should not block the rest of the library.
            }
        }
        entries.sort(Comparator.comparingLong(Entry::time).reversed());
        return entries;
    }

    Entry save(String name, MeshData mesh) throws IOException {
        return save(new Entry(UUID.randomUUID().toString(), name, System.currentTimeMillis(),
                mesh.vertices(), mesh.faces(), false), mesh);
    }

    Entry savePcScan(RemoteStore.Completed scan, MeshData mesh) throws IOException {
        long time = scan.created() > 0 ? scan.created() : System.currentTimeMillis();
        return save(new Entry(scan.localId(), scan.name(), time, mesh.vertices(), mesh.faces(), true), mesh);
    }

    private Entry save(Entry entry, MeshData mesh) throws IOException {
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("Could not create scan library");
        }
        File temporary = File.createTempFile("scan-", ".part", directory);
        try {
            try (FileOutputStream stream = new FileOutputStream(temporary);
                 DataOutputStream out = new DataOutputStream(new BufferedOutputStream(stream))) {
                out.writeInt(entry.pcScan() ? PC_MAGIC : MAGIC);
                out.writeUTF(entry.name());
                out.writeLong(entry.time());
                out.writeInt(entry.vertices());
                out.writeInt(entry.faces());
                for (float position : mesh.positions) out.writeFloat(position);
                for (int rgb : mesh.colors) out.writeInt(rgb);
                for (int index : mesh.triangles) out.writeInt(index);
                out.flush();
                stream.getFD().sync();
            }
            if (!temporary.renameTo(file(entry.id()))) throw new IOException("Could not commit scan");
            return entry;
        } finally {
            if (temporary.exists()) temporary.delete();
        }
    }

    Entry entry(String id) throws IOException {
        try (DataInputStream in = open(file(id))) {
            return readHeader(in, id);
        }
    }

    MeshData load(String id) throws IOException {
        try (DataInputStream in = open(file(id))) {
            Entry entry = readHeader(in, id);
            float[] positions = new float[entry.vertices() * 3];
            int[] colors = new int[entry.vertices()];
            int[] triangles = new int[entry.faces() * 3];
            for (int i = 0; i < positions.length; i++) {
                positions[i] = in.readFloat();
                if (!Float.isFinite(positions[i])) throw new IOException("Invalid scan coordinates");
            }
            for (int i = 0; i < colors.length; i++) colors[i] = in.readInt();
            for (int i = 0; i < triangles.length; i++) {
                triangles[i] = in.readInt();
                if (triangles[i] < 0 || triangles[i] >= colors.length) {
                    throw new IOException("Invalid scan face");
                }
            }
            return new MeshData(positions, colors, triangles);
        }
    }

    boolean delete(String id) {
        return file(id).delete();
    }

    private File file(String id) {
        return new File(directory, UUID.fromString(id).toString() + SUFFIX);
    }

    private static DataInputStream open(File file) throws IOException {
        return new DataInputStream(new BufferedInputStream(new FileInputStream(file)));
    }

    private static Entry readHeader(DataInputStream in, String id) throws IOException {
        int magic = in.readInt();
        if (magic != MAGIC && magic != PC_MAGIC) throw new IOException("Invalid scan file");
        String name = in.readUTF();
        long time = in.readLong();
        int vertices = in.readInt();
        int faces = in.readInt();
        if (vertices <= 0 || vertices > SparseFusion.MAX_VERTICES
                || faces < 0 || faces > SparseFusion.MAX_FACES) {
            throw new IOException("Invalid scan dimensions");
        }
        return new Entry(id, name, time, vertices, faces, magic == PC_MAGIC);
    }
}
