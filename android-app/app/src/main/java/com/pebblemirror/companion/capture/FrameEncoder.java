package com.pebblemirror.companion.capture;

import java.util.ArrayList;
import java.util.List;

/**
 * Converts a watch-scaled phone image into the watch's tile format.
 *
 * <p>Mono mode: 1-bit pixels packed LSB-first, 8x8 tiles (8 data bytes).</p>
 *
 * <p>Colour mode (protocol v3): one 16-colour palette for the whole frame
 * plus per-pixel 4-bit palette indices, 8x8 tiles (32 data bytes). The palette
 * is chosen from the 64 Pebble GColor8 colours when a keyframe is built and is
 * kept for delta frames. A light 8x8 ordered (Bayer) dither smooths gradients
 * without changing palette-exact UI colours; unlike error diffusion it is
 * deterministic, so unchanged tiles stay byte-identical between frames and
 * only genuinely changed tiles are sent.</p>
 *
 * <p>The approach is inspired by OW Camera Remote's 4-bit palette preview
 * (16 colours, Pebble GColor palette, dithering), adapted here to delta tiles
 * so screen mirroring keeps its high frame rate.</p>
 */
public final class FrameEncoder {
    public static final int TILE = 8;
    /** Colours in the frame-wide palette. */
    public static final int COLOR_PALETTE_SIZE = 16;
    /** Colour tile payload: 64 pixels at 4 bits each (high nibble first). */
    public static final int COLOR_TILE_DATA_BYTES = TILE * TILE / 2;
    /** Wire record: uint16 tile index + COLOR_TILE_DATA_BYTES. */
    public static final int COLOR_TILE_RECORD_BYTES = 2 + COLOR_TILE_DATA_BYTES;
    public static final int MONO_TILE_RECORD_BYTES = 2 + TILE;
    /**
     * Ordered-dither strength in 8-bit RGB units. UI-like frames (most pixels
     * close to a palette colour) use the light pattern so text and flat
     * surfaces stay clean; photo/gradient frames (many pixels far from the
     * palette) use the strong pattern to smooth banding.
     */
    private static final int DITHER_SPREAD_LIGHT = 16;
    private static final int DITHER_SPREAD_STRONG = 48;
    private static final int DITHER_FAR_DISTANCE = 50;
    private static final int[] BAYER_LIGHT = buildBayerOffsets(TILE, DITHER_SPREAD_LIGHT);
    private static final int[] BAYER_STRONG = buildBayerOffsets(TILE, DITHER_SPREAD_STRONG);

    public enum Dither {
        ATKINSON,
        THRESHOLD
    }

    public static final class TileRecord {
        public final int index;
        /** 8 mask bytes in mono mode, 32 packed 4-bit pixel bytes in colour mode. */
        public final byte[] data;

        TileRecord(int index, byte[] data) {
            this.index = index;
            this.data = data;
        }
    }

    public static final class TileFrame {
        public final int frameId;
        public final int width;
        public final int height;
        public final int maxOffset;
        public final int mode;
        public final boolean keyframe;
        /** True when {@link TileRecord#data} holds packed 4-bit colour pixels. */
        public final boolean colorMode;
        /** 16 GColor8 palette bytes for colour frames, null for mono frames. */
        public final byte[] colorPalette;
        public final List<TileRecord> tiles;

        TileFrame(int frameId, int width, int height, int maxOffset, int mode,
                  boolean keyframe, boolean colorMode, byte[] colorPalette,
                  List<TileRecord> tiles) {
            this.frameId = frameId;
            this.width = width;
            this.height = height;
            this.maxOffset = maxOffset;
            this.mode = mode;
            this.keyframe = keyframe;
            this.colorMode = colorMode;
            this.colorPalette = colorPalette;
            this.tiles = tiles;
        }
    }

    private byte[] previous;
    private byte[] previousBits;
    private byte[] previousColorTiles;
    private byte[] currentColorPalette;
    /** Dither pattern chosen with the current palette; kept stable across deltas. */
    private int[] currentDitherOffsets;
    private int lastWidth;
    private int lastHeight;
    private int lastMode;
    private int lastOffset;
    private int nextFrameId = 1;
    /** Minimum spacing between automatic (content-change) keyframes. */
    long autoKeyframeMinIntervalMs = 600;
    private long lastKeyframeMs;

