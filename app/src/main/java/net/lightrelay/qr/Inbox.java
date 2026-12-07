package net.lightrelay.qr;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.BitSet;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;

final class Inbox {
    final File payload;
    private final File state, pending;
    private Protocol.Header header;
    private BitSet received = new BitSet();
    private int count, unsaved;
    private long savedAt;
    private boolean verified;
    private RandomAccessFile output;
    private final ArrayDeque<Protocol.Packet> beforeHeader = new ArrayDeque<>();
    private final LinkedHashMap<Integer, Protocol.Packet> repairs = new LinkedHashMap<>();

    Inbox(File directory) {
        payload = new File(directory, "receiving.bin");
        state = new File(directory, "receiving.state");
        pending = new File(directory, "receiving.next");
        pending.delete();
        try (DataInputStream stream = new DataInputStream(new FileInputStream(state))) {
            int length = stream.readUnsignedShort();
            if (length > Protocol.MAX_PACKET) throw new IOException();
            byte[] raw = new byte[length];
            stream.readFully(raw);
            header = Protocol.unpack(raw).header();
            int bitBytes = stream.readInt();
            if (bitBytes < 0 || bitBytes > (header.count + 7) / 8) throw new IOException();
            byte[] bits = new byte[bitBytes];
            stream.readFully(bits);
            received = BitSet.valueOf(bits);
            if (received.length() > header.count || !payload.isFile() || payload.length() != header.size)
                throw new IOException();
            count = received.cardinality();
            if (count == header.count) verify();
        } catch (IOException e) {
            clear();
        }
    }

    synchronized Protocol.Header header() { return header; }
    synchronized int count() { return count; }
    synchronized boolean verified() { return verified; }

    synchronized long bytes() {
        if (header == null || header.count == 0) return 0;
        long bytes = (long) count * Protocol.CHUNK;
        int last = header.count - 1;
        if (received.get(last)) bytes -= Protocol.CHUNK - header.chunkBytes(last);
        return bytes;
    }

    synchronized boolean accept(Protocol.Packet packet) throws IOException {
        if (header == null) {
            if (packet.index != -1) {
                if (beforeHeader.size() == 128) beforeHeader.removeFirst();
                beforeHeader.addLast(packet);
                return false;
            }
            Protocol.Header incoming = packet.header();
            if (payload.getParentFile().getUsableSpace() < incoming.size + 1024 * 1024)
                throw new IOException("接收设备存储空间不足");
            try (RandomAccessFile initial = new RandomAccessFile(payload, "rw")) {
                initial.setLength(incoming.size);
                initial.getFD().sync();
            }
            header = incoming;
            unsaved = 1;
            checkpoint();
            if (header.count == 0) verify();
            while (!beforeHeader.isEmpty()) {
                Protocol.Packet earlier = beforeHeader.removeFirst();
                if (header.id.equals(earlier.id) && !verified) accept(earlier);
            }
            return true;
        }
        if (verified || !header.id.equals(packet.id)) return false;
        if (count == header.count) {
            if (unsaved > 0) checkpoint();
            verify();
            return true;
        }
        if (packet.index < 0 || packet.index >= header.count) return false;
        int groupWidth = Protocol.FAST_STRIDE * Protocol.FAST_GROUP;
        int groupStart = packet.index / groupWidth * groupWidth;
        boolean changed = false;
        if (packet.parity) {
            if (packet.index % groupWidth >= Protocol.FAST_STRIDE || packet.index % 2 != 0) return false;
            repairs.put(packet.index, packet);
            if (repairs.size() > 96) repairs.remove(repairs.keySet().iterator().next());
        } else changed = acceptData(packet);
        for (int lane = groupStart; lane < groupStart + Protocol.FAST_STRIDE; lane += 2) {
            Protocol.Packet parity = repairs.get(lane);
            if (parity != null && recover(parity)) {
                changed = true;
                repairs.remove(lane);
            }
        }
        if (!changed) return false;
        if (count == header.count) {
            checkpoint();
            verify();
        } else if (unsaved >= 192 || System.currentTimeMillis() - savedAt >= 1800) {
            checkpoint();
        }
        return true;
    }

