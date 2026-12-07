package com.contourscan.app;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

final class MeshExport {
    enum Format {
        GLB("glb", "model/gltf-binary"),
        PLY("ply", "application/octet-stream");

        final String extension;
        final String mime;

        Format(String extension, String mime) {
            this.extension = extension;
            this.mime = mime;
        }
    }

    static void write(OutputStream target, MeshData mesh, Format format, boolean metric) throws IOException {
        if (mesh.vertices() == 0) throw new IOException("The scan is empty");
        DataOutputStream out = new DataOutputStream(new BufferedOutputStream(target));
        if (format == Format.GLB) writeGlb(out, mesh);
        else writePly(out, mesh, metric);
        out.flush();
    }

    private static void writeGlb(DataOutputStream out, MeshData mesh) throws IOException {
        boolean hasFaces = mesh.faces() > 0;
        int positionBytes = mesh.positions.length * Float.BYTES;
        int normalBytes = hasFaces ? positionBytes : 0;
        int colorBytes = mesh.vertices() * 4;
        int indexBytes = mesh.triangles.length * Integer.BYTES;
        int binBytes = positionBytes + normalBytes + colorBytes + indexBytes;
        String views = view(0, positionBytes, 34962) + ","
                + view(positionBytes + normalBytes, colorBytes, 34962);
        String accessors = accessor(0, 5126, mesh.vertices(), "VEC3",
                ",\"min\":" + vector(mesh.min) + ",\"max\":" + vector(mesh.max)) + ","
                + accessor(1, 5121, mesh.vertices(), "VEC4", ",\"normalized\":true");
        String attributes = "\"POSITION\":0,\"COLOR_0\":1";
        String draw = ",\"mode\":0";
        if (hasFaces) {
            views += "," + view(positionBytes, normalBytes, 34962)
                    + "," + view(positionBytes + normalBytes + colorBytes, indexBytes, 34963);
            accessors += "," + accessor(2, 5126, mesh.vertices(), "VEC3", "")
                    + "," + accessor(3, 5125, mesh.triangles.length, "SCALAR", "");
            attributes += ",\"NORMAL\":2";
            draw = ",\"indices\":3,\"material\":0";
        }
        String material = hasFaces ? "\"materials\":[{\"doubleSided\":true,\"pbrMetallicRoughness\":"
                + "{\"metallicFactor\":0,\"roughnessFactor\":1}}]," : "";
        String json = "{\"asset\":{\"version\":\"2.0\",\"generator\":\"Contour Scanner\"},"
                + "\"scene\":0,\"scenes\":[{\"nodes\":[0]}],\"nodes\":[{\"mesh\":0}],"
                + "\"meshes\":[{\"primitives\":[{\"attributes\":{" + attributes + "}" + draw + "}]}],"
                + material
                + "\"buffers\":[{\"byteLength\":" + binBytes + "}],"
                + "\"bufferViews\":[" + views + "],\"accessors\":[" + accessors + "]}";
        byte[] encoded = json.getBytes(StandardCharsets.UTF_8);
        int jsonPad = (4 - encoded.length % 4) % 4;
        int jsonBytes = encoded.length + jsonPad;
        littleInt(out, 0x46546c67);
        littleInt(out, 2);
        littleInt(out, 12 + 8 + jsonBytes + 8 + binBytes);
        littleInt(out, jsonBytes);
        littleInt(out, 0x4e4f534a);
        out.write(encoded);
        for (int i = 0; i < jsonPad; i++) out.writeByte(0x20);
        littleInt(out, binBytes);
        littleInt(out, 0x004e4942);
        for (float value : mesh.positions) littleFloat(out, value);
        if (hasFaces) {
            for (float value : mesh.normals()) littleFloat(out, value);
        }
        for (int rgb : mesh.colors) {
            out.writeByte(LINEAR_CHANNEL[rgb >> 16 & 255]);
            out.writeByte(LINEAR_CHANNEL[rgb >> 8 & 255]);
            out.writeByte(LINEAR_CHANNEL[rgb & 255]);
            out.writeByte(255);
        }
        for (int index : mesh.triangles) littleInt(out, index);
    }

    private static void writePly(DataOutputStream out, MeshData mesh, boolean metric) throws IOException {
        String header = "ply\nformat binary_little_endian 1.0\n"
                + (metric ? "comment Coordinates in meters\n" : "comment Coordinates in reconstruction units\n")
                + "element vertex " + mesh.vertices() + "\n"
                + "property float x\nproperty float y\nproperty float z\n"
                + "property uchar red\nproperty uchar green\nproperty uchar blue\n"
                + "element face " + mesh.faces() + "\n"
                + "property list uchar int vertex_indices\nend_header\n";
        out.write(header.getBytes(StandardCharsets.US_ASCII));
        for (int i = 0; i < mesh.vertices(); i++) {
            littleFloat(out, mesh.positions[i * 3]);
            littleFloat(out, mesh.positions[i * 3 + 1]);
            littleFloat(out, mesh.positions[i * 3 + 2]);
            int rgb = mesh.colors[i];
            out.writeByte(rgb >> 16);
            out.writeByte(rgb >> 8);
            out.writeByte(rgb);
        }
        for (int i = 0; i < mesh.triangles.length; i += 3) {
            out.writeByte(3);
            littleInt(out, mesh.triangles[i]);
            littleInt(out, mesh.triangles[i + 1]);
            littleInt(out, mesh.triangles[i + 2]);
        }
    }

    private static String view(int offset, int length, int target) {
        return "{\"buffer\":0,\"byteOffset\":" + offset + ",\"byteLength\":" + length
                + ",\"target\":" + target + "}";
    }

    private static String accessor(int view, int component, int count, String type, String extra) {
        return "{\"bufferView\":" + view + ",\"componentType\":" + component + ",\"count\":" + count
                + ",\"type\":\"" + type + "\"" + extra + "}";
    }

    private static String vector(float[] values) {
        return "[" + values[0] + "," + values[1] + "," + values[2] + "]";
    }

    private static void littleFloat(DataOutputStream out, float value) throws IOException {
        littleInt(out, Float.floatToIntBits(value));
    }

    private static void littleInt(DataOutputStream out, int value) throws IOException {
        out.writeInt(Integer.reverseBytes(value));
    }

    private static final int[] LINEAR_CHANNEL = makeLinearChannel();

    private static int[] makeLinearChannel() {
        int[] channel = new int[256];
        for (int i = 0; i < channel.length; i++) {
            double srgb = i / 255.0;
            double linear = srgb <= 0.04045 ? srgb / 12.92 : Math.pow((srgb + 0.055) / 1.055, 2.4);
            channel[i] = (int) Math.round(linear * 255);
        }
        return channel;
    }
}
