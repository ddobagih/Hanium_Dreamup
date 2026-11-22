package kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation;

import java.util.BitSet;

public final class GroupedSamFixtureMask {
    private GroupedSamFixtureMask() {}
    public static InstanceMask taper(int width, int height) {
        BitSet bits = new BitSet(width * height);
        for (int y = 20; y < 80; y++) {
            int radius = 3 + (y - 20) / 4;
            bits.set(y * width + 60 - radius, y * width + 61 + radius);
        }
        return new InstanceMask(width, height, 0, 0, width, height,
            bits.cardinality(), 7, 42, 20, 79, 80, .92f, bits);
    }
}
