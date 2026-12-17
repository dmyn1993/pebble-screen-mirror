package com.pebblemirror.companion.protocol;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.Deflater;

/**
 * Wire protocol shared by the C watchapp and this companion. Keys are numeric on
 * purpose; the C app uses the same integers directly, so there is no generated
 * message_keys header to keep in sync.
 */
public final class WatchProtocol {
    public static final int KEY_KIND = 1;
    public static final int KEY_SEQ = 2;
    public static final int KEY_FRAME = 3;
    public static final int KEY_TILE_START = 4;
    public static final int KEY_TILE_COUNT = 5;
    public static final int KEY_FLAGS = 6;
    public static final int KEY_DATA = 7;
    public static final int KEY_CMD = 8;
    public static final int KEY_X = 9;
    public static final int KEY_Y = 10;
    public static final int KEY_WIDTH = 11;
    public static final int KEY_HEIGHT = 12;
    public static final int KEY_MAX_OFF = 13;
    public static final int KEY_MODE = 14;
    public static final int KEY_TEXT = 15;
    public static final int KEY_VERSION = 16;
    public static final int KEY_MAX_INBOX = 17;
    public static final int KEY_DURATION = 18;
    public static final int KEY_POINT_COUNT = 19;
    /** Colour frames: 16 GColor8 palette bytes (protocol v3+). */
    public static final int KEY_PALETTE = 20;

    public static final int KIND_CONFIG = 1;
    public static final int KIND_FRAME = 2;
    public static final int KIND_STATUS = 3;

    public static final int KIND_HELLO = 10;
    public static final int KIND_TOUCH = 11;
    public static final int KIND_PAN = 12;
    public static final int KIND_KEY = 13;
    public static final int KIND_REQUEST = 14;
    public static final int KIND_PATH = 15;
    public static final int KIND_MODE = 16;
    public static final int KIND_PREVIEW = 17;
    public static final int KIND_DEBUG = 99;

    public static final int CONFIG_FLAG_MIRRORING = 1;
    public static final int CONFIG_FLAG_COLOR = 1 << 1;
    /**
     * HELLO flag (protocol v3): the watchapp supports the 16-colour 4-bit
     * palette format. Bit 1 was the old v2 6-colour format; new watchapps no
     * longer set it, so older APKs fall back to mono instead of misparsing
     * colour tiles.
     */
    public static final int HELLO_FLAG_COLOR_4BIT = 1 << 2;
    /** Protocol v5: single-message raw-deflate colour frames + RLE fallback. */
    public static final int PROTOCOL_VERSION = 5;

    public static final int FRAME_FINAL = 1;
    public static final int FRAME_KEYFRAME = 1 << 1;
    /**
     * Protocol v5: colour payload is one raw-deflate stream of fixed
     * {@code uint16 index + 32 packed bytes} records. Only used when the whole
     * compressed frame fits in one AppMessage; otherwise the RLE chunk format
     * (v4) is used so a photo keyframe can span several messages.
     */
    public static final int FRAME_DEFLATE = 1 << 2;

    public static final int TOUCH_DOWN = 1;
    public static final int TOUCH_MOVE = 2;
    public static final int TOUCH_UP = 3;
    public static final int TOUCH_TAP = 4;
    public static final int TOUCH_LONG = 5;

    public static final int KEY_BACK = 1;
    public static final int KEY_HOME = 2;
    public static final int KEY_RECENTS = 3;

    public static final int MODE_VIEWPORT = 0;
    public static final int MODE_FIT = 1;

    private WatchProtocol() {
    }

    public static Map<Integer, WatchValue> config(
            int watchWidth, int watchHeight, int maxOffset, int mode,
            boolean mirroring, String statusText) {
        return config(watchWidth, watchHeight, maxOffset, mode, mirroring,
                false, statusText);
    }

