package net.lightrelay.qr;

import java.io.*;
import java.nio.file.*;
import java.util.*;

public final class OpticalTest {
    public static void main(String[] args) throws Exception {
        File directory = Files.createTempDirectory("lightrelay-test").toFile();
        try {
            Random random = new Random(42);
            byte[] original = new byte[Protocol.CHUNK * 3 - 13];
            random.nextBytes(original);
            File input = new File(directory, "source.bin");
            Files.write(input.toPath(), original);

            Protocol.Header header = new Protocol.Header(new UUID(random.nextLong(), random.nextLong()), "照片和文档.zip",
                Protocol.ARCHIVE, original.length, Protocol.hash(input));
            byte[][] blocks = new byte[3][];
            for (int i = 0; i < blocks.length; i++) {
                byte[] data = Arrays.copyOfRange(original, i * Protocol.CHUNK,
                    i * Protocol.CHUNK + header.chunkBytes(i));
                blocks[i] = Protocol.pack(header.id, i, data);
            }

            Protocol.Packet manifest = only(Optical.scan(nv21(Optical.encode(header.packet()), 0), 720, 540));
            check(manifest.header().name.equals(header.name), "header or Unicode name");
            runBlackWhite(directory, manifest, blocks, original);
            runColor(directory, manifest, blocks, original);

            Inbox inbox = new Inbox(directory);
            inbox.clear();
            byte[] corrupt = blocks[0].clone();
            corrupt[50] ^= 1;
            try {
                Protocol.unpack(corrupt);
                throw new AssertionError("received a block with an invalid CRC");
            } catch (IOException expected) {}
            runCorruption(directory, manifest, blocks);
            runEmpty(directory, input);
            retryFinalCheckpoint(directory, input);
            loopAfterDroppedFrame(directory, input);
            fastParity(directory, input);
            fastFrameSchedule(directory, input);
            for (int n = 0; n < 300; n++) {
                int mono = Playback.loopFrames(n, Playback.Mode.MONO);
                int color = Playback.loopFrames(n, Playback.Mode.COLOR);
                int fast = Playback.loopFrames(n, Playback.Mode.FAST);
                check(mono >= color && color >= fast && mono >= Math.max(1, n), "frame count");
            }
            System.out.println("PASS: binary QR, 3-channel color QR, NV21 simulation, out-of-order read, "
                + "duplicates, resume, CRC, SHA-256 rejection, empty file, checkpoint retry, dropped-frame recovery, fast parity.");
        } finally {
            for (File file : Objects.requireNonNull(directory.listFiles())) file.delete();
            directory.delete();
        }
    }

    private static void runBlackWhite(File dir, Protocol.Packet manifest, byte[][] blocks, byte[] original)
            throws Exception {
        Inbox inbox = new Inbox(dir);
        check(!inbox.accept(Protocol.unpack(blocks[0])), "data before manifest should wait");
        check(inbox.accept(manifest), "accept manifest");
        for (int i : new int[] {2}) {
            check(inbox.accept(only(Optical.scan(nv21(Optical.encode(blocks[i]), 1), 720, 540))),
                "black and white data");
        }
        check(!inbox.accept(Protocol.unpack(blocks[0])), "ignore duplicate");
        check(!inbox.accept(Protocol.unpack(Protocol.pack(UUID.randomUUID(), 1, new byte[448]))),
            "ignore foreign transfer");
        inbox.pause();
        inbox = new Inbox(dir);
        check(inbox.count() == 2, "restore checkpoints");
        check(inbox.accept(only(Optical.scan(nv21(Optical.encode(blocks[1]), 2), 720, 540))), "last block");
        check(inbox.verified() && Arrays.equals(Files.readAllBytes(inbox.payload.toPath()), original),
            "original bytes");
        inbox.clear();
    }

    private static void runColor(File dir, Protocol.Packet manifest, byte[][] blocks, byte[] original)
            throws Exception {
        for (int condition = 0; condition < 3; condition++) {
            Inbox inbox = new Inbox(dir);
            inbox.accept(manifest);
            Optical.Pixels pixels = Optical.encode(blocks[2], blocks[0], blocks[1]);
            List<Protocol.Packet> decoded = Optical.scan(nv21(pixels, condition), 720, 540);
            check(decoded.size() == 3, "distinct color layers under condition " + condition + ": " + decoded.size());
            for (Protocol.Packet packet : decoded) inbox.accept(packet);
            check(inbox.verified() && Arrays.equals(Files.readAllBytes(inbox.payload.toPath()), original),
                "original bytes from color");
            inbox.pause();
            check(new Inbox(dir).verified(), "completed item persists");
            inbox.clear();
        }
    }

