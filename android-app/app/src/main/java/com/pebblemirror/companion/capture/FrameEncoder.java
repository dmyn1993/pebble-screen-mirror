package com.pebblemirror.companion.capture;

import java.util.ArrayList;
import java.util.List;

/**
 * Converts a watch-scaled phone image into the watch's tile format.
 *
 * <p>Mono mode: 1-bit pixels packed LSB-first, 8x8 tiles (8 data bytes).</p>
 *
 * <p>Colour mode (8x8 tile, protocol v2): 4-entry GColor8 palette + two bits per
 * pixel. A tile is therefore 20 data bytes: 4 palette bytes followed by 16
 * index bytes (four 2-bit indices per byte, LSB first). This keeps per-pixel
 * colour detail without the coarse 16x16 colour blocks of the first colour
 * prototype.</p>
 */
public final class FrameEncoder {
    public static final int TILE = 8;
    /** Colours per tile. */
    public static final int COLOR_PALETTE = 6;
    /** Colour tile payload: 8 palette bytes + 64 * 3 bits of indices. */
    public static final int COLOR_TILE_DATA_BYTES = COLOR_PALETTE
            + (TILE * TILE * 3 + 7) / 8;
    /** Wire record: uint16 tile index + COLOR_TILE_DATA_BYTES. */
    public static final int COLOR_TILE_RECORD_BYTES = 2 + COLOR_TILE_DATA_BYTES;
    public static final int MONO_TILE_RECORD_BYTES = 2 + TILE;

    public enum Dither {
        ATKINSON,
        THRESHOLD
    }

    public static final class TileRecord {
        public final int index;
        /** 8 bytes in mono mode, 20 bytes in colour mode. */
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
        /** True when {@link TileRecord#data} is a colour palette/index payload. */
        public final boolean colorMode;
        public final List<TileRecord> tiles;

        TileFrame(int frameId, int width, int height, int maxOffset, int mode,
                  boolean keyframe, boolean colorMode, List<TileRecord> tiles) {
            this.frameId = frameId;
            this.width = width;
            this.height = height;
            this.maxOffset = maxOffset;
            this.mode = mode;
            this.keyframe = keyframe;
            this.colorMode = colorMode;
            this.tiles = tiles;
        }
    }

    private byte[] previous;
    private byte[] previousBits;
    private byte[] previousColorTiles;
    private int lastWidth;
    private int lastHeight;
    private int lastMode;
    private int lastOffset;
    private int nextFrameId = 1;

    public void reset() {
        previous = null;
        previousBits = null;
        previousColorTiles = null;
        lastWidth = 0;
        lastHeight = 0;
        lastMode = -1;
        lastOffset = -1;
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
            return new TileFrame(nextFrameId, watchWidth, watchHeight, maxOffset,
                    mode, false, colorMode, new ArrayList<>());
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
        return new TileFrame(nextFrameId(), width, height, maxOffset, mode,
                keyframe, false, changed);
    }

    // ------------------------------------------------------------------
    // Colour path: 4-colour palette + 2-bit per pixel, 8x8 tiles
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
        boolean keyframe = forceKeyframe || previousColorTiles == null
                || previousColorTiles.length != tileDataSize || geometryChanged;

