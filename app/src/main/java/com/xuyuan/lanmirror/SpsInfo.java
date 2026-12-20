package com.xuyuan.lanmirror;

/**
 * Extracts the coded picture size (width x height) from H.264 / H.265 SPS
 * parameter sets carried by the scrcpy video stream.
 *
 * <p>The SPS is the ground truth for what the hardware encoder actually
 * outputs.  Deriving the stream dimensions from the display size at config
 * flush time raced with the device rotation on ColorOS (our app's cached
 * DisplayInfo / Configuration could still report the old orientation while
 * scrcpy-server had already restarted the encoder in the new one), which made
 * the browser build its fMP4 container (and touch mapping) for the opposite
 * orientation: landscape box containing a portrait picture (or vice versa),
 * plus touch events dropped by scrcpy's PositionMapper because the client
 * screen size no longer matched its video size.
 */
final class SpsInfo {

    private SpsInfo() {}

    /** Returns {width, height} of the first SPS in csd, or null if unknown. */
    static int[] dims(String codecName, byte[] csd) {
        if (csd == null || csd.length < 8) return null;
        try {
            java.util.List<byte[]> nals = splitAnnexB(csd);
            if (nals.isEmpty()) nals = splitLengthPrefixed(csd);
            for (int i = 0; i < nals.size(); i++) {
                byte[] nal = nals.get(i);
                if (nal == null || nal.length < 4) continue;
                if ("hevc".equals(codecName)) {
                    int type = (nal[0] >>> 1) & 0x3F;
                    if (type == 33) {
                        int[] d = parseHevcSps(nal);
                        if (d != null) return d;
                    }
                } else if ("avc".equals(codecName)) {
                    int type = nal[0] & 0x1F;
                    if (type == 7) {
                        int[] d = parseAvcSps(nal);
                        if (d != null) return d;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    // ------------------------------------------------------------------
    // NAL framing
    // ------------------------------------------------------------------

    private static java.util.List<byte[]> splitAnnexB(byte[] data) {
        java.util.ArrayList<byte[]> out = new java.util.ArrayList<>();
        int n = data.length;
        java.util.ArrayList<int[]> starts = new java.util.ArrayList<>();
        int i = 0;
        while (i + 2 < n) {
            if (data[i] == 0 && data[i + 1] == 0) {
                if (data[i + 2] == 1) {
                    starts.add(new int[]{i, 3});
                    i += 3;
                    continue;
                }
                if (i + 3 < n && data[i + 2] == 0 && data[i + 3] == 1) {
                    starts.add(new int[]{i, 4});
                    i += 4;
                    continue;
                }
            }
            i++;
        }
        for (int k = 0; k < starts.size(); k++) {
            int begin = starts.get(k)[0] + starts.get(k)[1];
            int end = (k + 1 < starts.size()) ? starts.get(k + 1)[0] : n;
            if (end > begin) {
                byte[] nal = new byte[end - begin];
                System.arraycopy(data, begin, nal, 0, nal.length);
                out.add(nal);
            }
        }
        return out;
    }

    private static java.util.List<byte[]> splitLengthPrefixed(byte[] data) {
        java.util.ArrayList<byte[]> out = new java.util.ArrayList<>();
        int p = 0;
        int n = data.length;
        while (p + 4 <= n) {
            int len = ((data[p] & 0xff) << 24) | ((data[p + 1] & 0xff) << 16)
                    | ((data[p + 2] & 0xff) << 8) | (data[p + 3] & 0xff);
            if (len <= 0 || p + 4 + len > n) return new java.util.ArrayList<>();
            byte[] nal = new byte[len];
            System.arraycopy(data, p + 4, nal, 0, len);
            out.add(nal);
            p += 4 + len;
        }
        return p == n ? out : new java.util.ArrayList<>();
    }

    /** Strips emulation-prevention bytes (00 00 03 -> 00 00). */
    private static byte[] rbsp(byte[] nal, int offset) {
        int n = nal.length - offset;
        byte[] out = new byte[Math.max(0, n)];
        int len = 0;
        int zeros = 0;
        for (int i = offset; i < nal.length; i++) {
            int b = nal[i] & 0xff;
            if (zeros >= 2 && b == 3) {
                zeros = 0;
                continue;
            }
            out[len++] = (byte) b;
            if (b == 0) zeros++;
            else zeros = 0;
        }
        byte[] res = new byte[len];
        System.arraycopy(out, 0, res, 0, len);
        return res;
    }

    // ------------------------------------------------------------------
    // H.264 SPS
    // ------------------------------------------------------------------

    private static int[] parseAvcSps(byte[] nal) {
        BitReader r = new BitReader(rbsp(nal, 1));
        int profileIdc = r.u(8);
        r.u(8); // constraint flags
        r.u(8); // level_idc
        r.ue(); // seq_parameter_set_id
        int chromaFormatIdc = 1;
        int separateColourPlane = 0;
        if (profileIdc == 100 || profileIdc == 110 || profileIdc == 122 || profileIdc == 244
                || profileIdc == 44 || profileIdc == 83 || profileIdc == 86 || profileIdc == 118
                || profileIdc == 128 || profileIdc == 138 || profileIdc == 139 || profileIdc == 134
                || profileIdc == 135) {
            chromaFormatIdc = r.ue();
            if (chromaFormatIdc == 3) separateColourPlane = r.u(1);
            r.ue(); // bit_depth_luma_minus8
            r.ue(); // bit_depth_chroma_minus8
            r.u(1); // qpprime_y_zero_transform_bypass_flag
            if (r.u(1) == 1) { // seq_scaling_matrix_present_flag
                int count = chromaFormatIdc != 3 ? 8 : 12;
                for (int i = 0; i < count; i++) {
                    if (r.u(1) == 1) skipScalingList(r, i < 6 ? 16 : 64);
                }
            }
        }
        r.ue(); // log2_max_frame_num_minus4
        int pocType = r.ue();
        if (pocType == 0) {
            r.ue(); // log2_max_pic_order_cnt_lsb_minus4
        } else if (pocType == 1) {
            r.u(1); // delta_pic_order_always_zero_flag
            r.se(); // offset_for_non_ref_pic
            r.se(); // offset_for_top_to_bottom_field
            int numRef = r.ue();
            for (int i = 0; i < numRef; i++) r.se();
        }
        r.ue(); // max_num_ref_frames
        r.u(1); // gaps_in_frame_num_value_allowed_flag
        int widthMbs = r.ue() + 1;
        int heightMapUnits = r.ue() + 1;
        int frameMbsOnly = r.u(1);
        if (frameMbsOnly == 0) r.u(1); // mb_adaptive_frame_field_flag
        r.u(1); // direct_8x8_inference_flag
        int cropLeft = 0, cropRight = 0, cropTop = 0, cropBottom = 0;
        if (r.u(1) == 1) {
            cropLeft = r.ue();
            cropRight = r.ue();
            cropTop = r.ue();
            cropBottom = r.ue();
        }
        int subW, subH;
        if (separateColourPlane == 1 || chromaFormatIdc == 0) {
            subW = 1; subH = 1;
        } else if (chromaFormatIdc == 1) {
            subW = 2; subH = 2;
        } else if (chromaFormatIdc == 2) {
            subW = 2; subH = 1;
        } else {
            subW = 1; subH = 1;
        }
        int cropUnitX = subW;
        int cropUnitY = subH * (2 - frameMbsOnly);
        int w = widthMbs * 16 - (cropLeft + cropRight) * cropUnitX;
        int h = (2 - frameMbsOnly) * heightMapUnits * 16 - (cropTop + cropBottom) * cropUnitY;
        return sanitize(w, h);
    }

    private static void skipScalingList(BitReader r, int size) {
        int lastScale = 8;
        int nextScale = 8;
        for (int j = 0; j < size; j++) {
            if (nextScale != 0) {
                int delta = r.se();
                nextScale = (lastScale + delta + 256) % 256;
            }
            lastScale = (nextScale == 0) ? lastScale : nextScale;
        }
    }

    // ------------------------------------------------------------------
    // H.265 / HEVC SPS
    // ------------------------------------------------------------------

    private static int[] parseHevcSps(byte[] nal) {
        if (nal.length < 8) return null;
        BitReader r = new BitReader(rbsp(nal, 2));
        r.u(4); // sps_video_parameter_set_id
        int maxSubLayersMinus1 = r.u(3);
        r.u(1); // sps_temporal_id_nesting_flag
        // profile_tier_level(profilePresentFlag=1, maxNumSubLayersMinus1)
        r.u(2);  // general_profile_space
        r.u(1);  // general_tier_flag
        r.u(5);  // general_profile_idc
        r.u(32); // general_profile_compatibility_flags
        r.u(4);  // progressive_source / interlaced_source / non_packed_constraint / frame_only_constraint
        r.u(44); // general_reserved_zero_44bits
        r.u(8);  // general_level_idc
        if (maxSubLayersMinus1 > 0) {
            int[] profilePresent = new int[maxSubLayersMinus1];
            int[] levelPresent = new int[maxSubLayersMinus1];
            for (int i = 0; i < maxSubLayersMinus1; i++) {
                profilePresent[i] = r.u(1);
                levelPresent[i] = r.u(1);
            }
            for (int i = maxSubLayersMinus1; i < 8; i++) r.u(2); // reserved_zero_2bits
            for (int i = 0; i < maxSubLayersMinus1; i++) {
                if (profilePresent[i] == 1) {
                    r.u(2); r.u(1); r.u(5); r.u(32); r.u(4); r.u(44); // 88 bits
                }
                if (levelPresent[i] == 1) r.u(8);
            }
        }
        r.ue(); // sps_seq_parameter_set_id
        int chromaFormatIdc = r.ue();
        if (chromaFormatIdc == 3) r.u(1); // separate_colour_plane_flag
        int w = r.ue(); // pic_width_in_luma_samples
        int h = r.ue(); // pic_height_in_luma_samples
        int subW = (chromaFormatIdc == 1 || chromaFormatIdc == 2) ? 2 : 1;
        int subH = (chromaFormatIdc == 1) ? 2 : 1;
        if (r.u(1) == 1) { // conformance_window_flag
            int left = r.ue();
            int right = r.ue();
            int top = r.ue();
            int bottom = r.ue();
            w -= subW * (left + right);
            h -= subH * (top + bottom);
        }
        return sanitize(w, h);
    }

    private static int[] sanitize(int w, int h) {
        if (w < 16 || h < 16 || w > 16384 || h > 16384) return null;
        return new int[]{w, h};
    }

    // ------------------------------------------------------------------
    // Exp-Golomb bit reader
    // ------------------------------------------------------------------

    private static final class BitReader {
        private final byte[] buf;
        private int bitPos = 0;

        BitReader(byte[] buf) {
            this.buf = buf;
        }

        int u(int bits) {
            int v = 0;
            for (int i = 0; i < bits; i++) {
                int byteIdx = bitPos >>> 3;
                if (byteIdx >= buf.length) throw new IndexOutOfBoundsException("eof");
                int bit = (buf[byteIdx] >>> (7 - (bitPos & 7))) & 1;
                bitPos++;
                v = (v << 1) | bit;
            }
            return v;
        }

        int ue() {
            int zeros = 0;
            while (u(1) == 0) {
                zeros++;
                if (zeros > 31) throw new IllegalStateException("bad ue");
            }
            if (zeros == 0) return 0;
            return ((1 << zeros) - 1) + u(zeros);
        }

        int se() {
            int v = ue();
            int sign = (v & 1) != 0 ? 1 : 0;
            int mag = (v + 1) >>> 1;
            return sign == 1 ? mag : -mag;
        }
    }
}