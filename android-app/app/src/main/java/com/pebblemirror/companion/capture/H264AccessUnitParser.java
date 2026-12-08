package com.pebblemirror.companion.capture;

import java.io.ByteArrayOutputStream;

/**
 * Incremental Annex-B H.264 parser: splits a continuous byte stream into
 * access units, extracts SPS/PPS codec configuration and detects keyframes.
 *
 * <p>The stream is produced by {@code shizuku.ScreenCaptureMain} (a MediaCodec
 * H.264 encoder running in a shell/root process). Feeding one complete access
 * unit per input buffer to the decoder is required by {@code MediaCodec}; the
 * encoder output is a plain Annex-B elementary stream without container
 * framing, so it must be re-assembled here.</p>
 */
public final class H264AccessUnitParser {
    public interface Sink {
        /** SPS+PPS, Annex-B, once both are available (may be called again on change). */
        void onCodecConfig(byte[] spsPps);

        /** One complete access unit (Annex-B). */
        void onAccessUnit(byte[] accessUnit, boolean keyframe);
    }

    private static final int MAX_BUFFER = 4 * 1024 * 1024;

    private final Sink sink;
    private byte[] buffer = new byte[64 * 1024];
    private int length;
    private final ByteArrayOutputStream accessUnit = new ByteArrayOutputStream(32 * 1024);
    private boolean auHasVcl;
    private boolean auHasKeyframe;
    private byte[] sps;
    private byte[] pps;

    public H264AccessUnitParser(Sink sink) {
        this.sink = sink;
    }

    public void reset() {
        length = 0;
        accessUnit.reset();
        auHasVcl = false;
        auHasKeyframe = false;
    }

    public void feed(byte[] data, int size) {
        if (data == null || size <= 0) {
            return;
        }
        ensureCapacity(length + size);
        System.arraycopy(data, 0, buffer, length, size);
        length += size;
        parse();
    }

    private void ensureCapacity(int capacity) {
        if (capacity <= buffer.length) {
            return;
        }
        int newSize = buffer.length;
        while (newSize < capacity) {
            newSize *= 2;
        }
        byte[] grown = new byte[newSize];
        System.arraycopy(buffer, 0, grown, 0, length);
        buffer = grown;
    }

    private void parse() {
        int start = indexOfStartCode(0);
        if (start < 0) {
            // No start code yet; discard bogus leading bytes if the buffer grows
            // without any Annex-B marker.
            if (length > MAX_BUFFER) {
                length = 0;
            }
            return;
        }
        while (start >= 0) {
            int next = indexOfStartCode(start + 3);
            if (next < 0) {
                if (start > 0) {
                    System.arraycopy(buffer, start, buffer, 0, length - start);
                    length -= start;
                }
                return;
            }
            int nalEnd = next;
            // 4-byte start codes have an extra zero which belongs to the next
            // start code, not to the current NAL unit.
            if (nalEnd > start + 3 && buffer[nalEnd - 1] == 0) {
                nalEnd--;
            }
            handleNal(start, nalEnd);
            start = next;
        }
        length = 0;
    }

    private int indexOfStartCode(int from) {
        for (int i = from; i + 2 < length; i++) {
            if (buffer[i] == 0 && buffer[i + 1] == 0 && buffer[i + 2] == 1) {
                return i;
            }
        }
        return -1;
    }

    private void handleNal(int start, int end) {
        if (end - start < 4) {
            return;
        }
        int headerOffset = start + 3;
        int nalType = buffer[headerOffset] & 0x1f;
        switch (nalType) {
            case 7: // SPS
                flushAccessUnit();
                sps = copy(start, end);
                announceCodecConfig();
                return;
            case 8: // PPS
                flushAccessUnit();
                pps = copy(start, end);
                announceCodecConfig();
                return;
            case 9: // access unit delimiter
                flushAccessUnit();
                return;
            case 6: // SEI
                flushAccessUnit();
                append(start, end);
                return;
            case 1: // non-IDR slice
            case 5: // IDR slice
                if (auHasVcl && isFirstSliceOfPicture(headerOffset + 1, end)) {
                    flushAccessUnit();
                }
                append(start, end);
                auHasVcl = true;
                if (nalType == 5) {
                    auHasKeyframe = true;
                }
                return;
            case 2:
            case 3:
            case 4: // data partitions
                append(start, end);
                return;
            default:
                flushAccessUnit();
                append(start, end);
        }
    }

    private void announceCodecConfig() {
        if (sps == null || pps == null) {
            return;
        }
        byte[] config = new byte[sps.length + pps.length];
        System.arraycopy(sps, 0, config, 0, sps.length);
        System.arraycopy(pps, 0, config, sps.length, pps.length);
        sink.onCodecConfig(config);
    }

    private void append(int start, int end) {
        accessUnit.write(buffer, start, end - start);
    }

    private void flushAccessUnit() {
        if (!auHasVcl) {
            accessUnit.reset();
            auHasKeyframe = false;
            return;
        }
        byte[] au = accessUnit.toByteArray();
        accessUnit.reset();
        boolean keyframe = auHasKeyframe;
        auHasVcl = false;
        auHasKeyframe = false;
        if (keyframe && sps != null && pps != null) {
            byte[] withConfig = new byte[sps.length + pps.length + au.length];
            System.arraycopy(sps, 0, withConfig, 0, sps.length);
            System.arraycopy(pps, 0, withConfig, sps.length, pps.length);
            System.arraycopy(au, 0, withConfig, sps.length + pps.length, au.length);
            au = withConfig;
        }
        sink.onAccessUnit(au, keyframe);
    }

    private byte[] copy(int start, int end) {
        byte[] out = new byte[end - start];
        System.arraycopy(buffer, start, out, 0, out.length);
        return out;
    }

    /**
     * True when the first_mb_in_slice value of a slice NAL is 0 (i.e. it starts
     * a new picture). Only the first bit of the unescaped payload is needed:
     * exp-Golomb value 0 is encoded as a single '1' bit.
     */
    private boolean isFirstSliceOfPicture(int payloadStart, int end) {
        byte[] small = new byte[4];
        int count = 0;
        int zeros = 0;
        for (int i = payloadStart; i < end && count < small.length; i++) {
            byte value = buffer[i];
            if (zeros >= 2 && value == 3) {
                zeros = 0;
                continue;
            }
            small[count++] = value;
            zeros = value == 0 ? zeros + 1 : 0;
        }
        if (count == 0) {
            return false;
        }
        return (small[0] & 0x80) != 0;
    }
}