    public static Map<Integer, WatchValue> config(
            int watchWidth, int watchHeight, int maxOffset, int mode,
            boolean mirroring, boolean color, String statusText) {
        Map<Integer, WatchValue> map = new HashMap<>();
        map.put(KEY_KIND, WatchValue.uint(1, KIND_CONFIG));
        map.put(KEY_WIDTH, WatchValue.uint(2, watchWidth));
        map.put(KEY_HEIGHT, WatchValue.uint(2, watchHeight));
        map.put(KEY_MAX_OFF, WatchValue.uint(2, maxOffset));
        map.put(KEY_MODE, WatchValue.uint(1, mode));
        int flags = (mirroring ? CONFIG_FLAG_MIRRORING : 0)
                | (color ? CONFIG_FLAG_COLOR : 0);
        map.put(KEY_FLAGS, WatchValue.uint(1, flags));
        map.put(KEY_TEXT, WatchValue.text(truncate(statusText, 80)));
        return map;
    }

    public static Map<Integer, WatchValue> status(boolean mirroring, String statusText) {
        Map<Integer, WatchValue> map = new HashMap<>();
        map.put(KEY_KIND, WatchValue.uint(1, KIND_STATUS));
        map.put(KEY_FLAGS, WatchValue.uint(1, mirroring ? 1 : 0));
        map.put(KEY_TEXT, WatchValue.text(truncate(statusText, 80)));
        return map;
    }

    /** Uncompressed colour records: uint16 tile index + 32 packed 4-bit bytes. */
    private static byte[] colorRawRecords(
            com.pebblemirror.companion.capture.FrameEncoder.TileFrame frame) {
        int total = frame.tiles.size();
        int recordBytes = com.pebblemirror.companion.capture.FrameEncoder.COLOR_TILE_RECORD_BYTES;
        byte[] raw = new byte[total * recordBytes];
        int off = 0;
        for (int i = 0; i < total; i++) {
            com.pebblemirror.companion.capture.FrameEncoder.TileRecord record =
                    frame.tiles.get(i);
            raw[off++] = (byte) (record.index & 0xff);
            raw[off++] = (byte) ((record.index >> 8) & 0xff);
            int payload = Math.min(record.data.length,
                    com.pebblemirror.companion.capture.FrameEncoder.COLOR_TILE_DATA_BYTES);
            System.arraycopy(record.data, 0, raw, off, payload);
            off += com.pebblemirror.companion.capture.FrameEncoder.COLOR_TILE_DATA_BYTES;
        }
        return raw;
    }