    private static void runCorruption(File dir, Protocol.Packet manifest, byte[][] blocks) throws Exception {
        Inbox inbox = new Inbox(dir);
        inbox.accept(manifest);
        inbox.accept(Protocol.unpack(blocks[0]));
        inbox.accept(Protocol.unpack(blocks[1]));
        Protocol.Packet last = Protocol.unpack(blocks[2]);
        last.data[0] ^= 1;
        try {
            inbox.accept(Protocol.unpack(Protocol.pack(last.id, last.index, last.data)));
            throw new AssertionError("wrong hash accepted");
        } catch (IOException expected) {
            check(!inbox.verified() && inbox.header() == null, "bad content cleared");
        }
    }

    private static void runEmpty(File dir, File file) throws Exception {
        Files.write(file.toPath(), new byte[0]);
        Inbox inbox = new Inbox(dir);
        Protocol.Header empty = new Protocol.Header(UUID.randomUUID(), "空文件.txt",
            Protocol.FILE, 0, Protocol.hash(file));
        inbox.accept(Protocol.unpack(empty.packet()));
        check(inbox.verified() && inbox.payload.length() == 0, "empty file");
        inbox.clear();
    }

    private static void retryFinalCheckpoint(File dir, File file) throws Exception {
        byte[] bytes = {4, 3, 2, 1};
        Files.write(file.toPath(), bytes);
        Protocol.Header header = new Protocol.Header(UUID.randomUUID(), "retry.bin",
            Protocol.FILE, bytes.length, Protocol.hash(file));
        Protocol.Packet data = Protocol.unpack(Protocol.pack(header.id, 0, bytes));
        Inbox inbox = new Inbox(dir);
        inbox.accept(Protocol.unpack(header.packet()));
        File blocked = new File(dir, "receiving.next");
        check(blocked.mkdir(), "simulate failed checkpoint staging");
        try {
            inbox.accept(data);
            throw new AssertionError("expected checkpoint IO error");
        } catch (IOException expected) {
            check(!inbox.verified() && inbox.count() == 1, "temporary checkpoint failure");
        }
        check(blocked.delete(), "restore checkpoint access");
        check(inbox.accept(data) && inbox.verified(), "retry and verify final block");
        inbox.clear();
    }

    private static void loopAfterDroppedFrame(File dir, File file) throws Exception {
        byte[] bytes = new byte[Protocol.CHUNK * 40 - 17];
        new Random(9).nextBytes(bytes);
        Files.write(file.toPath(), bytes);
        Protocol.Header header = new Protocol.Header(new UUID(206, 977), "loop.bin",
            Protocol.FILE, bytes.length, Protocol.hash(file));
        check(Optical.encode(header.packet()).size < Optical.encode(
            Protocol.pack(header.id, 0, Arrays.copyOf(bytes, Protocol.CHUNK))).size, "compact manifest");
        for (Playback.Mode mode : new Playback.Mode[] {Playback.Mode.MONO, Playback.Mode.COLOR}) {
            Inbox inbox = new Inbox(dir);
            try (Playback playback = new Playback(file, header, mode)) {
                int total = Playback.loopFrames(header.count, mode);
                for (int i = 0; i < total; i++) {
                    Playback.Frame frame = playback.next();
                    if (frame.number == 3) continue;
                    for (Protocol.Packet packet : Optical.scan(nv21(frame.pixels, 0), 720, 540)) {
                        inbox.accept(packet);
                    }
                }
                check(!inbox.verified(), "dropped frame remains missing");
                for (int i = 0; i < total && !inbox.verified(); i++) {
                    Playback.Frame frame = playback.next();
                    for (Protocol.Packet packet : Optical.scan(nv21(frame.pixels, 1), 720, 540)) {
                        inbox.accept(packet);
                    }
                }
                check(inbox.verified() && Arrays.equals(bytes, Files.readAllBytes(inbox.payload.toPath())),
                    "next loop restores exact bytes");
            }
            inbox.clear();
        }
    }

