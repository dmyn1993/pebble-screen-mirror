package com.pebblemirror.companion.capture;

import java.util.ArrayList;
import java.util.List;

/**
 * Converts a watch-scaled phone image into the watch's 1-bit tile format.
 *
 * The source image is already scaled so that, in viewport mode, its width is
 * exactly the watch width and its height is the full phone height at that
 * scale. In fit mode it is the whole phone screen scaled into the watch.
 *
 * Pebble 1-bit bitmaps are LSB-first within each byte: bit 0 is the leftmost
 * pixel of a tile row.
 */
public final class FrameEncoder {
    public static final int TILE = 8;
    /** Edge of one colour block: every tile in it shares a foreground/background pair. */
    public static final int COLOR_BLOCK = 16;

    public enum Dither {
        ATKINSON,
        THRESHOLD
    }

    public static final class TileRecord {
        public final int index;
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
        public final List<TileRecord> tiles;

        // Optional colour payload (protocol v2, Shizuku video mode only).
        public boolean colorMode;
        public int colorBlocksX;
        public int colorBlocksY;
        public int[] changedColorBlocks;
        public byte[] colorFg;
        public byte[] colorBg;

        TileFrame(int frameId, int width, int height, int maxOffset, int mode,
                  boolean keyframe, List<TileRecord> tiles) {
            this.frameId = frameId;
            this.width = width;
            this.height = height;
            this.maxOffset = maxOffset;
            this.mode = mode;
            this.keyframe = keyframe;
            this.tiles = tiles;
        }
    }

    private byte[] previous;
    private byte[] previousBits;
    private int[] previousBlockColors;
    private int lastWidth;
    private int lastHeight;
    private int lastMode;
    private int lastOffset;
    private int nextFrameId = 1;

