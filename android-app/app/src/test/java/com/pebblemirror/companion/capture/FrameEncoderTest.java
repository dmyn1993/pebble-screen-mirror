package com.pebblemirror.companion.capture;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;



import com.pebblemirror.companion.protocol.WatchProtocol;

import org.junit.Test;

import java.util.List;
import java.util.Map;

import com.pebblemirror.companion.protocol.WatchValue;

public class FrameEncoderTest {
    private static int[] solid(int width, int height, int color) {
        int[] pixels = new int[width * height];
        for (int i = 0; i < pixels.length; i++) {
            pixels[i] = color;
        }
        return pixels;
    }

    @Test
    public void viewportUsesLsbFirstTileBits() {
        int[] pixels = solid(200, 444, 0xFFFFFFFF);
        pixels[0] = 0xFF000000;

        FrameEncoder encoder = new FrameEncoder();
        FrameEncoder.TileFrame frame = encoder.encode(pixels, 200, 444,
                200, 228, WatchProtocol.MODE_VIEWPORT, 0, 216, true,
                FrameEncoder.Dither.THRESHOLD);

        assertTrue(frame.keyframe);
        assertEquals(725, frame.tiles.size());
        FrameEncoder.TileRecord first = frame.tiles.get(0);
        assertEquals(0, first.index);
        assertEquals((byte) 0xFE, first.data[0]);
        assertEquals((byte) 0xFF, first.data[1]);
    }

    @Test
    public void unchangedFrameProducesNoTiles() {
        int[] pixels = solid(200, 444, 0xFFFFFFFF);
        FrameEncoder encoder = new FrameEncoder();
        encoder.encode(pixels, 200, 444, 200, 228,
                WatchProtocol.MODE_VIEWPORT, 0, 216, true,
                FrameEncoder.Dither.THRESHOLD);

        FrameEncoder.TileFrame second = encoder.encode(pixels, 200, 444,
                200, 228, WatchProtocol.MODE_VIEWPORT, 0, 216, false,
                FrameEncoder.Dither.THRESHOLD);
        assertFalse(second.keyframe);
        assertTrue(second.tiles.isEmpty());
    }

    @Test
    public void changedTileIsSentAsDelta() {
        int[] pixels = solid(200, 444, 0xFFFFFFFF);
        FrameEncoder encoder = new FrameEncoder();
        encoder.encode(pixels, 200, 444, 200, 228,
                WatchProtocol.MODE_VIEWPORT, 0, 216, true,
                FrameEncoder.Dither.THRESHOLD);

        pixels[5] = 0xFF000000;
        FrameEncoder.TileFrame delta = encoder.encode(pixels, 200, 444,
                200, 228, WatchProtocol.MODE_VIEWPORT, 0, 216, false,
                FrameEncoder.Dither.THRESHOLD);

        assertFalse(delta.keyframe);
        assertEquals(1, delta.tiles.size());
        assertEquals(0, delta.tiles.get(0).index);
        assertEquals((byte) 0xDF, delta.tiles.get(0).data[0]);
    }

    @Test
    public void thresholdHysteresisIgnoresSmallLuminanceNoise() {
        int width = 200;
        int height = 444;
        int[] pixels = solid(width, height, 0xFFC8C8C8); // 200: white
        FrameEncoder encoder = new FrameEncoder();
        encoder.encode(pixels, width, height, 200, 228,
                WatchProtocol.MODE_VIEWPORT, 0, 216, true,
                FrameEncoder.Dither.THRESHOLD);

        // Lossy capture noise around the old value must not flip the pixel.
        pixels[0] = 0xFFC2C2C2; // 194
        pixels[1] = 0xFFCDCDCD; // 205
        FrameEncoder.TileFrame noisy = encoder.encode(pixels, width, height,
                200, 228, WatchProtocol.MODE_VIEWPORT, 0, 216, false,
                FrameEncoder.Dither.THRESHOLD);
        assertFalse(noisy.keyframe);
        assertTrue(noisy.tiles.isEmpty());
    }