    /** Raw-deflate (no zlib header) the fixed colour record stream. */
    private static byte[] deflateColorFrame(
            com.pebblemirror.companion.capture.FrameEncoder.TileFrame frame) {
        byte[] raw = colorRawRecords(frame);
        Deflater deflater = new Deflater(Deflater.BEST_COMPRESSION, true);
        deflater.setInput(raw);
        deflater.finish();
        ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length / 2 + 32);
        byte[] buffer = new byte[4096];
        while (!deflater.finished()) {
            int n = deflater.deflate(buffer);
            if (n > 0) {
                out.write(buffer, 0, n);
            }
        }
        deflater.end();
        return out.toByteArray();
    }

    /**
     * Split a tile frame into AppMessage-sized chunks. Mono records are
     * {@code uint16 index + 8 mask bytes}. Colour records (protocol v4) are
     * variable-length {@code uint16 index + RLE(32 packed 4-bit bytes)}; RLE
     * makes typical UI frames 3-5x smaller so a whole keyframe or scroll delta
     * usually fits in one AppMessage. Colour chunks also carry the frame's
     * 16-byte palette. The watch applies chunks in order.
     */
    public static List<Map<Integer, WatchValue>> frameMessages(
            com.pebblemirror.companion.capture.FrameEncoder.TileFrame frame,
            int maxInboxBytes) {
        List<Map<Integer, WatchValue>> out = new ArrayList<>();
        int total = frame.tiles.size();
        if (total == 0) {
            return out;
        }
        if (frame.colorMode) {
            int maxData = maxChunkDataBytes(maxInboxBytes);
            byte[] compressed = deflateColorFrame(frame);
            if (compressed.length <= maxData) {
                int flags = FRAME_FINAL | FRAME_DEFLATE;
                if (frame.keyframe) {
                    flags |= FRAME_KEYFRAME;
                }
                Map<Integer, WatchValue> map = new HashMap<>();
                map.put(KEY_KIND, WatchValue.uint(1, KIND_FRAME));
                map.put(KEY_FRAME, WatchValue.uint(2, frame.frameId));
                map.put(KEY_TILE_START, WatchValue.uint(2, 0));
                map.put(KEY_TILE_COUNT, WatchValue.uint(2, total));
                map.put(KEY_FLAGS, WatchValue.uint(1, flags));
                if (frame.colorPalette != null) {
                    map.put(KEY_PALETTE, WatchValue.bytes(frame.colorPalette));
                }
                map.put(KEY_DATA, WatchValue.bytes(compressed));
                out.add(map);
                return out;
            }
            List<int[]> chunks = new ArrayList<>(); // {startRecord, count}
            List<byte[]> payloads = new ArrayList<>();
            ByteArrayOutputStream current = new ByteArrayOutputStream();
            int chunkStart = 0;
            int chunkCount = 0;
            for (int i = 0; i < total; i++) {
                com.pebblemirror.companion.capture.FrameEncoder.TileRecord record =
                        frame.tiles.get(i);
                byte[] rle = ColorTileRle.encode(record.data);
                int recordLen = 2 + rle.length;
                if (chunkCount > 0 && current.size() + recordLen > maxData) {
                    chunks.add(new int[]{chunkStart, chunkCount});
                    payloads.add(current.toByteArray());
                    current = new ByteArrayOutputStream();
                    chunkStart = i;
                    chunkCount = 0;
                }
                current.write(record.index & 0xff);
                current.write((record.index >> 8) & 0xff);
                current.write(rle, 0, rle.length);
                chunkCount++;
            }
            if (chunkCount > 0) {
                chunks.add(new int[]{chunkStart, chunkCount});
                payloads.add(current.toByteArray());
            }
            for (int c = 0; c < chunks.size(); c++) {
                int start = chunks.get(c)[0];
                int count = chunks.get(c)[1];
                int flags = (c == chunks.size() - 1 ? FRAME_FINAL : 0);
                if (frame.keyframe && c == 0) {
                    flags |= FRAME_KEYFRAME;
                }
                Map<Integer, WatchValue> map = new HashMap<>();
                map.put(KEY_KIND, WatchValue.uint(1, KIND_FRAME));
                map.put(KEY_FRAME, WatchValue.uint(2, frame.frameId));
                // Chunk offset in tile records inside the frame (0 for the first
                // chunk). The watchapp compares this with 0 to detect a lost
                // first chunk; absolute tile indices are in the records.
                map.put(KEY_TILE_START, WatchValue.uint(2, start));
                map.put(KEY_TILE_COUNT, WatchValue.uint(2, count));
                map.put(KEY_FLAGS, WatchValue.uint(1, flags));
                if (frame.colorPalette != null) {
                    map.put(KEY_PALETTE, WatchValue.bytes(frame.colorPalette));
                }
                map.put(KEY_DATA, WatchValue.bytes(payloads.get(c)));
                out.add(map);
            }
            return out;
        }

        int recordBytes = com.pebblemirror.companion.capture.FrameEncoder.MONO_TILE_RECORD_BYTES;
        int payloadBytes = recordBytes - 2;
        int maxRecords = maxRecordsPerChunk(frame, maxInboxBytes);

        for (int start = 0; start < total; start += maxRecords) {
            int count = Math.min(maxRecords, total - start);
            byte[] data = new byte[count * recordBytes];
            int off = 0;
            for (int i = 0; i < count; i++) {
                com.pebblemirror.companion.capture.FrameEncoder.TileRecord record =
                        frame.tiles.get(start + i);
                data[off++] = (byte) (record.index & 0xff);
                data[off++] = (byte) ((record.index >> 8) & 0xff);
                System.arraycopy(record.data, 0, data, off, payloadBytes);
                off += payloadBytes;
            }

            int flags = (start + count == total ? FRAME_FINAL : 0);
            if (frame.keyframe && start == 0) {
                flags |= FRAME_KEYFRAME;
            }

            Map<Integer, WatchValue> map = new HashMap<>();
            map.put(KEY_KIND, WatchValue.uint(1, KIND_FRAME));
            map.put(KEY_FRAME, WatchValue.uint(2, frame.frameId));
            map.put(KEY_TILE_START, WatchValue.uint(2, start));
            map.put(KEY_TILE_COUNT, WatchValue.uint(2, count));
            map.put(KEY_FLAGS, WatchValue.uint(1, flags));
            map.put(KEY_DATA, WatchValue.bytes(data));
            out.add(map);
        }
        return out;
    }

    /** Number of AppMessage chunks needed to send a frame (for pacing/budgeting). */
    public static int frameMessageCount(
            com.pebblemirror.companion.capture.FrameEncoder.TileFrame frame,
            int maxInboxBytes) {
        int total = frame.tiles.size();
        if (total == 0) {
            return 0;
        }
        if (!frame.colorMode) {
            int maxRecords = maxRecordsPerChunk(frame, maxInboxBytes);
            return (total + maxRecords - 1) / maxRecords;
        }
        int maxData = maxChunkDataBytes(maxInboxBytes);
        if (deflateColorFrame(frame).length <= maxData) {
            return 1;
        }
        int chunks = 0;
        int current = 0;
        for (int i = 0; i < total; i++) {
            int len = 2 + ColorTileRle.encodedLength(frame.tiles.get(i).data);
            if (current > 0 && current + len > maxData) {
                chunks++;
                current = 0;
            }
            current += len;
        }
        if (current > 0) {
            chunks++;
        }
        return chunks;
    }

    /** Total encoded tile-record bytes for a frame (RLE for colour, fixed for mono). */
    public static int encodedFrameBytes(
            com.pebblemirror.companion.capture.FrameEncoder.TileFrame frame,
            int maxInboxBytes) {
        int total = frame.tiles.size();
        if (total == 0) {
            return 0;
        }
        if (!frame.colorMode) {
            return total * com.pebblemirror.companion.capture.FrameEncoder.MONO_TILE_RECORD_BYTES;
        }
        int maxData = maxChunkDataBytes(maxInboxBytes);
        byte[] compressed = deflateColorFrame(frame);
        if (compressed.length <= maxData) {
            return compressed.length;
        }
        long bytes = 0;
        for (int i = 0; i < total; i++) {
            bytes += 2 + ColorTileRle.encodedLength(frame.tiles.get(i).data);
        }
        return (int) Math.min(Integer.MAX_VALUE, bytes);
    }

    private static int maxChunkDataBytes(int maxInboxBytes) {
        return Math.max(64, Math.min(8000, maxInboxBytes - 320));
    }

    private static int maxRecordsPerChunk(
            com.pebblemirror.companion.capture.FrameEncoder.TileFrame frame,
            int maxInboxBytes) {
        int recordBytes = frame.colorMode
                ? com.pebblemirror.companion.capture.FrameEncoder.COLOR_TILE_RECORD_BYTES
                : com.pebblemirror.companion.capture.FrameEncoder.MONO_TILE_RECORD_BYTES;
        int usable = maxChunkDataBytes(maxInboxBytes);
        return Math.max(1, Math.min(725, usable / recordBytes));
    }

    public static int intValue(Map<Integer, WatchValue> map, int key, int fallback) {
        WatchValue value = map.get(key);
        if (value == null || (value.type != WatchValue.TYPE_UINT
                && value.type != WatchValue.TYPE_INT)) {
            return fallback;
        }
        return (int) value.number;
    }

    public static byte[] bytesValue(Map<Integer, WatchValue> map, int key) {
        WatchValue value = map.get(key);
        return value != null && value.type == WatchValue.TYPE_BYTES ? value.bytes : null;
    }

    public static String textValue(Map<Integer, WatchValue> map, int key) {
        WatchValue value = map.get(key);
        return value != null && value.type == WatchValue.TYPE_STRING ? value.text : null;
    }

    private static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max);
    }
}