    private static void fastParity(File dir, File file) throws Exception {
        byte[] bytes = new byte[Protocol.CHUNK * 83 - 11];
        new Random(139).nextBytes(bytes);
        Files.write(file.toPath(), bytes);
        Protocol.Header header = new Protocol.Header(new UUID(293, 705), "高速模式.bin",
            Protocol.FILE, bytes.length, Protocol.hash(file));
        boolean sawParity = false;
        Inbox inbox = new Inbox(dir);
        try (Playback playback = new Playback(file, header, Playback.Mode.FAST)) {
            int total = Playback.loopFrames(header.count, Playback.Mode.FAST);
            Optical.Receiver decoder = new Optical.Receiver();
            for (int i = 1; i <= total; i++) {
                Playback.Frame frame = playback.next();
                if (i == 3 || i == 17) continue; // One whole color frame in each group.
                List<Protocol.Packet> packets = decoder.scan(nv21(frame.pixels, i % 3), 720, 540);
                for (Protocol.Packet packet : packets) {
                    if (packet.parity) sawParity = true;
                    if (i == 14) inbox.pause(); // Recovery must also work after reopening the data file.
                    inbox.accept(packet);
                }
            }
            check(sawParity, "received parity");
            check(inbox.verified() && inbox.bytes() == bytes.length
                && Arrays.equals(Files.readAllBytes(inbox.payload.toPath()), bytes),
                "fast parity restores exact bytes within one sweep, got " + inbox.count() + " chunks");
        } finally {
            inbox.clear();
        }
    }

    private static void fastFrameSchedule(File dir, File file) throws Exception {
        for (int chunks : new int[] {0, 1, 2, 6, 7, 72, 73, 77, 78, 79, 145}) {
            byte[] bytes = new byte[Math.max(0, chunks * Protocol.CHUNK - 1)];
            Files.write(file.toPath(), bytes);
            Protocol.Header header = new Protocol.Header(new UUID(90, chunks + 4), "test.bin",
                Protocol.FILE, bytes.length, Protocol.hash(file));
            Inbox inbox = new Inbox(dir);
            try (Playback playback = new Playback(file, header, Playback.Mode.FAST)) {
                int frames = Playback.loopFrames(chunks, Playback.Mode.FAST);
                for (int i = 0; i < frames * 3 && !inbox.verified(); i++) {
                    Playback.Frame frame = playback.next();
                    check(frame.number == i % frames + 1, "frame index and count agree");
                    for (Protocol.Packet packet : Optical.scan(nv21(frame.pixels, 0), 720, 540)) {
                        inbox.accept(packet);
                    }
                }
                check(inbox.verified(), "verify file with " + chunks + " chunks");
            } finally {
                inbox.clear();
            }
        }
    }

    private static Protocol.Packet only(List<Protocol.Packet> packets) {
        check(packets.size() == 1, "should read one QR, read " + packets.size());
        return packets.get(0);
    }

    private static void check(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }

    // Approximate a rotated camera buffer using BT.601, 2x2 chroma averaging, and mild channel crosstalk.
    private static byte[] nv21(Optical.Pixels pixels, int condition) {
        int width = 720, height = 540, scale = pixels.size >= 120 ? 4 : 5;
        byte[] data = new byte[width * height * 3 / 2];
        int left = (width - pixels.size * scale) / 2 + condition;
        int top = (height - pixels.size * scale) / 2 - condition;
        for (int y = 0; y < height; y += 2) {
            for (int x = 0; x < width; x += 2) {
                int u = 0, v = 0;
                for (int j = 0; j < 2; j++) for (int i = 0; i < 2; i++) {
                    int localX = x + i - left;
                    int localY = y + j - top;
                    int pixel = 0xffbbbbbb;
                    if (localX >= 0 && localY >= 0 && localX < scale * pixels.size
                        && localY < scale * pixels.size) {
                        int mx = localX / scale;
                        int my = localY / scale;
                        pixel = condition == 2 ? pixels.argb[(pixels.size - 1 - mx) * pixels.size + my]
                            : pixels.argb[my * pixels.size + mx];
                    }
                    int r = (pixel >>> 16) & 255, g = (pixel >>> 8) & 255, b = pixel & 255;
                    int red = (r * 93 + g * 5 + b * 2) / 100;
                    int green = (r * 5 + g * 90 + b * 5) / 100;
                    int blue = (r * 4 + g * 6 + b * 90) / 100;
                    int light = condition == 0 ? 0 : (x - width / 2) / 38;
                    int lum = ((66 * red + 129 * green + 25 * blue + 128) >> 8) + 16 + light;
                    u += ((-38 * red - 74 * green + 112 * blue + 128) >> 8) + 128;
                    v += ((112 * red - 94 * green - 18 * blue + 128) >> 8) + 128;
                    data[(y + j) * width + x + i] = (byte) lum;
                }
                int chroma = width * height + y / 2 * width + x;
                data[chroma] = (byte) (v / 4);
                data[chroma + 1] = (byte) (u / 4);
            }
        }
        return data;
    }
}