    @Test
    public void thresholdHysteresisStillTracksRealChange() {
        int width = 200;
        int height = 444;
        int[] pixels = solid(width, height, 0xFFC8C8C8); // 200: white
        FrameEncoder encoder = new FrameEncoder();
        encoder.encode(pixels, width, height, 200, 228,
                WatchProtocol.MODE_VIEWPORT, 0, 216, true,
                FrameEncoder.Dither.THRESHOLD);

        pixels[0] = 0xFF646464; // 100: below the 122 low threshold
        FrameEncoder.TileFrame changed = encoder.encode(pixels, width, height,
                200, 228, WatchProtocol.MODE_VIEWPORT, 0, 216, false,
                FrameEncoder.Dither.THRESHOLD);
        assertFalse(changed.keyframe);
        assertEquals(1, changed.tiles.size());
        assertEquals(0, changed.tiles.get(0).index);
        assertEquals((byte) 0xFE, changed.tiles.get(0).data[0]);
    }

    @Test
    public void colorModeUsesSixteenColourPaletteAndFourBitTiles() {
        int width = 200;
        int height = 444;
        int[] pixels = solid(width, height, 0xFFFFFFFF); // white
        // Top-left 8x8 tile is a saturated blue block; rest is white.
        for (int y = 0; y < 8; y++) {
            for (int x = 0; x < 8; x++) {
                pixels[y * width + x] = 0xFF0000FF;
            }
        }
        FrameEncoder encoder = new FrameEncoder();
        FrameEncoder.TileFrame frame = encoder.encode(pixels, width, height,
                200, 228, WatchProtocol.MODE_VIEWPORT, 0, 216, true,
                FrameEncoder.Dither.THRESHOLD, true);

        assertTrue(frame.keyframe);
        assertTrue(frame.colorMode);
        assertEquals(725, frame.tiles.size());
        assertEquals(FrameEncoder.COLOR_PALETTE_SIZE, frame.colorPalette.length);
        // White is the dominant colour (slot 0) and blue the next (slot 1).
        assertEquals((byte) 0xff, frame.colorPalette[0]);
        boolean hasBlue = false;
        for (byte entry : frame.colorPalette) {
            if ((entry & 0x03) == 0x03 && (entry & 0x30) == 0) {
                hasBlue = true;
            }
        }
        assertTrue(hasBlue);

        FrameEncoder.TileRecord first = frame.tiles.get(0);
        assertEquals(FrameEncoder.COLOR_TILE_DATA_BYTES, first.data.length);
        // Blue is palette slot 1: every nibble of the blue tile is 1.
        assertEquals((byte) 0x11, first.data[0]);
        assertEquals((byte) 0x11, first.data[31]);
        FrameEncoder.TileRecord whiteTile = frame.tiles.get(1);
        assertEquals((byte) 0x00, whiteTile.data[0]);
        assertEquals((byte) 0x00, whiteTile.data[31]);

        FrameEncoder.TileFrame unchanged = encoder.encode(pixels, width, height,
                200, 228, WatchProtocol.MODE_VIEWPORT, 0, 216, false,
                FrameEncoder.Dither.THRESHOLD, true);
        assertFalse(unchanged.keyframe);
        assertTrue(unchanged.tiles.isEmpty());
        assertEquals(FrameEncoder.COLOR_PALETTE_SIZE, unchanged.colorPalette.length);

        // Repaint the blue tile red: the palette is unchanged for deltas, so
        // only that tile's indices change and its bytes differ.
        for (int y = 0; y < 8; y++) {
            for (int x = 0; x < 8; x++) {
                pixels[y * width + x] = 0xFFFF0000;
            }
        }
        FrameEncoder.TileFrame red = encoder.encode(pixels, width, height,
                200, 228, WatchProtocol.MODE_VIEWPORT, 0, 216, false,
                FrameEncoder.Dither.THRESHOLD, true);
        assertFalse(red.keyframe);
        assertEquals(1, red.tiles.size());
        assertEquals(0, red.tiles.get(0).index);
        assertFalse(java.util.Arrays.equals(first.data, red.tiles.get(0).data));
        assertEquals(FrameEncoder.COLOR_PALETTE_SIZE, red.colorPalette.length);
    }

