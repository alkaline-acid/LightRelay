package net.lightrelay.qr;

import com.google.zxing.*;
import com.google.zxing.common.*;
import com.google.zxing.qrcode.QRCodeReader;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.Decoder;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;
import com.google.zxing.qrcode.detector.Detector;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;

final class Optical {
    private static final Map<EncodeHintType, Object> ENCODE = new EnumMap<>(EncodeHintType.class);
    private static final Map<DecodeHintType, Object> DECODE = new EnumMap<>(DecodeHintType.class);

    static {
        DECODE.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        DECODE.put(DecodeHintType.CHARACTER_SET, StandardCharsets.ISO_8859_1.name());
        ENCODE.put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M);
        ENCODE.put(EncodeHintType.QR_VERSION, 17);
        ENCODE.put(EncodeHintType.MARGIN, 4);
    }

    static final class Pixels {
        final int size;
        final int[] argb;

        Pixels(int size) {
            this.size = size;
            argb = new int[size * size];
            Arrays.fill(argb, 0xffffffff);
        }
    }

    static Pixels encode(byte[]... layers) throws WriterException {
        return encode(-1, layers);
    }

    static Pixels encode(int mask, byte[]... layers) throws WriterException {
        return encode(false, mask, layers);
    }

    static Pixels encodeDense(int mask, byte[]... layers) throws WriterException {
        return encode(true, mask, layers);
    }

    private static Pixels encode(boolean dense, int mask, byte[][] layers) throws WriterException {
        boolean compact = layers.length == 1 && layers[0].length < Protocol.MAX_PACKET;
        Map<EncodeHintType, Object> hints = new EnumMap<>(ENCODE);
        // Keep the repeated manifest easy to pick up at longer distances.
        if (compact) hints.remove(EncodeHintType.QR_VERSION);
        if (dense) hints.put(EncodeHintType.QR_VERSION, 25);
        if (mask >= 0) hints.put(EncodeHintType.QR_MASK_PATTERN, mask);
        int[] channel = layers.length == 1
            ? new int[] {0x00ffffff}
            : new int[] {0x00ff0000, 0x0000ff00, 0x000000ff};
        Pixels image = null;
        for (int i = 0; i < layers.length; i++) {
            BitMatrix code = new QRCodeWriter().encode(
                new String(layers[i], StandardCharsets.ISO_8859_1), BarcodeFormat.QR_CODE, 1, 1, hints);
            if (image == null) image = new Pixels(code.getWidth());
            for (int y = 0; y < image.size; y++) {
                for (int x = 0; x < image.size; x++) {
                    if (code.get(x, y)) image.argb[y * image.size + x] &= ~channel[i];
                }
            }
        }
        return image;
    }

    static List<Protocol.Packet> scan(byte[] nv21, int width, int height) {
        return new Receiver().scan(nv21, width, height);
    }

    private static final class Grid {
        final int side;
        final PerspectiveTransform transform;

        Grid(int side, PerspectiveTransform transform) {
            this.side = side;
            this.transform = transform;
        }
    }

    static final class Receiver {
        private int lastWidth, lastHeight;
        private Grid lastGrid;

        List<Protocol.Packet> scan(byte[] nv21, int width, int height) {
            if (nv21 == null || width < 2 || height < 2 || (width & 1) != 0 || (height & 1) != 0
                || (long) width * height * 3 / 2 > nv21.length) return Collections.emptyList();
            if (width != lastWidth || height != lastHeight) {
                lastGrid = null;
                lastWidth = width;
                lastHeight = height;
            }
            int left = width / 16 & ~1, top = height / 16 & ~1;
            int boxW = width - 2 * left, boxH = height - 2 * top;
            LuminanceSource luma = new PlanarYUVLuminanceSource(nv21, width, height, left, top, boxW, boxH, false);
            List<Protocol.Packet> packets = new ArrayList<>(3);
            if (looksColor(nv21, width, height)) {
                if (lastGrid != null) {
                    decodeShared(nv21, width, height, left, top, lastGrid, packets, false);
                    if (packets.size() == 3) return packets;
                }

                Grid grid = findGrid(luma);
                if (grid == null) {
                    // One plane can provide more distinct finder patterns than the composite luma.
                    byte[] red = colorPlane(nv21, width, height, left, top, boxW, boxH, 0);
                    grid = findGrid(new PlanarYUVLuminanceSource(red, boxW, boxH, 0, 0, boxW, boxH, false));
                }
                if (grid != null) {
                    decodeShared(nv21, width, height, left, top, grid, packets, true);
                    if (!packets.isEmpty()) {
                        lastGrid = grid;
                        return packets;
                    }
                }
                for (int channel = 0; channel < 3; channel++) {
                    byte[] plane = colorPlane(nv21, width, height, left, top, boxW, boxH, channel);
                    addDistinct(packets, decode(new PlanarYUVLuminanceSource(
                        plane, boxW, boxH, 0, 0, boxW, boxH, false)));
                }
            }
            if (packets.isEmpty()) {
                Protocol.Packet mono = decode(luma);
                if (mono == null && (left != 0 || top != 0)) {
                    mono = decode(new PlanarYUVLuminanceSource(nv21, width, height, 0, 0, width, height, false));
                }
                addDistinct(packets, mono);
            }
            return packets;
        }
    }

    private static Grid findGrid(LuminanceSource image) {
        Grid grid = findGrid(new HybridBinarizer(image));
        return grid == null ? findGrid(new GlobalHistogramBinarizer(image)) : grid;
    }

    private static Grid findGrid(Binarizer image) {
        try {
            DetectorResult result = new Detector(image.getBlackMatrix()).detect(DECODE);
            int side = result.getBits().getWidth();
            if (side != 85 && side != 117) return null; // QR versions 17 and 25
            ResultPoint[] markers = result.getPoints();
            float center = side - 3.5f;
            ResultPoint bottomLeft = markers[0], topLeft = markers[1], topRight = markers[2];
            float fourthX = topRight.getX() + bottomLeft.getX() - topLeft.getX();
            float fourthY = topRight.getY() + bottomLeft.getY() - topLeft.getY();
            float fourthModule = center;
            if (markers.length == 4) {
                fourthX = markers[3].getX();
                fourthY = markers[3].getY();
                fourthModule -= 3;
            }
            // Use the common finder centers and optional QR alignment point for all color planes.
            PerspectiveTransform transform = PerspectiveTransform.quadrilateralToQuadrilateral(
                3.5f, 3.5f, center, 3.5f, fourthModule, fourthModule, 3.5f, center,
                topLeft.getX(), topLeft.getY(), topRight.getX(), topRight.getY(),
                fourthX, fourthY, bottomLeft.getX(), bottomLeft.getY());
            return new Grid(side, transform);
        } catch (ReaderException ignored) {
            return null;
        }
    }

    private static void decodeShared(byte[] image, int width, int height, int left, int top,
                                     Grid grid, List<Protocol.Packet> packets, boolean useFallback) {
        int side = grid.side;
        int[][] planes = new int[3][side * side];
        float[] row = new float[side * 2];
        for (int y = 0; y < side; y++) {
            for (int x = 0; x < side; x++) {
                row[2 * x] = x + .5f;
                row[2 * x + 1] = y + .5f;
            }
            grid.transform.transformPoints(row);
            for (int x = 0; x < side; x++) {
                float sampleX = row[2 * x] + left;
                float sampleY = row[2 * x + 1] + top;
                if (!(sampleX >= 0 && sampleX < width && sampleY >= 0 && sampleY < height)) return;
                int ix = (int) sampleX, iy = (int) sampleY;
                int chroma = width * height + (iy / 2) * width + (ix & ~1);
                int luma = Math.max(0, (image[iy * width + ix] & 255) - 16) * 298;
                int v = (image[chroma] & 255) - 128, u = (image[chroma + 1] & 255) - 128;
                int index = y * side + x;
                planes[0][index] = luma + 409 * v;
                planes[1][index] = luma - 100 * u - 208 * v;
                planes[2][index] = luma + 516 * u;
            }
        }
        for (int channel = 0; channel < planes.length; channel++) {
            int[] plane = planes[channel];
            int threshold = cutoff(plane, side);
            BitMatrix bits = new BitMatrix(side);
            for (int y = 0; y < side; y++) for (int x = 0; x < side; x++) {
                if (plane[y * side + x] < threshold) bits.set(x, y);
            }
            Protocol.Packet packet = null;
            try {
                packet = readSegments(new Decoder().decode(bits, DECODE).getByteSegments());
            } catch (ReaderException | IOException ignored) {
                // A single plane can still be readable with a different binarizer.
            }
            if (packet == null && useFallback) {
                int boxW = width - 2 * left;
                int boxH = height - 2 * top;
                byte[] fallback = colorPlane(image, width, height, left, top, boxW, boxH, channel);
                packet = decode(new PlanarYUVLuminanceSource(fallback, boxW, boxH, 0, 0, boxW, boxH, false));
            }
            addDistinct(packets, packet);
        }
    }

    private static int cutoff(int[] plane, int side) {
        int dark = 0, light = 0, darkCount = 0, lightCount = 0;
        int edge = side - 7;
        for (int marker = 0; marker < 3; marker++) {
            int left = marker == 1 ? edge : 0;
            int top = marker == 2 ? edge : 0;
            for (int y = 1; y <= 5; y++) for (int x = 1; x <= 5; x++) {
                int value = plane[(top + y) * side + left + x];
                if (x == 1 || x == 5 || y == 1 || y == 5) {
                    light += value;
                    lightCount++;
                } else {
                    dark += value;
                    darkCount++;
                }
            }
        }
        return (dark / darkCount + light / lightCount) / 2;
    }

    private static void addDistinct(List<Protocol.Packet> packets, Protocol.Packet packet) {
        if (packet == null) return;
        for (Protocol.Packet seen : packets) {
            if (seen.id.equals(packet.id) && seen.index == packet.index && seen.parity == packet.parity) return;
        }
        packets.add(packet);
    }

    private static boolean looksColor(byte[] data, int width, int height) {
        int uvBase = width * height;
        int hits = 0;
        for (int y = (height / 4) & ~1; y < height * 3 / 4; y += 8) {
            for (int x = (width / 4) & ~1; x < width * 3 / 4; x += 8) {
                int pos = uvBase + (y / 2) * width + x;
                int v = (data[pos] & 255) - 128;
                int u = (data[pos + 1] & 255) - 128;
                if (Math.abs(u) + Math.abs(v) > 44 && ++hits == 14) return true;
            }
        }
        return false;
    }

    private static byte[] colorPlane(byte[] data, int width, int height,
                                     int left, int top, int boxW, int boxH, int channel) {
        byte[] plane = new byte[boxW * boxH];
        int uvBase = width * height;
        for (int y = 0; y < boxH; y++) {
            int source = (y + top) * width + left;
            int chroma = uvBase + ((y + top) / 2) * width + left;
            for (int x = 0; x < boxW; x++) {
                int pos = chroma + (x & ~1);
                int v = (data[pos] & 255) - 128;
                int u = (data[pos + 1] & 255) - 128;
                int luma = Math.max(0, (data[source + x] & 255) - 16) * 298;
                int value;
                switch (channel) {
                    case 0: value = luma + 409 * v; break;
                    case 1: value = luma - 100 * u - 208 * v; break;
                    default: value = luma + 516 * u; break;
                }
                plane[y * boxW + x] = (byte) Math.max(0, Math.min(255, (value + 128) >> 8));
            }
        }
        return plane;
    }

    static Protocol.Packet decode(LuminanceSource source) {
        Protocol.Packet packet = decode(new HybridBinarizer(source));
        return packet == null ? decode(new GlobalHistogramBinarizer(source)) : packet;
    }

    private static Protocol.Packet decode(Binarizer source) {
        try {
            Result qr = new QRCodeReader().decode(new BinaryBitmap(source), DECODE);
            if (qr.getResultMetadata() == null) return null;
            return readSegments(qr.getResultMetadata().get(ResultMetadataType.BYTE_SEGMENTS));
        } catch (ReaderException | IOException ignored) {
            return null;
        }
    }
    private static Protocol.Packet readSegments(Object segments) throws IOException {
        if (!(segments instanceof Iterable)) return null;
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        for (Object value : (Iterable<?>) segments) {
            if (!(value instanceof byte[])) return null;
            byte[] bytes = (byte[]) value;
            if (raw.size() + bytes.length > Protocol.MAX_FAST_PACKET) return null;
            raw.write(bytes, 0, bytes.length);
        }
        return Protocol.unpack(raw.toByteArray());
    }
}