    public void reset() {
        previous = null;
        previousBits = null;
        previousColorTiles = null;
        currentColorPalette = null;
        currentDitherOffsets = null;
        lastWidth = 0;
        lastHeight = 0;
        lastMode = -1;
        lastOffset = -1;
        lastKeyframeMs = 0;
    }

    public TileFrame encode(int[] argb, int srcWidth, int srcHeight,
                            int watchWidth, int watchHeight,
                            int mode, int offset, int maxOffset,
                            boolean forceKeyframe, Dither dither) {
        return encode(argb, srcWidth, srcHeight, watchWidth, watchHeight,
                mode, offset, maxOffset, forceKeyframe, dither, false);
    }

    public TileFrame encode(int[] argb, int srcWidth, int srcHeight,
                            int watchWidth, int watchHeight,
                            int mode, int offset, int maxOffset,
                            boolean forceKeyframe, Dither dither, boolean colorMode) {
        if (argb == null || srcWidth <= 0 || srcHeight <= 0
                || watchWidth <= 0 || watchHeight <= 0) {
            return new TileFrame(0, watchWidth, watchHeight, maxOffset,
                    mode, false, colorMode, null, new ArrayList<>());
        }
        if (colorMode) {
            return encodeColor(argb, srcWidth, srcHeight, watchWidth, watchHeight,
                    mode, offset, maxOffset, forceKeyframe);
        }
        return encodeMono(argb, srcWidth, srcHeight, watchWidth, watchHeight,
                mode, offset, maxOffset, forceKeyframe, dither);
    }

    // ------------------------------------------------------------------
    // Mono path (unchanged wire format)
    // ------------------------------------------------------------------

    private TileFrame encodeMono(int[] argb, int srcWidth, int srcHeight,
                                 int width, int height, int mode, int offset,
                                 int maxOffset, boolean forceKeyframe, Dither dither) {
        int[] gray = new int[width * height];
        fillGray(argb, srcWidth, srcHeight, width, height, mode, offset, gray);

        boolean geometryChanged = width != lastWidth || height != lastHeight
                || mode != lastMode || offset != lastOffset;
        boolean hysteresis = !geometryChanged && previousBits != null
                && previousBits.length == width * height;
        if (dither == Dither.THRESHOLD) {
            if (hysteresis) {
                thresholdWithHysteresis(gray, previousBits);
            } else {
                threshold(gray);
            }
        } else {
            quantize(gray);
            atkinson(gray, width, height);
        }

        int stride = (width + TILE - 1) / TILE;
        byte[] canvas = new byte[stride * height];
        byte[] currentBits = new byte[width * height];
        for (int y = 0; y < height; y++) {
            int row = y * width;
            int base = y * stride;
            for (int x = 0; x < width; x++) {
                if (gray[row + x] >= 128) {
                    canvas[base + (x >> 3)] |= (byte) (1 << (x & 7));
                    currentBits[row + x] = 1;
                }
            }
        }

        boolean keyframe = forceKeyframe || previous == null
                || previous.length != canvas.length || geometryChanged;
        int tilesX = (width + TILE - 1) / TILE;
        int tilesY = (height + TILE - 1) / TILE;
        int totalTiles = tilesX * tilesY;
        List<TileRecord> changed = new ArrayList<>();

        if (!keyframe) {
            for (int ty = 0; ty < tilesY; ty++) {
                for (int tx = 0; tx < tilesX; tx++) {
                    byte[] data = new byte[TILE];
                    boolean differs = false;
                    for (int r = 0; r < TILE; r++) {
                        int y = ty * TILE + r;
                        if (y >= height) {
                            break;
                        }
                        int pos = y * stride + tx;
                        byte value = canvas[pos];
                        data[r] = value;
                        if (previous[pos] != value) {
                            differs = true;
                        }
                    }
                    if (differs) {
                        changed.add(new TileRecord(ty * tilesX + tx, data));
                    }
                }
            }
            if (changed.size() * 5 > totalTiles * 3) {
                keyframe = true;
                changed.clear();
            }
        }

        if (keyframe) {
            changed = new ArrayList<>(totalTiles);
            for (int ty = 0; ty < tilesY; ty++) {
                for (int tx = 0; tx < tilesX; tx++) {
                    byte[] data = new byte[TILE];
                    for (int r = 0; r < TILE; r++) {
                        int y = ty * TILE + r;
                        if (y >= height) {
                            break;
                        }
                        data[r] = canvas[y * stride + tx];
                    }
                    changed.add(new TileRecord(ty * tilesX + tx, data));
                }
            }
        }

        previous = canvas;
        previousBits = currentBits;
        lastWidth = width;
        lastHeight = height;
        lastMode = mode;
        lastOffset = offset;
        int frameId = changed.isEmpty() ? 0 : nextFrameId();
        return new TileFrame(frameId, width, height, maxOffset, mode,
                keyframe, false, null, changed);
    }