    @Test
    public void fullScreenColourChangeBecomesKeyframeWithNewPalette() {
        int width = 200;
        int height = 444;
        int[] pixels = solid(width, height, 0xFF0000FF); // blue
        FrameEncoder encoder = new FrameEncoder();
        FrameEncoder.TileFrame first = encoder.encode(pixels, width, height,
                200, 228, WatchProtocol.MODE_VIEWPORT, 0, 216, true,
                FrameEncoder.Dither.THRESHOLD, true);
        assertTrue(first.keyframe);
        assertEquals((byte) 0xc3, first.colorPalette[0]); // blue (0,0,255) = 0xC3

        // Whole visible screen turns red: nearly all tiles differ, so the
        // encoder emits a keyframe and selects a new palette for the new content.
        java.util.Arrays.fill(pixels, 0xFFFF0000);
        encoder.autoKeyframeMinIntervalMs = 0; // test the threshold itself
        FrameEncoder.TileFrame second = encoder.encode(pixels, width, height,
                200, 228, WatchProtocol.MODE_VIEWPORT, 0, 216, false,
                FrameEncoder.Dither.THRESHOLD, true);
        assertTrue(second.keyframe);
        assertEquals(725, second.tiles.size());
        assertEquals((byte) 0xf0, second.colorPalette[0]); // red (255,0,0) = 0xF0
    }

    @Test
    public void partialColourChangeBelowThresholdStaysDelta() {
        int width = 200;
        int height = 444;
        int tilesX = (200 + 7) / 8;
        int[] pixels = solid(width, height, 0xFFFFFFFF);
        FrameEncoder encoder = new FrameEncoder();
        FrameEncoder.TileFrame first = encoder.encode(pixels, width, height,
                200, 228, WatchProtocol.MODE_VIEWPORT, 0, 216, true,
                FrameEncoder.Dither.THRESHOLD, true);
        assertTrue(first.keyframe);
        encoder.autoKeyframeMinIntervalMs = 0;

        java.util.Arrays.fill(pixels, 0xFFFFFFFF);
        paintTiles(pixels, width, tilesX, 0, 580, 0xFF000000); // 80% of 725 tiles
        FrameEncoder.TileFrame partial = encoder.encode(pixels, width, height,
                200, 228, WatchProtocol.MODE_VIEWPORT, 0, 216, false,
                FrameEncoder.Dither.THRESHOLD, true);
        assertFalse(partial.keyframe);
        assertEquals(580, partial.tiles.size());

        // Flip 617 of 725 tiles relative to the previous frame: >85% changed
        // becomes a palette-refreshing keyframe. (Colours quantise through the
        // old palette on deltas, so flip to already-known black/white.)
        paintTiles(pixels, width, tilesX, 0, 580, 0xFFFFFFFF);
        paintTiles(pixels, width, tilesX, 580, 617, 0xFF000000);
        FrameEncoder.TileFrame full = encoder.encode(pixels, width, height,
                200, 228, WatchProtocol.MODE_VIEWPORT, 0, 216, false,
                FrameEncoder.Dither.THRESHOLD, true);
        assertTrue(full.keyframe);
        assertEquals(725, full.tiles.size());
    }

    private static void paintTiles(int[] pixels, int width, int tilesX,
                                   int fromTile, int toTile, int color) {
        for (int t = fromTile; t < toTile; t++) {
            int tx = t % tilesX;
            int ty = t / tilesX;
            for (int y = ty * 8; y < Math.min(ty * 8 + 8, 228); y++) {
                for (int x = tx * 8; x < Math.min(tx * 8 + 8, 200); x++) {
                    pixels[y * width + x] = color;
                }
            }
        }
    }

    @Test
    public void rapidFullScreenChangesAreRateLimited() {
        int width = 200;
        int height = 444;
        int[] pixels = solid(width, height, 0xFFFFFFFF);
        FrameEncoder encoder = new FrameEncoder(); // default 600 ms interval
        FrameEncoder.TileFrame first = encoder.encode(pixels, width, height,
                200, 228, WatchProtocol.MODE_VIEWPORT, 0, 216, true,
                FrameEncoder.Dither.THRESHOLD, true);
        assertTrue(first.keyframe);

        // Full-screen change immediately afterwards: palette is reused and the
        // frame goes out as deltas instead of a second keyframe (video case).
        java.util.Arrays.fill(pixels, 0xFFFF0000);
        FrameEncoder.TileFrame second = encoder.encode(pixels, width, height,
                200, 228, WatchProtocol.MODE_VIEWPORT, 0, 216, false,
                FrameEncoder.Dither.THRESHOLD, true);
        assertFalse(second.keyframe);
        assertEquals(725, second.tiles.size());
        assertArrayEquals(first.colorPalette, second.colorPalette);

        // Once the interval has elapsed, another full change becomes a keyframe.
        encoder.autoKeyframeMinIntervalMs = 0;
        java.util.Arrays.fill(pixels, 0xFFFFFFFF);
        FrameEncoder.TileFrame third = encoder.encode(pixels, width, height,
                200, 228, WatchProtocol.MODE_VIEWPORT, 0, 216, false,
                FrameEncoder.Dither.THRESHOLD, true);
        assertTrue(third.keyframe);
        assertEquals(725, third.tiles.size());
    }

