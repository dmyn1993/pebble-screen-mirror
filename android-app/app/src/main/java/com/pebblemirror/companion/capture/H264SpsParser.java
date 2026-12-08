package com.pebblemirror.companion.capture;

/**
 * Minimal H.264 SPS parser used to learn the encoded frame size before the
 * MediaCodec decoder (and its ImageReader output Surface) can be created.
 *
 * <p>Only the fields needed to compute the cropped picture size are parsed;
 * everything else is skipped. 4:2:0 8-bit streams are assumed (the hardware
 * AVC encoder always produces them for screen content).</p>
 */
final class H264SpsParser {
    private static final int[] HIGH_PROFILES = {
            100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135
    };

    static final class SpsInfo {
        final int width;
        final int height;

        SpsInfo(int width, int height) {
            this.width = width;
            this.height = height;
        }
    }

    private H264SpsParser() {
    }

    /**
     * @param sps NAL unit bytes including the Annex-B start code.
     * @return parsed size or null when the data cannot be parsed.
     */
    static SpsInfo parse(byte[] sps) {
        if (sps == null || sps.length < 5) {
            return null;
        }
        int start = findNalStart(sps);
        if (start < 0) {
            return null;
        }
        int offset = start + 3;
        if (offset < sps.length && sps[offset] == 0x01) {
            offset++;
        }
        if (offset >= sps.length) {
            return null;
        }
        // NAL header byte, then the SPS RBSP.
        byte[] rbsp = unescape(sps, offset + 1, sps.length);
        BitReader bits = new BitReader(rbsp);
        try {
            int profileIdc = bits.u(8);
            bits.skip(8); // constraint flags + reserved
            bits.u(8);    // level_idc
            bits.ue();    // seq_parameter_set_id

            int chromaFormatIdc = 1;
            boolean separateColourPlane = false;
            if (isHighProfile(profileIdc)) {
                chromaFormatIdc = bits.ue();
                if (chromaFormatIdc == 3) {
                    separateColourPlane = bits.flag();
                }
                bits.ue(); // bit_depth_luma_minus8
                bits.ue(); // bit_depth_chroma_minus8
                bits.flag(); // qpprime_y_zero_transform_bypass_flag
                if (bits.flag()) { // seq_scaling_matrix_present_flag
                    int count = chromaFormatIdc != 3 ? 8 : 12;
                    for (int i = 0; i < count; i++) {
                        if (bits.flag()) {
                            skipScalingList(bits, i < 6 ? 16 : 64);
                        }
                    }
                }
            }

            bits.ue(); // log2_max_frame_num_minus4
            int picOrderCntType = bits.ue();
            if (picOrderCntType == 0) {
                bits.ue(); // log2_max_pic_order_cnt_lsb_minus4
            } else if (picOrderCntType == 1) {
                bits.flag(); // delta_pic_order_always_zero_flag
                bits.se();   // offset_for_non_ref_pic
                bits.se();   // offset_for_top_to_bottom_field
                int cycle = bits.ue();
                for (int i = 0; i < cycle; i++) {
                    bits.se();
                }
            }
            bits.ue(); // max_num_ref_frames
            bits.flag(); // gaps_in_frame_num_value_allowed_flag
            int picWidthInMbs = bits.ue() + 1;
            int picHeightInMapUnits = bits.ue() + 1;
            boolean frameMbsOnly = bits.flag();
            if (!frameMbsOnly) {
                bits.flag(); // mb_adaptive_frame_field_flag
            }
            bits.flag(); // direct_8x8_inference_flag
            boolean cropping = bits.flag();

            int cropLeft = 0;
            int cropRight = 0;
            int cropTop = 0;
            int cropBottom = 0;
            if (cropping) {
                cropLeft = bits.ue();
                cropRight = bits.ue();
                cropTop = bits.ue();
                cropBottom = bits.ue();
            }

            int subWidthC;
            int subHeightC;
            if (separateColourPlane || chromaFormatIdc == 0) {
                subWidthC = 1;
                subHeightC = 1;
            } else if (chromaFormatIdc == 3) {
                subWidthC = 1;
                subHeightC = 1;
            } else if (chromaFormatIdc == 2) {
                subWidthC = 2;
                subHeightC = 1;
            } else {
                subWidthC = 2;
                subHeightC = 2;
            }
            int cropUnitX = chromaFormatIdc == 0 || separateColourPlane ? 1 : subWidthC;
            int cropUnitY = 2 - (frameMbsOnly ? 1 : 0);
            cropUnitY *= (chromaFormatIdc == 0 || separateColourPlane) ? 1 : subHeightC;

            int width = picWidthInMbs * 16 - cropUnitX * (cropLeft + cropRight);
            int height = (2 - (frameMbsOnly ? 1 : 0)) * picHeightInMapUnits * 16
                    - cropUnitY * (cropTop + cropBottom);
            if (width <= 0 || height <= 0 || width > 8192 || height > 8192) {
                return null;
            }
            return new SpsInfo(width, height);
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean isHighProfile(int profileIdc) {
        for (int profile : HIGH_PROFILES) {
            if (profile == profileIdc) {
                return true;
            }
        }
        return false;
    }

    private static int findNalStart(byte[] data) {
        for (int i = 0; i + 2 < data.length; i++) {
            if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
                return i;
            }
        }
        return -1;
    }

    /** Remove emulation-prevention 0x03 bytes from a NAL payload. */
    private static byte[] unescape(byte[] data, int from, int to) {
        int length = Math.max(0, to - from);
        byte[] out = new byte[length];
        int count = 0;
        int zeroCount = 0;
        for (int i = from; i < to; i++) {
            byte value = data[i];
            if (zeroCount >= 2 && value == 0x03) {
                zeroCount = 0;
                continue;
            }
            out[count++] = value;
            zeroCount = value == 0 ? zeroCount + 1 : 0;
        }
        if (count == out.length) {
            return out;
        }
        byte[] trimmed = new byte[count];
        System.arraycopy(out, 0, trimmed, 0, count);
        return trimmed;
    }

    private static void skipScalingList(BitReader bits, int size) {
        int lastScale = 8;
        int nextScale = 8;
        for (int i = 0; i < size; i++) {
            if (nextScale != 0) {
                int delta = bits.se();
                nextScale = (lastScale + delta + 256) % 256;
            }
            lastScale = nextScale == 0 ? lastScale : nextScale;
        }
    }

    private static final class BitReader {
        private final byte[] data;
        private int bitPos;

        BitReader(byte[] data) {
            this.data = data;
        }

        int u(int count) {
            int value = 0;
            for (int i = 0; i < count; i++) {
                int bit = bitPos < data.length * 8
                        ? (data[bitPos >> 3] >> (7 - (bitPos & 7))) & 1 : 0;
                value = (value << 1) | bit;
                bitPos++;
            }
            return value;
        }

        boolean flag() {
            return u(1) != 0;
        }

        int ue() {
            int leadingZeros = 0;
            while (bitPos < data.length * 8 && u(1) == 0) {
                leadingZeros++;
                if (leadingZeros > 31) {
                    throw new IllegalStateException("invalid exp-golomb code");
                }
            }
            if (leadingZeros == 0) {
                return 0;
            }
            return (1 << leadingZeros) - 1 + u(leadingZeros);
        }

        int se() {
            int value = ue();
            return (value & 1) != 0 ? (value + 1) / 2 : -(value / 2);
        }

        void skip(int count) {
            bitPos += count;
        }
    }
}