    // ------------------------------------------------------------------
    // Colour path: 16-colour global palette, 4-bit pixels, ordered dithering
    // ------------------------------------------------------------------

    private TileFrame encodeColor(int[] argb, int srcWidth, int srcHeight,
                                  int width, int height, int mode, int offset,
                                  int maxOffset, boolean forceKeyframe) {
        int[] pixels = new int[width * height];
        fillColorPixels(argb, srcWidth, srcHeight, width, height, mode, offset, pixels);

        boolean geometryChanged = width != lastWidth || height != lastHeight
                || mode != lastMode || offset != lastOffset;
        int tilesX = (width + TILE - 1) / TILE;
        int tilesY = (height + TILE - 1) / TILE;
        int totalTiles = tilesX * tilesY;
        int tileDataSize = totalTiles * COLOR_TILE_DATA_BYTES;
        long nowMs = System.currentTimeMillis();
        boolean keyframe = forceKeyframe || previousColorTiles == null
                || previousColorTiles.length != tileDataSize || geometryChanged
                || currentColorPalette == null;

        // Dither strength is tied to the palette: it is chosen when the palette
        // is (re)selected and reused by delta frames. Recomputing it per frame
        // made the pattern flip when the "far pixel" fraction hovered around the
        // threshold, which changed most tiles at once and triggered keyframes.
        byte[] palette = keyframe ? selectColorPalette(pixels) : currentColorPalette;
        int[] ditherOffsets = keyframe ? chooseDitherOffsets(pixels, palette)
                : currentDitherOffsets;
        if (ditherOffsets == null) {
            ditherOffsets = chooseDitherOffsets(pixels, palette);
        }
        byte[] colorTiles = new byte[tileDataSize];
        quantizeColorFrame(pixels, width, height, tilesX, palette, ditherOffsets, colorTiles);

        List<TileRecord> changed = new ArrayList<>();
        if (!keyframe) {
            for (int i = 0; i < totalTiles; i++) {
                int off = i * COLOR_TILE_DATA_BYTES;
                boolean differs = false;
                for (int j = 0; j < COLOR_TILE_DATA_BYTES; j++) {
                    if (previousColorTiles[off + j] != colorTiles[off + j]) {
                        differs = true;
                        break;
                    }
                }
                if (differs) {
                    byte[] data = new byte[COLOR_TILE_DATA_BYTES];
                    System.arraycopy(colorTiles, off, data, 0, COLOR_TILE_DATA_BYTES);
                    changed.add(new TileRecord(i, data));
                }
            }
            // Only near-full-screen changes (>=85% of tiles) become keyframes,
            // and at most one such automatic keyframe per interval. Video /
            // transition frames can change nearly every tile; without the rate
            // limit each one rebuilt the whole palette and cost 2-3 chunks.
            // Forced keyframes (start/pan/mode/request) bypass this.
            if (changed.size() * 20 > totalTiles * 17
                    && nowMs - lastKeyframeMs >= autoKeyframeMinIntervalMs) {
                keyframe = true;
                palette = selectColorPalette(pixels);
                ditherOffsets = chooseDitherOffsets(pixels, palette);
                quantizeColorFrame(pixels, width, height, tilesX, palette, ditherOffsets, colorTiles);
                changed.clear();
            }
        }
        if (keyframe) {
            changed = new ArrayList<>(totalTiles);
            for (int i = 0; i < totalTiles; i++) {
                byte[] data = new byte[COLOR_TILE_DATA_BYTES];
                System.arraycopy(colorTiles, i * COLOR_TILE_DATA_BYTES, data, 0,
                        COLOR_TILE_DATA_BYTES);
                changed.add(new TileRecord(i, data));
            }
        }

        if (keyframe) {
            lastKeyframeMs = nowMs;
        }
        previousColorTiles = colorTiles;
        currentColorPalette = palette;
        currentDitherOffsets = ditherOffsets;
        lastWidth = width;
        lastHeight = height;
        lastMode = mode;
        lastOffset = offset;
        // Empty delta frames are not transmitted; don't consume a frame ID so
        // the watch can validate delta frames as strictly lastCompleted+1.
        int frameId = changed.isEmpty() ? 0 : nextFrameId();
        return new TileFrame(frameId, width, height, maxOffset, mode,
                keyframe, true, palette, changed);
    }