        byte[] colorTiles = new byte[tileDataSize];
        List<TileRecord> changed = new ArrayList<>();
        byte[] tileData = new byte[COLOR_TILE_DATA_BYTES];
        for (int ty = 0; ty < tilesY; ty++) {
            for (int tx = 0; tx < tilesX; tx++) {
                int tileIndex = ty * tilesX + tx;
                encodeColorTile(pixels, width, height, tx * TILE, ty * TILE,
                        tileData);
                int offsetInCanvas = tileIndex * COLOR_TILE_DATA_BYTES;
                boolean differs = false;
                for (int i = 0; i < COLOR_TILE_DATA_BYTES; i++) {
                    byte value = tileData[i];
                    colorTiles[offsetInCanvas + i] = value;
                    if (!keyframe && previousColorTiles[offsetInCanvas + i] != value) {
                        differs = true;
                    }
                }
                if (!keyframe && differs) {
                    byte[] data = new byte[COLOR_TILE_DATA_BYTES];
                    System.arraycopy(colorTiles, offsetInCanvas, data, 0,
                            COLOR_TILE_DATA_BYTES);
                    changed.add(new TileRecord(tileIndex, data));
                }
            }
        }
        if (!keyframe && changed.size() * 5 > totalTiles * 3) {
            keyframe = true;
            changed.clear();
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
        previousColorTiles = colorTiles;
        lastWidth = width;
        lastHeight = height;
        lastMode = mode;
        lastOffset = offset;
        return new TileFrame(nextFrameId(), width, height, maxOffset, mode,
                keyframe, true, changed);
    }

    /**
     * Encodes one 8x8 tile into a 32-byte palette/index payload.
     *
     * <p>Layout: 8 GColor8 palette entries, then 24 bytes containing 64 3-bit
     * indices (LSB first). Six colours per tile keep UI text and icons much
     * closer to the source than the earlier 4-colour/16x16-block prototype.
     * Pixels outside the visible area use index 0.</p>
     */
    private static void encodeColorTile(int[] pixels, int width, int height,
                                        int x0, int y0, byte[] out) {
        java.util.Arrays.fill(out, (byte) 0);
        int visible = 0;
        int[] colors = new int[TILE * TILE];
        for (int r = 0; r < TILE; r++) {
            int y = y0 + r;
            if (y >= height) {
                break;
            }
            int row = y * width;
            for (int c = 0; c < TILE; c++) {
                int x = x0 + c;
                if (x >= width) {
                    break;
                }
                colors[visible++] = pixels[row + x] & 0xffffff;
            }
        }
        if (visible == 0) {
            out[0] = (byte) 0xc0; // black palette[0]
            return;
        }

        // Farthest-point initialisation, then three k-means iterations.
        int[] centroidR = new int[COLOR_PALETTE];
        int[] centroidG = new int[COLOR_PALETTE];
        int[] centroidB = new int[COLOR_PALETTE];
        initCentroids(colors, visible, centroidR, centroidG, centroidB);
        int[] assign = new int[visible];
        for (int iteration = 0; iteration < 3; iteration++) {
            int[] sumR = new int[COLOR_PALETTE];
            int[] sumG = new int[COLOR_PALETTE];
            int[] sumB = new int[COLOR_PALETTE];
            int[] count = new int[COLOR_PALETTE];
            for (int i = 0; i < visible; i++) {
                int best = nearest(colors[i], centroidR, centroidG, centroidB);
                assign[i] = best;
                sumR[best] += (colors[i] >> 16) & 0xff;
                sumG[best] += (colors[i] >> 8) & 0xff;
                sumB[best] += colors[i] & 0xff;
                count[best]++;
            }
            for (int k = 0; k < COLOR_PALETTE; k++) {
                if (count[k] > 0) {
                    centroidR[k] = sumR[k] / count[k];
                    centroidG[k] = sumG[k] / count[k];
                    centroidB[k] = sumB[k] / count[k];
                }
            }
        }

        byte[] palette = new byte[COLOR_PALETTE];
        int[] paletteR = new int[COLOR_PALETTE];
        int[] paletteG = new int[COLOR_PALETTE];
        int[] paletteB = new int[COLOR_PALETTE];
        for (int k = 0; k < COLOR_PALETTE; k++) {
            palette[k] = toGColor8(centroidR[k], centroidG[k], centroidB[k]);
            paletteR[k] = ((palette[k] & 0x30) >> 4) * 85;
            paletteG[k] = ((palette[k] & 0x0c) >> 2) * 85;
            paletteB[k] = (palette[k] & 0x03) * 85;
        }
        System.arraycopy(palette, 0, out, 0, COLOR_PALETTE);

        for (int r = 0; r < TILE; r++) {
            int y = y0 + r;
            if (y >= height) {
                break;
            }
            int row = y * width;
            for (int c = 0; c < TILE; c++) {
                int x = x0 + c;
                if (x >= width) {
                    break;
                }
                int color = pixels[row + x] & 0xffffff;
                int best = nearest(color, paletteR, paletteG, paletteB);
                put3BitIndex(out, COLOR_PALETTE, r * TILE + c, best);
            }
        }
    }

