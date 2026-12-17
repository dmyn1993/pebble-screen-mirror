package com.pebblemirror.companion.capture;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.pebblemirror.companion.protocol.ColorTileRle;
import com.pebblemirror.companion.protocol.WatchProtocol;
import com.pebblemirror.companion.protocol.WatchValue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Verifies that a full emery keyframe fits in one 8K AppMessage and chunks safely. */
public class FrameMessagesTest {
    private static FrameEncoder.TileFrame frame(int tiles, boolean keyframe) {
        List<FrameEncoder.TileRecord> records = new ArrayList<>();
        for (int i = 0; i < tiles; i++) {
            records.add(new FrameEncoder.TileRecord(i, new byte[8]));
        }
        return new FrameEncoder.TileFrame(7, 200, 228, 206, 0, keyframe, false, null, records);
    }

    @Test
    public void fullFrameFitsOneEightKilobyteMessage() {
        List<Map<Integer, WatchValue>> messages =
                WatchProtocol.frameMessages(frame(725, true), 8200);
        assertEquals(1, messages.size());
        Map<Integer, WatchValue> message = messages.get(0);
        assertEquals(0, WatchProtocol.intValue(message, WatchProtocol.KEY_TILE_START, -1));
        assertEquals(725, WatchProtocol.intValue(message, WatchProtocol.KEY_TILE_COUNT, -1));
        assertEquals(WatchProtocol.FRAME_FINAL | WatchProtocol.FRAME_KEYFRAME,
                WatchProtocol.intValue(message, WatchProtocol.KEY_FLAGS, -1));
        assertEquals(7250, message.get(WatchProtocol.KEY_DATA).bytes.length);
    }

    @Test
    public void smallInboxChunksInOrderWithFinalAndKeyframeBits() {
        List<Map<Integer, WatchValue>> messages =
                WatchProtocol.frameMessages(frame(725, true), 3000);
        assertTrue(messages.size() > 1);
        int expectedStart = 0;
        int totalTiles = 0;
        for (int i = 0; i < messages.size(); i++) {
            Map<Integer, WatchValue> message = messages.get(i);
            int start = WatchProtocol.intValue(message, WatchProtocol.KEY_TILE_START, -1);
            int count = WatchProtocol.intValue(message, WatchProtocol.KEY_TILE_COUNT, -1);
            int flags = WatchProtocol.intValue(message, WatchProtocol.KEY_FLAGS, -1);
            assertEquals(expectedStart, start);
            assertEquals(i == 0, (flags & WatchProtocol.FRAME_KEYFRAME) != 0);
            assertEquals(i == messages.size() - 1, (flags & WatchProtocol.FRAME_FINAL) != 0);
            expectedStart += count;
            totalTiles += count;
        }
        assertEquals(725, totalTiles);
    }

    @Test
    public void deltaFrameDoesNotSetKeyframeBit() {
        List<Map<Integer, WatchValue>> messages =
                WatchProtocol.frameMessages(frame(3, false), 8200);
        assertEquals(1, messages.size());
        int flags = WatchProtocol.intValue(messages.get(0), WatchProtocol.KEY_FLAGS, -1);
        assertEquals(WatchProtocol.FRAME_FINAL, flags);
    }