    /**
     * Picks the 16 most frequent colours of the frame from the 64 GColor8
     * values. Unused slots stay black. Frequency selection is stable for a
     * static screen, and recomputing only on keyframes avoids palette flicker.
     */
    private static byte[] selectColorPalette(int[] pixels) {
        int[] histogram = new int[64];
        for (int color : pixels) {
            histogram[pebbleColorIndex(color)]++;
        }
        byte[] palette = new byte[COLOR_PALETTE_SIZE];
        java.util.Arrays.fill(palette, (byte) 0xc0); // GColorBlack
        for (int slot = 0; slot < COLOR_PALETTE_SIZE; slot++) {
            int best = -1;
            int bestCount = 0;
            for (int i = 0; i < 64; i++) {
                if (histogram[i] > bestCount) {
                    bestCount = histogram[i];
                    best = i;
                }
            }
            if (best < 0 || bestCount == 0) {
                break;
            }
            palette[slot] = (byte) (0xc0 | best);
            histogram[best] = -1;
        }
        return palette;
    }

    /** Nearest exact Pebble colour in the 64-colour (2 bits per channel) gamut. */
    private static int pebbleColorIndex(int color) {
        int r = (color >> 16) & 0xff;
        int g = (color >> 8) & 0xff;
        int b = color & 0xff;
        int r2 = Math.min(3, (r + 42) / 85);
        int g2 = Math.min(3, (g + 42) / 85);
        int b2 = Math.min(3, (b + 42) / 85);
        return (r2 << 4) | (g2 << 2) | b2;
    }

    /**
     * Picks the light or strong ordered-dither pattern for this frame by
     * counting how many pixels are far from every colour in the palette.
     */
    private static int[] chooseDitherOffsets(int[] pixels, byte[] palette) {
        int[] pr = new int[COLOR_PALETTE_SIZE];
        int[] pg = new int[COLOR_PALETTE_SIZE];
        int[] pb = new int[COLOR_PALETTE_SIZE];
        for (int k = 0; k < COLOR_PALETTE_SIZE; k++) {
            int value = palette[k] & 0xff;
            pr[k] = ((value >> 4) & 0x03) * 85;
            pg[k] = ((value >> 2) & 0x03) * 85;
            pb[k] = (value & 0x03) * 85;
        }
        int far = 0;
        int farLimit = DITHER_FAR_DISTANCE * DITHER_FAR_DISTANCE;
        for (int color : pixels) {
            int r = (color >> 16) & 0xff;
            int g = (color >> 8) & 0xff;
            int b = color & 0xff;
            int best = Integer.MAX_VALUE;
            for (int k = 0; k < COLOR_PALETTE_SIZE; k++) {
                int dr = r - pr[k];
                int dg = g - pg[k];
                int db = b - pb[k];
                int distance = dr * dr + dg * dg + db * db;
                if (distance < best) {
                    best = distance;
                }
            }
            if (best > farLimit) {
                far++;
            }
        }
        // More than 20% of pixels far from the palette => picture/gradient frame.
        return (far * 5 > pixels.length) ? BAYER_STRONG : BAYER_LIGHT;
    }

