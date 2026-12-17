package com.pebblemirror.companion.protocol;

/**
 * Run-length codec for colour tile payloads (32 packed 4-bit pixel bytes).
 *
 * <p>The wire format is a sequence of control bytes:</p>
 * <ul>
 *   <li>{@code 0x80 | (n - 1)}: repeat the following byte {@code n} times (1..128);</li>
 *   <li>{@code n - 1}: copy the following {@code n} literal bytes (1..128).</li>
 * </ul>
 *
 * <p>Each tile record is {@code uint16 tileIndex + rle(tileData)} and decodes to
 * exactly {@link com.pebblemirror.companion.capture.FrameEncoder#COLOR_TILE_DATA_BYTES}
 * bytes. A 32-byte tile encodes to at most 33 bytes, so RLE never significantly
 * expands a frame, while UI frames (mostly white/black runs) shrink ~3-5x. The
 * watchapp implements the matching decoder in {@code watchapp/src/c/main.c}.</p>
 */
public final class ColorTileRle {
    private static final int MAX_RUN = 128;

    private ColorTileRle() {
    }

    /** Encodes a tile payload (normally 32 bytes) into RLE tokens. */
    public static byte[] encode(byte[] data) {
        java.io.ByteArrayOutputStream out =
                new java.io.ByteArrayOutputStream(data.length + 2);
        int i = 0;
        int n = data.length;
        while (i < n) {
            int j = i + 1;
            while (j < n && data[j] == data[i] && j - i < MAX_RUN) {
                j++;
            }
            int run = j - i;
            if (run >= 3) {
                out.write(0x80 | (run - 1));
                out.write(data[i] & 0xff);
                i = j;
                continue;
            }
            int start = i;
            i = j;
            while (i < n) {
                int k = i + 1;
                while (k < n && data[k] == data[i] && k - i < MAX_RUN) {
                    k++;
                }
                if (k - i >= 3) {
                    break;
                }
                i = k;
            }
            int literal = i - start;
            out.write((literal - 1) & 0x7f);
            out.write(data, start, literal);
        }
        return out.toByteArray();
    }

    /** Encoded length of a tile payload in bytes (without the 2-byte tile index). */
    public static int encodedLength(byte[] data) {
        int i = 0;
        int n = data.length;
        int out = 0;
        while (i < n) {
            int j = i + 1;
            while (j < n && data[j] == data[i] && j - i < MAX_RUN) {
                j++;
            }
            if (j - i >= 3) {
                out += 2;
                i = j;
                continue;
            }
            int start = i;
            i = j;
            while (i < n) {
                int k = i + 1;
                while (k < n && data[k] == data[i] && k - i < MAX_RUN) {
                    k++;
                }
                if (k - i >= 3) {
                    break;
                }
                i = k;
            }
            out += 1 + (i - start);
        }
        return out;
    }

    /**
     * Decodes one tile payload.
     *
     * @return number of source bytes consumed, or -1 if the stream is truncated
     *         or would produce more than {@code out.length} bytes.
     */
    public static int decode(byte[] src, int offset, int end, byte[] out) {
        int p = offset;
        int o = 0;
        while (o < out.length) {
            if (p >= end) {
                return -1;
            }
            int control = src[p++] & 0xff;
            if ((control & 0x80) != 0) {
                int len = (control & 0x7f) + 1;
                if (p >= end) {
                    return -1;
                }
                byte value = src[p++];
                if (o + len > out.length) {
                    return -1;
                }
                for (int k = 0; k < len; k++) {
                    out[o++] = value;
                }
            } else {
                int len = control + 1;
                if (p + len > end || o + len > out.length) {
                    return -1;
                }
                System.arraycopy(src, p, out, o, len);
                p += len;
                o += len;
            }
        }
        return p - offset;
    }
}