    @Test
    public void colorFrameUsesPackedNibbleTilesPaletteAndChunks() {
        // High-entropy payloads force multiple chunks; verify chunking/order and
        // that every RLE record round-trips back to the original tile bytes.
        List<FrameEncoder.TileRecord> records = new ArrayList<>();
        int seed = 0x1234567;
        for (int i = 0; i < 725; i++) {
            byte[] data = new byte[FrameEncoder.COLOR_TILE_DATA_BYTES];
            for (int j = 0; j < data.length; j++) {
                seed = seed * 1103515245 + 12345;
                data[j] = (byte) (seed >>> 16);
            }
            records.add(new FrameEncoder.TileRecord(i, data));
        }
        byte[] palette = new byte[FrameEncoder.COLOR_PALETTE_SIZE];
        for (int i = 0; i < palette.length; i++) {
            palette[i] = (byte) (0xc0 | i);
        }
        FrameEncoder.TileFrame colorFrame = new FrameEncoder.TileFrame(
                11, 200, 228, 206, 0, true, true, palette, records);

        List<Map<Integer, WatchValue>> messages =
                WatchProtocol.frameMessages(colorFrame, 8200);
        assertTrue(messages.size() > 1);
        assertEquals(WatchProtocol.frameMessageCount(colorFrame, 8200), messages.size());
        int maxData = Math.min(8000, 8200 - 320);
        int expectedStart = 0;
        int totalTiles = 0;
        int encodedBytes = 0;
        for (int m = 0; m < messages.size(); m++) {
            Map<Integer, WatchValue> message = messages.get(m);
            int start = WatchProtocol.intValue(message, WatchProtocol.KEY_TILE_START, -1);
            int count = WatchProtocol.intValue(message, WatchProtocol.KEY_TILE_COUNT, -1);
            int flags = WatchProtocol.intValue(message, WatchProtocol.KEY_FLAGS, -1);
            byte[] data = message.get(WatchProtocol.KEY_DATA).bytes;
            assertEquals(expectedStart, start);
            assertEquals(m == 0, (flags & WatchProtocol.FRAME_KEYFRAME) != 0);
            assertEquals(m == messages.size() - 1, (flags & WatchProtocol.FRAME_FINAL) != 0);
            assertEquals(16, message.get(WatchProtocol.KEY_PALETTE).bytes.length);
            assertTrue(data.length <= maxData);
            encodedBytes += data.length;
            byte[] decoded = new byte[FrameEncoder.COLOR_TILE_DATA_BYTES];
            int off = 0;
            for (int j = 0; j < count; j++) {
                int index = (data[off] & 0xff) | ((data[off + 1] & 0xff) << 8);
                off += 2;
                int consumed = ColorTileRle.decode(data, off, data.length, decoded);
                assertTrue(consumed > 0);
                off += consumed;
                assertEquals(records.get(start + j).index, index);
                assertArrayEquals(records.get(start + j).data, decoded);
            }
            assertEquals(data.length, off);
            expectedStart += count;
            totalTiles += count;
        }
        assertEquals(725, totalTiles);
        assertEquals(WatchProtocol.encodedFrameBytes(colorFrame, 8200), encodedBytes);
    }

