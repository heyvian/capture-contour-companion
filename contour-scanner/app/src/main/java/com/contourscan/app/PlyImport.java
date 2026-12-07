package com.contourscan.app;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Imports the polygon mesh or colored point cloud produced by Companion. */
final class PlyImport {
    private static final int MAX_HEADER = 32 * 1024;
    private static final int MAX_ROWS = 40_000_000;
    private static final int PREVIEW_POINTS = 350_000;
    private static final int DEFAULT_COLOR = 0xc8cfc5;

    record Result(MeshData mesh, boolean reduced) {}
    private record Property(String name, Scalar count, Scalar type) {}
    private record Element(String name, int rows, List<Property> properties) {}

    private enum Format { ASCII, LITTLE_ENDIAN, BIG_ENDIAN }

    private enum Scalar {
        I8(1), U8(1), I16(2), U16(2), I32(4), U32(4), F32(4), F64(8);

        final int bytes;

        Scalar(int bytes) { this.bytes = bytes; }

        static Scalar parse(String name) throws IOException {
            return switch (name) {
                case "char", "int8" -> I8;
                case "uchar", "uint8" -> U8;
                case "short", "int16" -> I16;
                case "ushort", "uint16" -> U16;
                case "int", "int32" -> I32;
                case "uint", "uint32" -> U32;
                case "float", "float32" -> F32;
                case "double", "float64" -> F64;
                default -> throw invalid();
            };
        }

        boolean floating() { return this == F32 || this == F64; }
    }

    private final BufferedInputStream input;
    private final PcClient.Cancel cancel;
    private final List<Element> elements = new ArrayList<>();
    private final byte[] skipBuffer = new byte[8192];
    private Format format;
    private int headerBytes;

    private PlyImport(InputStream input, PcClient.Cancel cancel) {
        this.input = new BufferedInputStream(input, 64 * 1024);
        this.cancel = cancel;
    }

    static Result read(InputStream input, PcClient.Cancel cancel) throws IOException {
        return new PlyImport(input, cancel).read();
    }

    private Result read() throws IOException {
        readHeader();
        Element vertices = element("vertex");
        Element faces = element("face");
        if (vertices == null || vertices.rows() == 0) throw invalid();
        int faceCount = faces == null ? 0 : faces.rows();
        boolean reduced = vertices.rows() > SparseFusion.MAX_VERTICES || faceCount > SparseFusion.MAX_FACES;
        int count = reduced ? Math.min(vertices.rows(), PREVIEW_POINTS) : vertices.rows();
        float[] positions = new float[count * 3];
        int[] colors = new int[count];
        Triangles triangles = new Triangles(reduced ? 0 : faceCount);
        for (Element element : elements) {
            if (element == vertices) {
                readVertices(vertices, positions, colors);
                if (reduced) break;
            } else if (element == faces && !reduced) {
                readFaces(faces, vertices.rows(), triangles);
            } else {
                for (int row = 0; row < element.rows(); row++) {
                    check(row);
                    for (Property property : element.properties()) skip(property);
                }
            }
        }
        return new Result(new MeshData(positions, colors, triangles.toArray()), reduced || triangles.tooMany);
    }

    private void readHeader() throws IOException {
        if (!headerLine().equals("ply")) throw invalid();
        Element current = null;
        for (String line; !(line = headerLine()).equals("end_header");) {
            String[] fields = line.split("\\s+");
            switch (fields[0]) {
                case "format" -> {
                    if (format != null || fields.length != 3 || !fields[2].equals("1.0")) throw invalid();
                    format = switch (fields[1]) {
                        case "ascii" -> Format.ASCII;
                        case "binary_little_endian" -> Format.LITTLE_ENDIAN;
                        case "binary_big_endian" -> Format.BIG_ENDIAN;
                        default -> throw invalid();
                    };
                }
                case "element" -> {
                    if (fields.length != 3 || element(fields[1]) != null) throw invalid();
                    current = new Element(fields[1], boundedInt(number(fields[2]), MAX_ROWS), new ArrayList<>());
                    elements.add(current);
                }
                case "property" -> {
                    if (current == null) throw invalid();
                    Property property;
                    if (fields.length == 3) {
                        property = new Property(fields[2], null, Scalar.parse(fields[1]));
                    } else if (fields.length == 5 && fields[1].equals("list")) {
                        Scalar count = Scalar.parse(fields[2]);
                        if (count.floating()) throw invalid();
                        property = new Property(fields[4], count, Scalar.parse(fields[3]));
                    } else throw invalid();
                    current.properties().add(property);
                }
                case "comment", "obj_info", "" -> { }
                default -> throw invalid();
            }
        }
        if (format == null) throw invalid();
        for (Element element : elements) {
            if (element.rows() > 0 && element.properties().isEmpty()) throw invalid();
        }
    }

    private Element element(String name) {
        for (Element element : elements) if (element.name().equals(name)) return element;
        return null;
    }

