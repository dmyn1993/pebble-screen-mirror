package com.pebblemirror.companion.protocol;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Random;

public class ColorTileRleTest {
    private static byte[] roundTrip(byte[] data) {
        byte[] encoded = ColorTileRle.encode(data);
        assertEquals(ColorTileRle.encodedLength(data), encoded.length);
        byte[] decoded = new byte[data.length];
        int consumed = ColorTileRle.decode(encoded, 0, encoded.length, decoded);
        assertEquals(encoded.length, consumed);
        assertArrayEquals(data, decoded);
        return encoded;
    }

    @Test
    public void roundTripsRunsAndLiterals() {
        roundTrip(new byte[32]); // all zero -> one run
        byte[] ff = new byte[32];
        Arrays.fill(ff, (byte) 0xff);
        byte[] encoded = roundTrip(ff);
        assertEquals(2, encoded.length); // repeat op + value
        byte[] runs = new byte[32];
        for (int i = 0; i < 32; i++) {
            runs[i] = (byte) (i < 10 ? 0x11 : i < 20 ? 0x22 : i < 23 ? 0x33 : 0x44);
        }
        roundTrip(runs);
        roundTrip(new byte[]{
                1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16,
                17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32});
    }

    @Test
    public void roundTripsRandomTilesAndNeverExpandsMuch() {
        Random random = new Random(42);
        for (int n = 0; n < 200; n++) {
            byte[] data = new byte[32];
            random.nextBytes(data);
            byte[] encoded = roundTrip(data);
            assertTrue(encoded.length <= 33);
        }
    }

    @Test
    public void rejectsMalformedStreams() {
        byte[] out = new byte[32];
        // Truncated repeat run.
        assertEquals(-1, ColorTileRle.decode(new byte[]{(byte) 0x80}, 0, 1, out));
        // Truncated literal.
        assertEquals(-1, ColorTileRle.decode(new byte[]{0x05, 1, 2}, 0, 3, out));
        // Literal longer than the 32-byte output.
        assertEquals(-1, ColorTileRle.decode(new byte[]{0x7f}, 0, 1, out));
        // Repeat that overflows the 32-byte output.
        byte[] over = new byte[]{(byte) (0x80 | 32), 0x7f}; // 33 bytes
        assertEquals(-1, ColorTileRle.decode(over, 0, over.length, out));
        // A valid stream with an exact 32-byte run.
        byte[] exact = new byte[]{(byte) 0x80 | 31, 0x55};
        assertEquals(2, ColorTileRle.decode(exact, 0, exact.length, out));
        for (byte b : out) {
            assertEquals(0x55, b);
        }
        // Trailing bytes are left for the next record.
        byte[] trailing = new byte[]{(byte) 0x80 | 31, 0x55, 0x7f};
        assertEquals(2, ColorTileRle.decode(trailing, 0, trailing.length, out));
    }
}
