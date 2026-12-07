package net.lightrelay.qr;

import java.io.*;

final class Playback implements Closeable {
    enum Mode {
        MONO("黑白", 5, 1, 1), COLOR("兼容彩色", 8, 3, 1), FAST("高速彩色", 12, 3, 2);
        final String label;
        final int fps, lanes, perLane;

        Mode(String label, int fps, int lanes, int perLane) {
            this.label = label;
            this.fps = fps;
            this.lanes = lanes;
            this.perLane = perLane;
        }
    }

    private final RandomAccessFile input;
    private final Protocol.Header header;
    private final Mode mode;
    private final int total;
    private int slot, colorOffset, mask = -1;
    private byte[][] parity;
    private Optical.Pixels manifest;

    Playback(File source, Protocol.Header header, Mode mode) throws IOException {
        input = new RandomAccessFile(source, "r");
        this.header = header;
        this.mode = mode;
        total = loopFrames(header.count, mode);
        if (mode == Mode.FAST) mask = 3;
    }

    static final class Frame {
        final Optical.Pixels pixels;
        final int number, total;
        Frame(Optical.Pixels pixels, int number, int total) {
            this.pixels = pixels;
            this.number = number;
            this.total = total;
        }
    }

    Frame next() throws Exception {
        if (slot >= total) {
            slot = 0;
            colorOffset = (colorOffset + 1) % mode.lanes;
            mask = (mask + 1) % 8;
            manifest = null;
        }

        int groupWidth = Protocol.FAST_GROUP + (mode == Mode.FAST ? 2 : 1);
        int group = slot / groupWidth;
        int position = slot % groupWidth;
        int number = ++slot;
        int first = group * Protocol.FAST_GROUP * mode.lanes * mode.perLane;
        if (position == 0) {
            parity = mode == Mode.FAST ? new byte[mode.lanes][mode.perLane * Protocol.CHUNK] : null;
            if (manifest == null) manifest = Optical.encode(mask, header.packet());
            return new Frame(manifest, number, total);
        }

        int offset = first + (position - 1) * mode.lanes * mode.perLane;
        boolean recovery = mode == Mode.FAST && (position > Protocol.FAST_GROUP || offset >= header.count);
        byte[][] packets = new byte[mode.lanes][];
        byte[] last = null;
        for (int lane = 0; lane < mode.lanes; lane++) {
            int index = offset + lane * mode.perLane;
            if (recovery) {
                last = Protocol.parity(header.id, first + lane * mode.perLane, parity[lane]);
            } else if (index < header.count) {
                byte[] data = read(index);
                last = Protocol.pack(header.id, index, data);
                if (parity != null) for (int i = 0; i < data.length; i++) parity[lane][i] ^= data[i];
            }
            packets[(lane + colorOffset) % mode.lanes] = last;
        }
        Optical.Pixels pixels = mode == Mode.FAST
            ? Optical.encodeDense(mask, packets) : Optical.encode(mask, packets);
        return new Frame(pixels, number, total);
    }

    private byte[] read(int index) throws IOException {
        int chunks = Math.min(mode.perLane, header.count - index);
        int finalIndex = index + chunks - 1;
        byte[] data = new byte[(chunks - 1) * Protocol.CHUNK + header.chunkBytes(finalIndex)];
        input.seek((long) index * Protocol.CHUNK);
        input.readFully(data);
        return data;
    }

    static int loopFrames(int chunks, Mode mode) {
        if (chunks == 0) return 1;
        int perFrame = mode.lanes * mode.perLane;
        int dataFrames = (chunks + perFrame - 1) / perFrame;
        int fullGroups = dataFrames / Protocol.FAST_GROUP;
        int tail = dataFrames % Protocol.FAST_GROUP;
        int recoveryFrames = mode == Mode.FAST ? fullGroups + (tail > 1 ? 1 : 0) : 0;
        return dataFrames + fullGroups + (tail == 0 ? 0 : 1) + recoveryFrames;
    }

    @Override public void close() throws IOException { input.close(); }
}