    @Test
    public void emptyDeltaDoesNotConsumeFrameId() {
        int width = 200;
        int height = 444;
        int[] pixels = solid(width, height, 0xFFFFFFFF);
        FrameEncoder encoder = new FrameEncoder();
        FrameEncoder.TileFrame first = encoder.encode(pixels, width, height,
                200, 228, WatchProtocol.MODE_VIEWPORT, 0, 216, true,
                FrameEncoder.Dither.THRESHOLD, true);
        assertTrue(first.keyframe);
        assertTrue(first.frameId > 0);

        FrameEncoder.TileFrame idle = encoder.encode(pixels, width, height,
                200, 228, WatchProtocol.MODE_VIEWPORT, 0, 216, false,
                FrameEncoder.Dither.THRESHOLD, true);
        assertTrue(idle.tiles.isEmpty());
        assertEquals(0, idle.frameId);

        // The next transmitted delta must be first.frameId + 1 so the watch can
        // validate frame ordering and detect gaps.
        for (int y = 0; y < 8; y++) {
            for (int x = 0; x < 8; x++) {
                pixels[y * width + x] = 0xFF0000FF;
            }
        }
        FrameEncoder.TileFrame delta = encoder.encode(pixels, width, height,
                200, 228, WatchProtocol.MODE_VIEWPORT, 0, 216, false,
                FrameEncoder.Dither.THRESHOLD, true);
        assertFalse(delta.keyframe);
        assertEquals(1, delta.tiles.size());
        assertEquals(first.frameId + 1, delta.frameId);
    }

    @Test
    public void fitModeLetterboxes() {
        int[] pixels = solid(100, 100, 0xFFFFFFFF);
        FrameEncoder encoder = new FrameEncoder();
        FrameEncoder.TileFrame frame = encoder.encode(pixels, 100, 100,
                200, 228, WatchProtocol.MODE_FIT, 0, 0, true,
                FrameEncoder.Dither.THRESHOLD);

        assertEquals(0, frame.tiles.get(0).data[0] & 0xff);
        int centerTile = 14 * 25 + 12;
        for (FrameEncoder.TileRecord record : frame.tiles) {
            if (record.index == centerTile) {
                for (byte value : record.data) {
                    assertEquals((byte) 0xFF, value);
                }
                return;
            }
        }
        throw new AssertionError("center tile missing");
    }

    @Test
    public void fullFrameFitsInOneEightKilobyteMessage() {
        int[] pixels = solid(200, 444, 0xFFFFFFFF);
        FrameEncoder encoder = new FrameEncoder();
        FrameEncoder.TileFrame frame = encoder.encode(pixels, 200, 444,
                200, 228, WatchProtocol.MODE_VIEWPORT, 0, 216, true,
                FrameEncoder.Dither.THRESHOLD);

        List<Map<Integer, WatchValue>> messages =
                WatchProtocol.frameMessages(frame, 8192);
        assertEquals(1, messages.size());

        int total = 0;
        for (int i = 0; i < messages.size(); i++) {
            Map<Integer, WatchValue> message = messages.get(i);
            int count = WatchProtocol.intValue(message, WatchProtocol.KEY_TILE_COUNT, 0);
            int flags = WatchProtocol.intValue(message, WatchProtocol.KEY_FLAGS, 0);
            byte[] data = WatchProtocol.bytesValue(message, WatchProtocol.KEY_DATA);
            total += count;
            assertEquals(count * 10, data.length);
            if (i == 0) {
                assertTrue((flags & WatchProtocol.FRAME_KEYFRAME) != 0);
            }
            if (i == messages.size() - 1) {
                assertTrue((flags & WatchProtocol.FRAME_FINAL) != 0);
            }
        }
        assertEquals(725, total);
    }
}