    public void reset() {
        previous = null;
        previousBits = null;
        previousBlockColors = null;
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
                    mode, false, new ArrayList<>());
        }

        int width = watchWidth;
        int height = watchHeight;
        int[] gray = new int[width * height];
        int blocksX = colorMode ? (width + COLOR_BLOCK - 1) / COLOR_BLOCK : 0;
        int blocksY = colorMode ? (height + COLOR_BLOCK - 1) / COLOR_BLOCK : 0;
        int blockCount = blocksX * blocksY;
        int[] lightR = colorMode ? new int[blockCount] : null;
        int[] lightG = colorMode ? new int[blockCount] : null;
        int[] lightB = colorMode ? new int[blockCount] : null;
        int[] lightCount = colorMode ? new int[blockCount] : null;
        int[] darkR = colorMode ? new int[blockCount] : null;
        int[] darkG = colorMode ? new int[blockCount] : null;
        int[] darkB = colorMode ? new int[blockCount] : null;
        int[] darkCount = colorMode ? new int[blockCount] : null;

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
                    int color = argb[sy * srcWidth + sx];
                    int lum = luminance(color);
                    gray[row + x] = lum;
                    if (colorMode) {
                        accumulateBlock(x, y, color, lum, blocksX,
                                lightR, lightG, lightB, lightCount,
                                darkR, darkG, darkB, darkCount);
                    }
                }
            }
        } else {
            int clampOffset = Math.max(0, Math.min(offset, Math.max(0, maxOffset)));
            for (int y = 0; y < height; y++) {
                int sy = clampOffset + y;
                int row = y * width;
                if (sy < 0 || sy >= srcHeight) {
                    continue;
                }
                int srcRow = sy * srcWidth;
                for (int x = 0; x < width; x++) {
                    int sx = srcWidth == width ? x : (int) ((long) x * srcWidth / width);
                    if (sx < 0 || sx >= srcWidth) {
                        continue;
                    }
                    int color = argb[srcRow + sx];
                    int lum = luminance(color);
                    gray[row + x] = lum;
                    if (colorMode) {
                        accumulateBlock(x, y, color, lum, blocksX,
                                lightR, lightG, lightB, lightCount,
                                darkR, darkG, darkB, darkCount);
                    }
                }
            }
        }

        boolean geometryChanged = width != lastWidth || height != lastHeight
                || mode != lastMode || offset != lastOffset;
        boolean hysteresis = !geometryChanged && previousBits != null
                && previousBits.length == width * height;
        byte[] colorFg = null;
        byte[] colorBg = null;
        int[] blockColors = null;
        if (colorMode) {
            colorFg = new byte[blockCount];
            colorBg = new byte[blockCount];
            blockColors = new int[blockCount];
            for (int b = 0; b < blockCount; b++) {
                byte fg = lightCount[b] > 0
                        ? toGColor8(lightR[b] / lightCount[b], lightG[b] / lightCount[b],
                        lightB[b] / lightCount[b])
                        : (byte) 0xff; // white fallback (never used when all dark)
                byte bg = darkCount[b] > 0
                        ? toGColor8(darkR[b] / darkCount[b], darkG[b] / darkCount[b],
                        darkB[b] / darkCount[b])
                        : (byte) 0xc0; // black fallback
                colorFg[b] = fg;
                colorBg[b] = bg;
                blockColors[b] = (fg & 0xff) | ((bg & 0xff) << 8);
            }
        }

        if (dither == Dither.THRESHOLD) {
            if (hysteresis) {
                thresholdWithHysteresis(gray, previousBits);
            } else {
                threshold(gray);
            }
        } else {
            // Quantizing luminance suppresses small lossy-codec fluctuations
            // before error diffusion, which would otherwise flip many pixels.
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
            // Large changes are cheaper and more reliable as a keyframe.
            if (changed.size() * 5 > totalTiles * 3) {
                keyframe = true;
                changed.clear();
            }
        }

        boolean colorsAllChanged = keyframe || geometryChanged
                || previousBlockColors == null
                || previousBlockColors.length != blockCount;
        int[] changedColorBlocks = null;
        if (colorMode) {
            List<Integer> colorChanges = new ArrayList<>();
            for (int b = 0; b < blockCount; b++) {
                if (colorsAllChanged || previousBlockColors[b] != blockColors[b]) {
                    colorChanges.add(b);
                }
            }
            changedColorBlocks = new int[colorChanges.size()];
            for (int i = 0; i < changedColorBlocks.length; i++) {
                changedColorBlocks[i] = colorChanges.get(i);
            }
            previousBlockColors = blockColors;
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

        int frameId = nextFrameId;
        nextFrameId = (nextFrameId + 1) & 0xffff;
        if (nextFrameId == 0) {
            nextFrameId = 1;
        }

        TileFrame result = new TileFrame(frameId, width, height, maxOffset, mode,
                keyframe, changed);
        result.colorMode = colorMode;
        result.colorBlocksX = blocksX;
        result.colorBlocksY = blocksY;
        result.changedColorBlocks = changedColorBlocks;
        result.colorFg = colorFg;
        result.colorBg = colorBg;
        return result;
    }

    private static void accumulateBlock(int x, int y, int color, int lum, int blocksX,
                                       int[] lightR, int[] lightG, int[] lightB,
                                       int[] lightCount, int[] darkR, int[] darkG,
                                       int[] darkB, int[] darkCount) {
        int block = (y / COLOR_BLOCK) * blocksX + (x / COLOR_BLOCK);
        int r = (color >> 16) & 0xff;
        int g = (color >> 8) & 0xff;
        int b = color & 0xff;
        if (lum >= 128) {
            lightR[block] += r;
            lightG[block] += g;
            lightB[block] += b;
            lightCount[block]++;
        } else {
            darkR[block] += r;
            darkG[block] += g;
            darkB[block] += b;
            darkCount[block]++;
        }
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

    /**
     * Schmitt-trigger threshold: a pixel only changes state after crossing the
     * threshold by a small margin. This hides the +-1..3 luminance noise that
     * lossy H.264 capture introduces, which otherwise marks half of all tiles
     * dirty on a completely static screen.
     */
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