    /**
     * Maps every pixel to a 4-bit palette index with the chosen ordered dither
     * and packs 8x8 tiles (two pixels per byte, first pixel in the high nibble).
     */
    private static void quantizeColorFrame(int[] pixels, int width, int height,
                                           int tilesX, byte[] palette,
                                           int[] bayerOffsets, byte[] out) {
        java.util.Arrays.fill(out, (byte) 0);
        int[] pr = new int[COLOR_PALETTE_SIZE];
        int[] pg = new int[COLOR_PALETTE_SIZE];
        int[] pb = new int[COLOR_PALETTE_SIZE];
        for (int k = 0; k < COLOR_PALETTE_SIZE; k++) {
            int value = palette[k] & 0xff;
            pr[k] = ((value >> 4) & 0x03) * 85;
            pg[k] = ((value >> 2) & 0x03) * 85;
            pb[k] = (value & 0x03) * 85;
        }
        int rowTileBytes = tilesX * COLOR_TILE_DATA_BYTES;
        for (int y = 0; y < height; y++) {
            int row = y * width;
            int ty = y >> 3;
            int bayerRow = (y & 7) << 3;
            for (int x = 0; x < width; x++) {
                int color = pixels[row + x];
                int r = (color >> 16) & 0xff;
                int g = (color >> 8) & 0xff;
                int b = color & 0xff;
                int delta = bayerOffsets[bayerRow | (x & 7)];
                r = clampChannel(r + delta);
                g = clampChannel(g + delta);
                b = clampChannel(b + delta);

                int best = 0;
                int bestDistance = Integer.MAX_VALUE;
                for (int k = 0; k < COLOR_PALETTE_SIZE; k++) {
                    int dr = r - pr[k];
                    int dg = g - pg[k];
                    int db = b - pb[k];
                    int distance = dr * dr + dg * dg + db * db;
                    if (distance < bestDistance) {
                        bestDistance = distance;
                        best = k;
                    }
                }

                int tileIndex = ty * tilesX + (x >> 3);
                int pixelInTile = ((y & 7) << 3) | (x & 7);
                int target = tileIndex * COLOR_TILE_DATA_BYTES + (pixelInTile >> 1);
                if ((pixelInTile & 1) == 0) {
                    out[target] |= (byte) (best << 4);
                } else {
                    out[target] |= (byte) best;
                }
            }
        }
    }

    private static int clampChannel(int value) {
        return value < 0 ? 0 : (value > 255 ? 255 : value);
    }

    /** Builds an n x n Bayer threshold matrix normalised to [-spread/2, spread/2). */
    private static int[] buildBayerOffsets(int size, int spread) {
        int[] matrix = {0};
        int n = 1;
        while (n < size) {
            int nextSize = n * 2;
            int[] next = new int[nextSize * nextSize];
            for (int y = 0; y < n; y++) {
                for (int x = 0; x < n; x++) {
                    int value = matrix[y * n + x] * 4;
                    next[y * nextSize + x] = value;
                    next[y * nextSize + x + n] = value + 2;
                    next[(y + n) * nextSize + x] = value + 3;
                    next[(y + n) * nextSize + x + n] = value + 1;
                }
            }
            matrix = next;
            n = nextSize;
        }
        int[] offsets = new int[size * size];
        for (int i = 0; i < offsets.length; i++) {
            offsets[i] = (matrix[i] * spread) / (size * size) - spread / 2;
        }
        return offsets;
    }

    private int nextFrameId() {
        int frameId = nextFrameId;
        nextFrameId = (nextFrameId + 1) & 0xffff;
        if (nextFrameId == 0) {
            nextFrameId = 1;
        }
        return frameId;
    }

    // ------------------------------------------------------------------
    // Image sampling
    // ------------------------------------------------------------------

