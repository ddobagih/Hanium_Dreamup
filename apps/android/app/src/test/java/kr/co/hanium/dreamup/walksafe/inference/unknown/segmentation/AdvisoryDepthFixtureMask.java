package kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation;

import java.util.BitSet;

public final class AdvisoryDepthFixtureMask {
    private AdvisoryDepthFixtureMask() {}
    public static InstanceMask stripe(int width, int height, int left, int right, boolean perforated) {
        BitSet bits = new BitSet(width * height);
        for (int y = 16; y < 80; y++) {
            bits.set(y * width + left, y * width + right);
            if (perforated) bits.clear(y * width + (left + right) / 2);
        }
        return new InstanceMask(width, height, 0, 0, width, height,
            bits.cardinality(), 1, left, 16, right, 80, .90f, bits);
    }
}
