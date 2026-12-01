package kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class ResearchSamBudgetPolicyTest {
    private static final int W = 32, H = 20;

    @Test public void gatesUseExactForegroundAndImmutableBaseMembership() {
        ResearchSamPolicy policy = new ResearchSamPolicy();
        float[] plane = new float[W * H];
        for (int y = 1; y < 3; y++) plane[y * W + 25] = .80f;
        InstanceMask kept = rectangle(40, 2, 2, 4, 4);
        InstanceMask planar = rectangle(41, 25, 1, 26, 3);
        ResearchSamPolicy.BudgetBase base = policy.budgetBase(List.of(kept, planar), 0, 2,
                new double[]{.95, .96}, new double[2], plane);
        assertEquals(BitSet.valueOf(new long[]{1L}), base.owned());
        base.owned().clear();
        assertTrue(base.owned().get(0));

        BitSet ground = new BitSet();
        ground.set(11, 21);
        ground.set(W + 11, W + 21);
        ground.set(2 * W, 10 * W);
        List<InstanceMask> pool = List.of(kept, planar, rectangle(42, 2, 2, 4, 4),
                mask(43, 0, 10, W, H, ground),
                mask(44, 2, 2, 4, 4, BitSet.valueOf(new long[]{9L})));
        int[] eligible = policy.budgetEligible(base, pool, new int[]{1, 2, 3, 4});
        assertArrayEquals(new int[]{4}, eligible);
        ResearchSamPolicy.BudgetOutput result = policy.budgetFinish(base, pool, eligible, new double[]{.80});
        assertEquals(1, result.baseCount());
        assertEquals(1, result.added());
        assertEquals(new ResearchSamPolicy.BudgetGroup(0, new int[]{0}, 2, 2, 4, 4, Double.NaN),
                result.groups().get(0));
        assertEquals(new ResearchSamPolicy.BudgetGroup(4, new int[]{4}, 2, 2, 4, 4, .80),
                result.groups().get(1));
        result.groups().get(0).members()[0] = 123;
        assertArrayEquals(new int[]{0}, result.groups().get(0).members());
        InstanceMask observation = result.observations().get(1);
        assertEquals(44, observation.anchorIndex());
        assertEquals(2, observation.bboxLeft(), 0);
        assertTrue(observation.contains(2, 2));
        assertFalse(observation.contains(3, 2));
        assertTrue(observation.contains(3, 3));
        assertEquals(result.groups().subList(0, result.baseCount()),
                policy.budgetFinish(base, pool, new int[0], new double[0]).groups());
    }

    @Test public void appendsAtMostFourInStableScoreOrderAndSuppressesEarlierDuplicates() {
        ResearchSamPolicy policy = new ResearchSamPolicy();
        ResearchSamPolicy.BudgetBase base = policy.budgetBase(List.of(), 0, 0,
                new double[0], new double[0], new float[W * H]);
        List<InstanceMask> pool = new ArrayList<>();
        pool.add(rectangle(0, 2, 2, 4, 4));
        pool.add(rectangle(1, 2, 2, 4, 4));
        for (int i = 2; i < 8; i++) pool.add(rectangle(i, i * 3, 2, i * 3 + 2, 4));
        int[] eligible = policy.budgetEligible(base, pool, new int[]{1, 0, 2, 3, 4, 5, 6, 7});
        ResearchSamPolicy.BudgetOutput result = policy.budgetFinish(base, pool, eligible,
                new double[]{.90, .90, .79, .81, .80, .95, .80, .80});
        assertEquals(0, result.baseCount());
        assertEquals(4, result.added());
        assertEquals(List.of(5, 1, 3, 4), result.groups().stream().map(
                ResearchSamPolicy.BudgetGroup::seed).toList());
        assertEquals(List.of(5, 1, 3, 4), result.observations().stream().map(
                InstanceMask::anchorIndex).toList());
    }

    private static InstanceMask rectangle(int anchor, int l, int t, int r, int b) {
        BitSet bits = new BitSet();
        bits.set(0, (r - l) * (b - t));
        return mask(anchor, l, t, r, b, bits);
    }

    private static InstanceMask mask(int anchor, int l, int t, int r, int b, BitSet bits) {
        return new InstanceMask(W, H, l, t, r, b, bits.cardinality(), anchor,
                0, 0, W, H, .5f, bits);
    }
}