    private static void fillGray(int[] argb, int srcWidth, int srcHeight,
                                 int width, int height, int mode, int offset,
                                 int[] gray) {
        if (mode == com.pebblemirror.companion.protocol.WatchProtocol.MODE_FIT) {
            int x0 = (width - srcWidth) / 2;
            int y0 = (height - srcHeight) / 2;
            for (int y = 0; y < height; y++) {
                int sy = y - y0;
                int row = y * width;
                if (sy < 0 || sy >= srcHeight) {
                    continue;
                }
                for (int x = 0; x < width; x++) {
                    int sx = x - x0;
                    if (sx < 0 || sx >= srcWidth) {
                        continue;
                    }
                    gray[row + x] = luminance(argb[sy * srcWidth + sx]);
                }
            }
        } else {
            int clampOffset = Math.max(0, offset);
            for (int y = 0; y < height; y++) {
                int sy = clampOffset + y;
                int row = y * width;
                if (sy < 0 || sy >= srcHeight) {
                    continue;
                }
                int srcRow = sy * srcWidth;
                for (int x = 0; x < width; x++) {
                    int sx = srcWidth == width ? x
                            : (int) ((long) x * srcWidth / width);
                    if (sx < 0 || sx >= srcWidth) {
                        continue;
                    }
                    gray[row + x] = luminance(argb[srcRow + sx]);
                }
            }
        }
    }

    private static void fillColorPixels(int[] argb, int srcWidth, int srcHeight,
                                        int width, int height, int mode, int offset,
                                        int[] pixels) {
        if (mode == com.pebblemirror.companion.protocol.WatchProtocol.MODE_FIT) {
            int x0 = (width - srcWidth) / 2;
            int y0 = (height - srcHeight) / 2;
            for (int y = 0; y < height; y++) {
                int sy = y - y0;
                int row = y * width;
                if (sy < 0 || sy >= srcHeight) {
                    continue;
                }
                for (int x = 0; x < width; x++) {
                    int sx = x - x0;
                    if (sx < 0 || sx >= srcWidth) {
                        continue;
                    }
                    pixels[row + x] = argb[sy * srcWidth + sx] & 0xffffff;
                }
            }
        } else {
            int clampOffset = Math.max(0, offset);
            for (int y = 0; y < height; y++) {
                int sy = clampOffset + y;
                int row = y * width;
                if (sy < 0 || sy >= srcHeight) {
                    continue;
                }
                int srcRow = sy * srcWidth;
                for (int x = 0; x < width; x++) {
                    int sx = srcWidth == width ? x
                            : (int) ((long) x * srcWidth / width);
                    if (sx < 0 || sx >= srcWidth) {
                        continue;
                    }
                    pixels[row + x] = argb[srcRow + sx] & 0xffffff;
                }
            }
        }
    }

    private static int luminance(int color) {
        int r = (color >> 16) & 0xff;
        int g = (color >> 8) & 0xff;
        int b = color & 0xff;
        return (r * 299 + g * 587 + b * 114) / 1000;
    }

    private static void threshold(int[] gray) {
        for (int i = 0; i < gray.length; i++) {
            gray[i] = gray[i] >= 128 ? 255 : 0;
        }
    }

    private static void thresholdWithHysteresis(int[] gray, byte[] previousBits) {
        final int highEnter = 134;
        final int lowEnter = 122;
        for (int i = 0; i < gray.length; i++) {
            int value = gray[i];
            if (previousBits[i] != 0) {
                gray[i] = value >= lowEnter ? 255 : 0;
            } else {
                gray[i] = value >= highEnter ? 255 : 0;
            }
        }
    }

    private static void quantize(int[] gray) {
        for (int i = 0; i < gray.length; i++) {
            gray[i] = (gray[i] + 4) & 0xf8;
        }
    }

    private static void atkinson(int[] gray, int width, int height) {
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int i = y * width + x;
                int old = gray[i];
                int value = old >= 128 ? 255 : 0;
                gray[i] = value;
                int error = (old - value) / 8;
                if (error == 0) {
                    continue;
                }
                add(gray, width, height, x + 1, y, error);
                add(gray, width, height, x + 2, y, error);
                add(gray, width, height, x - 1, y + 1, error);
                add(gray, width, height, x, y + 1, error);
                add(gray, width, height, x + 1, y + 1, error);
                add(gray, width, height, x, y + 2, error);
            }
        }
    }

    private static void add(int[] gray, int width, int height, int x, int y, int error) {
        if (x < 0 || x >= width || y < 0 || y >= height) {
            return;
        }
        int i = y * width + x;
        int value = gray[i] + error;
        if (value < 0) {
            value = 0;
        } else if (value > 255) {
            value = 255;
        }
        gray[i] = value;
    }
}
