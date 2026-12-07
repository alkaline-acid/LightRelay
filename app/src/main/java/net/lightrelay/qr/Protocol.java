package net.lightrelay.qr;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.UUID;
import java.util.zip.CRC32;

final class Protocol {
    static final int CHUNK = 448;
    static final long LIMIT = 128L * 1024 * 1024;
    static final int FILE = 0, TEXT = 1, ARCHIVE = 2, APK = 3, SPLIT = 4;
    private static final int MAGIC = 0x4c525131; // LRQ1
    private static final int BATCH_MAGIC = 0x4c525132; // LRQ2
    private static final int PARITY_MAGIC = 0x4c525032; // LRP2
    static final int FAST_LANES = 3, FAST_LANE_CHUNKS = 2, FAST_GROUP = 12;
    static final int FAST_STRIDE = FAST_LANES * FAST_LANE_CHUNKS;
    private static final int OVERHEAD = 4 + 16 + 4 + 4;
    static final int MAX_PACKET = CHUNK + OVERHEAD;
    static final int MAX_FAST_PACKET = 2 * CHUNK + OVERHEAD;

    static final class Header {
        final UUID id;
        final String name;
        final int kind, count;
        final long size;
        final byte[] hash;

        Header(UUID id, String name, int kind, long size, byte[] hash) {
            this.id = id;
            this.name = safeName(name);
            this.kind = kind;
            this.size = size;
            this.count = (int) ((size + CHUNK - 1) / CHUNK);
            this.hash = hash;
        }

        int chunkBytes(int index) {
            return (int) Math.min(CHUNK, size - (long) index * CHUNK);
        }

        byte[] packet() {
            byte[] utf8 = name.getBytes(StandardCharsets.UTF_8);
            byte[] data = ByteBuffer.allocate(41 + utf8.length)
                .put((byte) kind).putLong(size).put(hash).put(utf8).array();
            return pack(id, -1, data);
        }
    }

    static final class Packet {
        final UUID id;
        final int index;
        final byte[] data;
        final boolean parity;

        Packet(UUID id, int index, byte[] data) {
            this(id, index, data, false);
        }

        Packet(UUID id, int index, byte[] data, boolean parity) {
            this.id = id;
            this.index = index;
            this.parity = parity;
            this.data = data;
        }

        Header header() throws IOException {
            if (parity || index != -1 || data.length < 42 || data.length > 281) throw new IOException();
            ByteBuffer input = ByteBuffer.wrap(data);
            int kind = input.get() & 255;
            long size = input.getLong();
            if (kind > SPLIT || size < 0 || size > LIMIT) throw new IOException();
            byte[] hash = new byte[32];
            input.get(hash);
            String name = new String(data, input.position(), input.remaining(), StandardCharsets.UTF_8);
            return new Header(id, name, kind, size, hash);
        }
    }

    static byte[] pack(UUID id, int index, byte[] data) {
        return wrap(data.length > CHUNK ? BATCH_MAGIC : MAGIC, id, index, data);
    }

    static byte[] parity(UUID id, int index, byte[] data) {
        return wrap(PARITY_MAGIC, id, index, data);
    }

    private static byte[] wrap(int magic, UUID id, int index, byte[] data) {
        ByteBuffer output = ByteBuffer.allocate(OVERHEAD + data.length);
        output.putInt(magic).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits());
        output.putInt(index).put(data);
        CRC32 crc = new CRC32();
        crc.update(output.array(), 0, output.position());
        output.putInt((int) crc.getValue());
        return output.array();
    }

    static Packet unpack(byte[] raw) throws IOException {
        if (raw.length <= OVERHEAD || raw.length > MAX_FAST_PACKET) throw new IOException();
        ByteBuffer input = ByteBuffer.wrap(raw);
        int magic = input.getInt();
        boolean parity = magic == PARITY_MAGIC;
        int length = raw.length - OVERHEAD;
        if (magic == MAGIC) {
            if (length > CHUNK) throw new IOException();
        } else if (magic == BATCH_MAGIC) {
            if (length <= CHUNK) throw new IOException();
        } else if (!parity || length != 2 * CHUNK) throw new IOException();
        CRC32 crc = new CRC32();
        crc.update(raw, 0, raw.length - 4);
        if ((int) crc.getValue() != input.getInt(raw.length - 4)) throw new IOException();
        UUID id = new UUID(input.getLong(), input.getLong());
        int index = input.getInt();
        if (index < -1 || (magic != MAGIC && (index < 0 || index % 2 != 0))) throw new IOException();
        return new Packet(id, index, Arrays.copyOfRange(raw, input.position(), raw.length - 4), parity);
    }

    static byte[] hash(File file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream stream = new BufferedInputStream(new FileInputStream(file))) {
                byte[] buffer = new byte[65536];
                for (int read; (read = stream.read(buffer)) != -1;) digest.update(buffer, 0, read);
            }
            return digest.digest();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    static String safeName(String name) {
        if (name == null) return "received";
        String stripped = name.replaceAll("[\\p{Cc}/\\\\:*?<>|\"]", "_").trim();
        if (stripped.isEmpty() || stripped.equals(".") || stripped.equals("..")) return "received";
        if (stripped.getBytes(StandardCharsets.UTF_8).length <= 240) return stripped;
        int dot = stripped.lastIndexOf('.');
        String extension = dot > 0 && stripped.length() - dot < 12 ? stripped.substring(dot) : "";
        int prefix = prefixLength(stripped);
        return stripped.substring(0, prefix) + extension;
    }

    private static int prefixLength(String name) {
        int end = 0;
        int bytes = 0;
        while (end < name.length()) {
            int point = name.codePointAt(end);
            int width = point < 0x80 ? 1 : point < 0x800 ? 2 : point < 0x10000 ? 3 : 4;
            if (bytes + width > 190) break;
            bytes += width;
            end += Character.charCount(point);
        }
        return end;
    }
}