    private static void put3BitIndex(byte[] out, int paletteBytes, int pixel,
                                     int index) {
        int bit = pixel * 3;
        int byteIndex = paletteBytes + (bit >> 3);
        int shift = bit & 7;
        out[byteIndex] |= (byte) ((index << shift) & 0xff);
        if (shift > 5) {
            out[byteIndex + 1] |= (byte) (index >> (8 - shift));
        }
    }

    private static void initCentroids(int[] colors, int visible,
                                      int[] r, int[] g, int[] b) {
        int first = colors[0];
        r[0] = (first >> 16) & 0xff;
        g[0] = (first >> 8) & 0xff;
        b[0] = first & 0xff;
        for (int k = 1; k < COLOR_PALETTE; k++) {
            int color = farthest(colors, visible, r, g, b, k);
            r[k] = (color >> 16) & 0xff;
            g[k] = (color >> 8) & 0xff;
            b[k] = color & 0xff;
        }
    }

    private static int farthest(int[] colors, int visible,
                                int[] r, int[] g, int[] b, int count) {
        int bestColor = colors[0];
        int bestDistance = -1;
        for (int i = 0; i < visible; i++) {
            int color = colors[i];
            int nearest = Integer.MAX_VALUE;
            for (int k = 0; k < count; k++) {
                int dr = ((color >> 16) & 0xff) - r[k];
                int dg = ((color >> 8) & 0xff) - g[k];
                int db = (color & 0xff) - b[k];
                int distance = dr * dr + dg * dg + db * db;
                if (distance < nearest) {
                    nearest = distance;
                }
            }
            if (nearest > bestDistance) {
                bestDistance = nearest;
                bestColor = color;
            }
        }
        return bestColor;
    }

    private static int nearest(int color, int[] r, int[] g, int[] b) {
        int best = 0;
        int bestDistance = Integer.MAX_VALUE;
        int cr = (color >> 16) & 0xff;
        int cg = (color >> 8) & 0xff;
        int cb = color & 0xff;
        for (int k = 0; k < COLOR_PALETTE; k++) {
            int dr = cr - r[k];
            int dg = cg - g[k];
            int db = cb - b[k];
            int distance = dr * dr + dg * dg + db * db;
            if (distance < bestDistance) {
                bestDistance = distance;
                best = k;
            }
        }
        return best;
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

    private static void spreadError(int[] errors, int row, int col, int error) {
        if (error == 0) {
            return;
        }
        addError(errors, row, col + 1, error * 7 / 16);
        addError(errors, row + 1, col - 1, error * 3 / 16);
        addError(errors, row + 1, col, error * 5 / 16);
        addError(errors, row + 1, col + 1, error * 1 / 16);
    }

    private static void addError(int[] errors, int row, int col, int error) {
        if (row < 0 || row >= TILE || col < 0 || col >= TILE) {
            return;
        }
        errors[row * TILE + col] += error;
    }

    private static int clampChannel(int value) {
        return value < 0 ? 0 : (value > 255 ? 255 : value);
    }

    /** Q2 channels, matching Pebble's GColorFromRGB (value >> 6 per channel). */
    private static byte toGColor8(int r, int g, int b) {
        int rr = Math.min(3, r >> 6);
        int gg = Math.min(3, g >> 6);
        int bb = Math.min(3, b >> 6);
        return (byte) (0xc0 | (rr << 4) | (gg << 2) | bb);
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