    @Test
    public void colorFrameMessagesRoundTripWithPaletteAndNibbles() {
        // Build a real frame: white background with a blue top-left 8x8 tile.
        int width = 200;
        int height = 444;
        int[] pixels = new int[width * height];
        java.util.Arrays.fill(pixels, 0xFFFFFFFF);
        for (int y = 0; y < 8; y++) {
            for (int x = 0; x < 8; x++) {
                pixels[y * width + x] = 0xFF0000FF;
            }
        }
        FrameEncoder encoder = new FrameEncoder();
        FrameEncoder.TileFrame frame = encoder.encode(pixels, width, height,
                200, 228, WatchProtocol.MODE_VIEWPORT, 0, 216, true,
                FrameEncoder.Dither.THRESHOLD, true);

        List<Map<Integer, WatchValue>> messages =
                WatchProtocol.frameMessages(frame, 8200);
        // A nearly-uniform 16-colour frame compresses into one deflate message.
        assertEquals(1, messages.size());
        Map<Integer, WatchValue> message = messages.get(0);
        int flags = WatchProtocol.intValue(message, WatchProtocol.KEY_FLAGS, -1);
        assertEquals(WatchProtocol.FRAME_FINAL | WatchProtocol.FRAME_KEYFRAME
                | WatchProtocol.FRAME_DEFLATE, flags);
        assertEquals(0, WatchProtocol.intValue(
                message, WatchProtocol.KEY_TILE_START, -1));
        assertEquals(725, WatchProtocol.intValue(
                message, WatchProtocol.KEY_TILE_COUNT, -1));
        assertArrayEquals(frame.colorPalette,
                message.get(WatchProtocol.KEY_PALETTE).bytes);
        byte[] compressed = message.get(WatchProtocol.KEY_DATA).bytes;
        assertEquals(WatchProtocol.encodedFrameBytes(frame, 8200), compressed.length);
        assertEquals(1, WatchProtocol.frameMessageCount(frame, 8200));
        assertTrue(compressed.length <= 8200 - 320);

        int rawSize = 725 * FrameEncoder.COLOR_TILE_RECORD_BYTES;
        byte[] raw = inflate(compressed, rawSize);
        assertEquals(rawSize, raw.length);
        byte[] decodedTiles = new byte[rawSize];
        for (int j = 0; j < 725; j++) {
            int off = j * FrameEncoder.COLOR_TILE_RECORD_BYTES;
            int tileIndex = (raw[off] & 0xFF) | ((raw[off + 1] & 0xFF) << 8);
            assertEquals(frame.tiles.get(j).index, tileIndex);
            assertArrayEquals(frame.tiles.get(j).data,
                    java.util.Arrays.copyOfRange(raw, off + 2,
                            off + 2 + FrameEncoder.COLOR_TILE_DATA_BYTES));
            System.arraycopy(raw, off + 2, decodedTiles,
                    tileIndex * FrameEncoder.COLOR_TILE_DATA_BYTES,
                    FrameEncoder.COLOR_TILE_DATA_BYTES);
        }

        int whiteSlot = -1;
        int blueSlot = -1;
        for (int k = 0; k < FrameEncoder.COLOR_PALETTE_SIZE; k++) {
            int entry = frame.colorPalette[k] & 0xFF;
            if (entry == 0xFF) {
                whiteSlot = k;
            } else if (entry == 0xC3) {
                blueSlot = k;
            }
        }
        assertTrue(whiteSlot >= 0);
        assertTrue(blueSlot >= 0);

        // Watchapp decoding: high nibble is the left pixel of each byte.
        for (int p = 0; p < 64; p++) {
            int packed = decodedTiles[p >> 1] & 0xFF;
            int slot = ((p & 1) == 0) ? (packed >> 4) : (packed & 0x0F);
            assertEquals(blueSlot, slot); // tile 0 is blue
        }
        int tile1 = FrameEncoder.COLOR_TILE_DATA_BYTES;
        for (int p = 0; p < 64; p++) {
            int packed = decodedTiles[tile1 + (p >> 1)] & 0xFF;
            int slot = ((p & 1) == 0) ? (packed >> 4) : (packed & 0x0F);
            assertEquals(whiteSlot, slot); // tile 1 is white
        }
    }

    private static byte[] inflate(byte[] compressed, int maxSize) {
        java.util.zip.Inflater inflater = new java.util.zip.Inflater(true);
        byte[] out = new byte[maxSize];
        try {
            inflater.setInput(compressed);
            int n = 0;
            while (!inflater.finished() && n < out.length) {
                int got = inflater.inflate(out, n, out.length - n);
                if (got == 0 && inflater.needsInput()) {
                    break;
                }
                n += got;
            }
            return java.util.Arrays.copyOf(out, n);
        } catch (java.util.zip.DataFormatException e) {
            throw new AssertionError(e);
        } finally {
            inflater.end();
        }
    }

    @Test
    public void deltaFrameChunkStartIsZeroEvenWhenFirstTileIsNotZero() {
        // A delta frame whose first changed tile is somewhere in the middle must
        // still report chunk offset 0: the watchapp treats a non-zero offset as
        // a lost first chunk and would request a fresh keyframe every frame.
        List<FrameEncoder.TileRecord> records = new ArrayList<>();
        records.add(new FrameEncoder.TileRecord(37, new byte[8]));
        records.add(new FrameEncoder.TileRecord(38, new byte[8]));
        FrameEncoder.TileFrame delta = new FrameEncoder.TileFrame(
                9, 200, 228, 206, 0, false, false, null, records);

        List<Map<Integer, WatchValue>> messages =
                WatchProtocol.frameMessages(delta, 8200);
        assertEquals(1, messages.size());
        assertEquals(0, WatchProtocol.intValue(
                messages.get(0), WatchProtocol.KEY_TILE_START, -1));
        assertEquals(2, WatchProtocol.intValue(
                messages.get(0), WatchProtocol.KEY_TILE_COUNT, -1));
    }
}