    private boolean acceptData(Protocol.Packet packet) throws IOException {
        int bytes = header.chunkBytes(packet.index);
        if (packet.data.length == bytes) return writeBlock(packet.index, packet.data, 0);
        if (packet.index + 1 >= header.count || bytes != Protocol.CHUNK
            || packet.data.length != bytes + header.chunkBytes(packet.index + 1)) return false;
        boolean first = writeBlock(packet.index, packet.data, 0);
        return writeBlock(packet.index + 1, packet.data, Protocol.CHUNK) || first;
    }

    private boolean writeBlock(int index, byte[] bytes, int offset) throws IOException {
        if (received.get(index)) return false;
        if (output == null) output = new RandomAccessFile(payload, "rw");
        output.seek((long) index * Protocol.CHUNK);
        output.write(bytes, offset, header.chunkBytes(index));
        received.set(index);
        count++;
        unsaved++;
        return true;
    }

    private boolean recover(Protocol.Packet packet) throws IOException {
        int perGroup = Protocol.FAST_STRIDE * Protocol.FAST_GROUP;
        if (packet.index % perGroup >= Protocol.FAST_STRIDE) return false;
        int limit = Math.min(header.count, packet.index + perGroup);
        int missing = -1;
        for (int tile = packet.index; tile < limit; tile += Protocol.FAST_STRIDE) {
            int end = Math.min(tile + Protocol.FAST_LANE_CHUNKS, header.count);
            if (received.nextClearBit(tile) < end) {
                if (missing != -1) return false;
                missing = tile;
            }
        }
        if (missing == -1) return false;
        if (output == null) output = new RandomAccessFile(payload, "rw");
        byte[] restored = packet.data.clone();
        byte[] buffer = new byte[Protocol.CHUNK];
        for (int tile = packet.index; tile < limit; tile += Protocol.FAST_STRIDE) {
            if (tile == missing) continue;
            int end = Math.min(tile + Protocol.FAST_LANE_CHUNKS, header.count);
            for (int index = tile; index < end; index++) {
                int length = header.chunkBytes(index);
                output.seek((long) index * Protocol.CHUNK);
                output.readFully(buffer, 0, length);
                int offset = (index - tile) * Protocol.CHUNK;
                for (int i = 0; i < length; i++) restored[offset + i] ^= buffer[i];
            }
        }
        boolean changed = writeBlock(missing, restored, 0);
        if (missing + 1 < header.count) changed |= writeBlock(missing + 1, restored, Protocol.CHUNK);
        return changed;
    }

    private void verify() throws IOException {
        if (!Arrays.equals(Protocol.hash(payload), header.hash)) {
            clear();
            throw new IOException("文件校验失败，请重新扫码");
        }
        verified = true;
    }

    private void checkpoint() throws IOException {
        if (output != null) output.getFD().sync();
        try (FileOutputStream file = new FileOutputStream(pending);
             DataOutputStream stream = new DataOutputStream(file)) {
            byte[] raw = header.packet();
            byte[] bits = received.toByteArray();
            stream.writeShort(raw.length);
            stream.write(raw);
            stream.writeInt(bits.length);
            stream.write(bits);
            stream.flush();
            file.getFD().sync();
        }
        Files.move(pending.toPath(), state.toPath(), StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING);
        unsaved = 0;
        savedAt = System.currentTimeMillis();
    }

    synchronized void pause() throws IOException {
        try {
            if (header != null && unsaved > 0) checkpoint();
        } finally {
            if (output != null) {
                output.close();
                output = null;
            }
        }
    }

    synchronized void clear() {
        try { if (output != null) output.close(); } catch (IOException ignored) {}
        output = null;
        state.delete();
        pending.delete();
        payload.delete();
        header = null;
        beforeHeader.clear();
        repairs.clear();
        received = new BitSet();
        count = 0;
        unsaved = 0;
        verified = false;
    }
}