    private void readVertices(Element vertices, float[] positions, int[] colors) throws IOException {
        int axes = 0;
        int[] channels = new int[vertices.properties().size()];
        for (int index = 0; index < channels.length; index++) {
            Property property = vertices.properties().get(index);
            if (property.count() != null) continue;
            channels[index] = switch (property.name()) {
                case "x" -> 1;
                case "y" -> 2;
                case "z" -> 3;
                case "red", "diffuse_red", "r" -> 4;
                case "green", "diffuse_green", "g" -> 5;
                case "blue", "diffuse_blue", "b" -> 6;
                default -> 0;
            };
            if (channels[index] >= 1 && channels[index] <= 3) axes |= 1 << channels[index];
        }
        if (axes != 14) throw invalid();
        int saved = 0;
        for (int row = 0; row < vertices.rows(); row++) {
            check(row);
            boolean keep = saved < colors.length && row == (long) saved * vertices.rows() / colors.length;
            int rgb = DEFAULT_COLOR;
            for (int index = 0; index < channels.length; index++) {
                Property property = vertices.properties().get(index);
                if (!keep || channels[index] == 0) {
                    skip(property);
                    continue;
                }
                int channel = channels[index];
                double value = readScalar(property.type());
                if (channel <= 3) {
                    if (!Double.isFinite(value) || Math.abs(value) > 100_000_000d) throw invalid();
                    positions[saved * 3 + channel - 1] = (float) value;
                } else {
                    if (property.type().floating() && value >= 0 && value <= 1) value *= 255;
                    int shift = (6 - channel) * 8;
                    int sample = (int) Math.round(Math.max(0, Math.min(255, value)));
                    rgb = (rgb & ~(255 << shift)) | (sample << shift);
                }
            }
            if (keep) colors[saved++] = rgb;
        }
    }

    private void readFaces(Element faces, int vertices, Triangles triangles) throws IOException {
        for (int row = 0; row < faces.rows(); row++) {
            check(row);
            boolean found = false;
            for (Property property : faces.properties()) {
                if (found || property.count() == null || property.type().floating()
                        || !property.name().equals("vertex_indices") && !property.name().equals("vertex_index")) {
                    skip(property);
                    continue;
                }
                int size = boundedInt(readScalar(property.count()), 8192);
                int first = -1;
                int previous = -1;
                for (int i = 0; i < size; i++) {
                    int index = boundedInt(readScalar(property.type()), vertices - 1);
                    if (i == 0) first = index;
                    if (i >= 2 && first != previous && previous != index && first != index) {
                        triangles.add(first, previous, index);
                    }
                    previous = index;
                }
                found = true;
            }
            if (!found) throw invalid();
        }
    }

    private void skip(Property property) throws IOException {
        int count = property.count() == null ? 1 : boundedInt(readScalar(property.count()), 65_536);
        if (format == Format.ASCII) {
            for (int i = 0; i < count; i++) token();
        } else {
            int bytes = count * property.type().bytes;
            while (bytes > 0) {
                int read = input.read(skipBuffer, 0, Math.min(bytes, skipBuffer.length));
                if (read < 0) throw new EOFException("The PC model is incomplete.");
                bytes -= read;
            }
        }
    }

    private double readScalar(Scalar type) throws IOException {
        if (format == Format.ASCII) return number(token());
        long bits = 0;
        for (int index = 0; index < type.bytes; index++) {
            int shift = (format == Format.LITTLE_ENDIAN ? index : type.bytes - index - 1) * 8;
            bits |= (long) nextByte() << shift;
        }
        return switch (type) {
            case I8 -> (byte) bits;
            case I16 -> (short) bits;
            case I32 -> (int) bits;
            case F32 -> Float.intBitsToFloat((int) bits);
            case F64 -> Double.longBitsToDouble(bits);
            default -> bits;
        };
    }

    private String headerLine() throws IOException {
        StringBuilder line = new StringBuilder();
        for (int value; (value = nextByte()) != '\n';) {
            if (++headerBytes > MAX_HEADER) throw invalid();
            line.append((char) value);
        }
        if (++headerBytes > MAX_HEADER) throw invalid();
        return line.toString().trim();
    }

    private String token() throws IOException {
        int value;
        do { value = nextByte(); } while (value <= 32);
        StringBuilder token = new StringBuilder();
        do {
            if (token.length() >= 80) throw invalid();
            token.append((char) value);
            value = input.read();
        } while (value > 32);
        return token.toString();
    }

    private int nextByte() throws IOException {
        int value = input.read();
        if (value < 0) throw new EOFException("The PC model is incomplete.");
        return value;
    }

    private void check(int row) throws IOException {
        if (cancel != null && row % 512 == 0) cancel.check();
    }

    private static double number(String token) throws IOException {
        try {
            return Double.parseDouble(token);
        } catch (NumberFormatException error) {
            throw invalid();
        }
    }

    private static int boundedInt(double value, int max) throws IOException {
        if (value < 0 || value > max || value != (int) value) throw invalid();
        return (int) value;
    }

    private static IOException invalid() {
        return new IOException("The PC returned an unreadable PLY model.");
    }

    private static final class Triangles {
        private static final int LIMIT = SparseFusion.MAX_FACES * 3;
        private int[] values;
        private int size;
        private boolean tooMany;

        Triangles(int faces) { values = new int[faces * 3]; }

        void add(int a, int b, int c) {
            if (size >= LIMIT) { tooMany = true; return; }
            if (size >= values.length) values = Arrays.copyOf(values, Math.min(LIMIT, Math.max(6, values.length * 2)));
            values[size++] = a;
            values[size++] = b;
            values[size++] = c;
        }

        int[] toArray() {
            if (tooMany) return new int[0];
            return size == values.length ? values : Arrays.copyOf(values, size);
        }
    }
}
