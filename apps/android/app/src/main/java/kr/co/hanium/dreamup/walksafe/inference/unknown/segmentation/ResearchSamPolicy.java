package kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;

/** Observed boxes and foreground for the frozen research policies. */
final class ResearchSamPolicy {
    private TemporalSamPolicy parts = new TemporalSamPolicy();
    private int width, height;
    private long timeOriginNs;
    private long rgbPolicyNanos, semanticExtensionNanos, partsNanos;

    long rgbPolicyNanos() { return rgbPolicyNanos; }
    long semanticExtensionNanos() { return semanticExtensionNanos; }
    long partsNanos() { return partsNanos; }

    void reset() {
        parts = new TemporalSamPolicy();
        width = height = 0;
        rgbPolicyNanos = semanticExtensionNanos = partsNanos = 0;
    }

    /** RGB200 and raw100 are prefixes of pool; ranker outputs follow the same indices. */
    List<InstanceMask> select(List<InstanceMask> pool, int rawCount, int rgbCount,
                              double[] whole, double[] surface, double[] semantic,
                              float[] rgbPlane, long captureNs) {
        rgbPolicyNanos = semanticExtensionNanos = partsNanos = 0;
        if (!pool.isEmpty()) {
            if (width == 0) timeOriginNs = captureNs;
            width = pool.get(0).imageWidth();
            height = pool.get(0).imageHeight();
        }
        if (width == 0) return List.of();
        double time = (captureNs - timeOriginNs) / 1e9;
        if (pool.isEmpty()) {
            long start = System.nanoTime();
            parts.update(time, width, height, List.of());
            partsNanos = System.nanoTime() - start;
            return List.of();
        }

        long start = System.nanoTime();
        Frame frame = new Frame(pool, width, height, rgbPlane);
        List<EvidenceSamFusion.Mask> raw = rawMasks(frame, rawCount);
        List<Group> current = rgbGroups(frame, raw, rgbCount, whole, surface);
        rgbPolicyNanos = System.nanoTime() - start;

        start = System.nanoTime();
        extend(frame, current, semantic);

        List<InstanceMask> result = new ArrayList<>(current.size());
        for (Group group : current) {
            if (group.area(frame) > 0) result.add(materialize(frame, group));
        }
        semanticExtensionNanos = System.nanoTime() - start;

        start = System.nanoTime();
        List<TemporalSamPolicy.Part> moments = new ArrayList<>(rawCount);
        for (EvidenceSamFusion.Mask mask : raw) moments.add(part(mask));
        List<TemporalSamPolicy.Group> tracked = parts.update(time, width, height, moments);
        for (TemporalSamPolicy.Group group : tracked) {
            if (group.predicted() || group.members().isEmpty()) continue;
            Box box = new Box(group.l(), group.t(), group.r(), group.b());
            boolean duplicate = false;
            // Match only current semantic80 groups, not earlier additions from this tracker.
            for (Group g : current) {
                if (box.iou(g.box) >= .60) {
                    duplicate = true;
                    break;
                }
            }
            if (!duplicate) {
                // Replay emits the initiating stem/rod first, or the currently observed
                // fallback mask alone. It never substitutes the tracker ID for a SAM anchor.
                Group observed = new Group(group.members().get(0), box, members(group.members()));
                if (observed.area(frame) > 0) result.add(materialize(frame, observed));
            }
        }
        partsNanos = System.nanoTime() - start;
        return result;
    }

    static final class BudgetBase {
        private final Frame frame;
        private final List<Group> groups;
        private final BitSet owned = new BitSet();

        private BudgetBase(Frame frame, List<Group> groups) {
            this.frame = frame;
            this.groups = List.copyOf(groups);
            for (Group group : groups) owned.or(group.members);
        }

        /** Mask indices, not SAM anchor IDs. The caller maps them back through the high pool. */
        BitSet owned() { return (BitSet) owned.clone(); }
    }

    record BudgetGroup(int seed, int[] members, int left, int top, int right, int bottom,
                       double semanticScore) {
        BudgetGroup { members = members.clone(); }
        @Override public int[] members() { return members.clone(); }

        @Override public boolean equals(Object other) {
            return other instanceof BudgetGroup g && seed == g.seed && left == g.left &&
                    top == g.top && right == g.right && bottom == g.bottom &&
                    Double.compare(semanticScore, g.semanticScore) == 0 &&
                    Arrays.equals(members, g.members);
        }

        @Override public int hashCode() {
            int hash = 31 * seed + Arrays.hashCode(members);
            hash = 31 * hash + left;
            hash = 31 * hash + top;
            hash = 31 * hash + right;
            hash = 31 * hash + bottom;
            return 31 * hash + Double.hashCode(semanticScore);
        }
    }

    record BudgetOutput(List<InstanceMask> observations, List<BudgetGroup> groups,
                        int baseCount, int added) {
        BudgetOutput {
            observations = List.copyOf(observations);
            groups = List.copyOf(groups);
        }
    }

    BudgetBase budgetBase(List<InstanceMask> high, int rawCount, int rgbCount,
                          double[] whole, double[] surface, float[] rgbPlane) {
        Frame frame = budgetFrame(List.copyOf(high), rgbPlane);
        if (rgbCount == 0) return new BudgetBase(frame, List.of());
        return new BudgetBase(frame, rgbGroups(frame, rawMasks(frame, rawCount), rgbCount,
                whole, surface));
    }

    /** The inspected indices are the successful decodes in Raw44 priority order. */
    int[] budgetEligible(BudgetBase base, List<InstanceMask> boundedPool, int[] inspected) {
        if (inspected.length == 0) return inspected;
        Frame frame = budgetFrame(boundedPool, base.frame.plane);
        int[] eligible = new int[inspected.length];
        int count = 0;
        for (int i : inspected) {
            // Frozen Python compares float(np.float32(mean)) >= .8, not >= .8f.
            if (frame.planeMean(frame.bits(i), frame.area(i)) >= .80 || frame.openGround(i) ||
                    budgetDuplicate(frame, i, base.frame, base.groups)) continue;
            eligible[count++] = i;
        }
        return count == eligible.length ? eligible : Arrays.copyOf(eligible, count);
    }

    /** Probabilities are aligned with eligible, not with boundedPool. */
    BudgetOutput budgetFinish(BudgetBase base, List<InstanceMask> boundedPool, int[] eligible,
                              double[] probabilities) {
        Frame frame = budgetFrame(boundedPool, base.frame.plane);
        int baseCount = base.groups.size();
        int capacity = baseCount + Math.min(4, eligible.length);
        List<BudgetGroup> details = new ArrayList<>(capacity);
        List<InstanceMask> observations = new ArrayList<>(capacity);
        for (Group group : base.groups) {
            addBudgetObservation(base.frame, group, Double.NaN, details, observations);
        }

        List<Group> appended = new ArrayList<>(Math.min(4, eligible.length));
        int[] order = descending(probabilities, eligible.length, true);
        for (int pos = 0; pos < eligible.length && appended.size() < 4; pos++) {
            int k = order[pos];
            if (!(probabilities[k] >= .80)) break;
            int i = eligible[k];
            // Eligibility already excluded duplicates of the immutable base. The frozen
            // append pass also excludes duplicates of earlier semantic additions.
            if (budgetDuplicate(frame, i, frame, appended)) continue;
            Group group = new Group(i, frame.boxes[i], null);
            appended.add(group);
            addBudgetObservation(frame, group, probabilities[k], details, observations);
        }
        return new BudgetOutput(observations, details, baseCount, appended.size());
    }

    private static Frame budgetFrame(List<InstanceMask> pool, float[] plane) {
        return pool.isEmpty() ? new Frame(pool, 0, 0, plane) :
                new Frame(pool, pool.get(0).imageWidth(), pool.get(0).imageHeight(), plane);
    }

    private static boolean budgetDuplicate(Frame candidate, int i, Frame reference,
                                           List<Group> groups) {
        for (Group group : groups) {
            if (candidate.boxes[i].iou(group.box) < .80) continue;
            int intersection = overlap(candidate.words(i), group.words(reference));
            if (intersection / (double) Math.max(1, candidate.area(i) + group.area(reference) -
                    intersection) >= .90) return true;
        }
        return false;
    }

    private static void addBudgetObservation(Frame frame, Group group, double score,
                                             List<BudgetGroup> details,
                                             List<InstanceMask> observations) {
        if (group.area(frame) == 0) {
            throw new IllegalStateException("Budget group has no foreground: " + group.seed);
        }
        Box b = group.box;
        details.add(new BudgetGroup(group.seed, group.orderedMembers(),
                (int) b.l, (int) b.t, (int) b.r, (int) b.b, score));
        observations.add(materialize(frame, group));
    }

    private static List<EvidenceSamFusion.Mask> rawMasks(Frame frame, int rawCount) {
        List<EvidenceSamFusion.Mask> raw = new ArrayList<>(rawCount);
        for (int i = 0; i < rawCount; i++) {
            EvidenceSamFusion.Mask mask = new EvidenceSamFusion.Mask(frame.pool.get(i), frame.bits(i));
            raw.add(mask);
            frame.words[i] = mask.words;
        }
        return raw;
    }

    private static List<Group> rgbGroups(Frame frame, List<EvidenceSamFusion.Mask> raw,
                                         int rgbCount, double[] whole, double[] surface) {
        // Isolated v10 baseline: stateless, with no known detections.
        List<EvidenceSamFusion.Candidate> baseline =
                EvidenceSamFusion.select(frame.width, frame.height, raw);
        List<Group> ranked = promote(frame, baseline, rgbCount, whole, surface);
        ranked.removeIf(g -> frame.planeMean(g.bits(frame), g.area(frame)) >= .80);
        return dedup(frame, ranked, whole, surface);
    }

    /** v16 preserves the v10 envelope and all members when promoting a matching raw seed. */
    private static List<Group> promote(Frame frame, List<EvidenceSamFusion.Candidate> baseline,
                                       int count, double[] whole, double[] surface) {
        List<Group> groups = new ArrayList<>();
        int[] order = descending(whole, count, false);
        for (int pos = 0; pos < count; pos++) {
            int i = order[pos];
            if (whole[i] < .90 || surface[i] >= 1.01 || frame.openGround(i)) continue;
            Box box = frame.boxes[i];
            boolean duplicate = false;
            for (Group group : groups) {
                if (box.iou(group.box) > .80 && frame.overlap(i, group.seed) >
                        .85 * Math.min(frame.area(i), frame.area(group.seed))) {
                    duplicate = true;
                    break;
                }
            }
            if (!duplicate) groups.add(new Group(i, box, null));
        }
        for (EvidenceSamFusion.Candidate candidate : baseline) {
            int i = candidate.seed();
            if (surface[i] >= 1.01) continue;
            EvidenceSamFusion.Box b = candidate.box();
            Box box = new Box(b.l(), b.t(), b.r(), b.b());
            Group match = null;
            for (Group group : groups) {
                int j = group.seed;
                if (i == j || (box.iou(group.box) > .80 &&
                        frame.overlap(i, j) >= .85 * Math.min(frame.area(i), frame.area(j)))) {
                    match = group;
                    break;
                }
            }
            Group old = new Group(i, box, members(candidate.members()));
            old.baselineOrder = candidate.members();
            if (match == null) groups.add(old);
            else match.absorb(old);
        }
        return groups;
    }

    /** Laminar v25, duplicates_only=True. Its surface gate is independent of v16's. */
    private static List<Group> dedup(Frame frame, List<Group> groups,
                                     double[] whole, double[] surface) {
        int n = groups.size();
        if (n < 2) return groups;
        int[] owners = new int[n];
        Arrays.fill(owners, -1);
        // Parent selection reads only untouched groups. Child traversal order is immaterial:
        // every candidate sees the same masks, boxes, probabilities and parent ordinal.
        for (int i = 0; i < n; i++) {
            Group child = groups.get(i);
            int childArea = child.area(frame);
            if (childArea == 0) continue;
            double bestScore = Double.NEGATIVE_INFINITY, bestShare = 0;
            for (int j = 0; j < n; j++) {
                Group parent = groups.get(j);
                if (i == j || surface[parent.seed] >= .85) continue;
                int parentArea = parent.area(frame);
                if (parentArea < childArea || (parentArea == childArea && j > i) ||
                        parent.box.iou(child.box) < .80) continue;
                int overlap = overlap(parent.words(frame), child.words(frame));
                if (overlap / (double) Math.max(1, parentArea + childArea - overlap) < .90) continue;
                double score = whole[parent.seed], share = overlap / (double) childArea;
                if (owners[i] < 0 || score > bestScore || (score == bestScore && share > bestShare)) {
                    owners[i] = j;
                    bestScore = score;
                    bestShare = share;
                }
            }
        }
        List<Group> result = new ArrayList<>(n);
        Group[] byRoot = new Group[n];
        for (int i = 0; i < n; i++) {
            int root = i;
            // Edges strictly increase area or decrease ordinal, so a cycle is impossible.
            while (owners[root] >= 0) root = owners[root];
            Group child = groups.get(i), anchor = groups.get(root);
            if (root != i && (anchor.box.intersection(child.box) == 0 ||
                    overlap(anchor.words(frame), child.words(frame)) < .95 * child.area(frame))) {
                root = i;
                anchor = child;
            }
            Group combined = byRoot[root];
            if (combined == null) {
                combined = new Group(anchor.seed, anchor.box, (BitSet) anchor.members.clone());
                byRoot[root] = combined;
                result.add(combined);
            }
            if (root != i) combined.absorb(child);
        }
        return result;
    }

    /** Semantic80 extends the immutable RGB200 results but never replaces their boxes or members. */
    private static void extend(Frame frame, List<Group> groups, double[] semantic) {
        BitSet owned = new BitSet();
        for (Group group : groups) owned.or(group.members);
        int size = frame.pool.size();
        int[] order = descending(semantic, size, true);
        for (int pos = 0; pos < size; pos++) {
            int i = order[pos];
            if (semantic[i] < .80 || owned.get(i) || frame.openGround(i) ||
                    !(frame.planeMean(frame.bits(i), frame.area(i)) < .80)) continue;
            Box box = frame.boxes[i];
            int area = frame.area(i);
            boolean duplicate = false;
            for (Group group : groups) {
                if (box.iou(group.box) < .80) continue;
                int overlap = overlap(frame.words(i), group.words(frame));
                if (overlap / (double) Math.max(1, area + group.area(frame) - overlap) >= .90) {
                    duplicate = true;
                    break;
                }
            }
            if (!duplicate) groups.add(new Group(i, box, null));
        }
    }

    /**
     * NumPy 2.3.5 on the replay machine uses a bitonic argsort for the RGB200
     * double array. Equal scores keep their lanes at each exchange, not their
     * input order across the network. Semantic80 explicitly requests stable
     * argsort, so its equivalent order uses the original ordinal as a tiebreak.
     */
    private static int[] descending(double[] scores, int size, boolean stable) {
        int padded = size < 2 ? size : Integer.highestOneBit(size - 1) << 1;
        int[] ids = new int[padded];
        boolean ordered = true;
        for (int i = 0; i < size; i++) {
            ids[i] = i;
            if (i > 0 && ordered && after(scores, i - 1, i, size, stable)) ordered = false;
        }
        if (ordered) return ids;
        Arrays.fill(ids, size, padded, size);
        for (int block = 2; block <= padded; block <<= 1) {
            for (int start = 0; start < padded; start += block) {
                int half = block / 2, end = start + block;
                for (int i = 0; i < half; i++) {
                    exchange(scores, ids, start + i, end - 1 - i, size, stable);
                }
                for (int step = half / 2; step > 0; step /= 2) {
                    for (int i = start; i < end; i += step * 2) {
                        for (int j = i; j < i + step; j++) {
                            exchange(scores, ids, j, j + step, size, stable);
                        }
                    }
                }
            }
        }
        return ids;
    }

    private static void exchange(double[] scores, int[] ids, int left, int right,
                                 int size, boolean stable) {
        int a = ids[left], b = ids[right];
        if (after(scores, a, b, size, stable)) {
            ids[left] = b;
            ids[right] = a;
        }
    }

    private static boolean after(double[] scores, int a, int b, int size, boolean stable) {
        if (b == size) return false;
        if (a == size) return true;
        double x = scores[a], y = scores[b];
        if (x == y) return stable && a > b;
        return x < y || (Double.isNaN(x) && (!Double.isNaN(y) || (stable && a > b)));
    }

    private static BitSet members(List<Integer> ids) {
        BitSet members = new BitSet();
        for (int id : ids) members.set(id);
        return members;
    }

    private static TemporalSamPolicy.Part part(EvidenceSamFusion.Mask mask) {
        EvidenceSamFusion.Box box = mask.box;
        long sx = 0, sy = 0, sxx = 0, syy = 0, sxy = 0;
        for (EvidenceSamFusion.Run run : mask.runs) {
            long l = run.l(), r = run.r(), y = run.y(), n = r - l;
            long sum = n * (l + r - 1) / 2;
            sx += sum;
            sy += n * y;
            sxx += squarePrefix(r) - squarePrefix(l);
            syy += n * y * y;
            sxy += y * sum;
        }
        long n = mask.area;
        double denom = n * n;
        return new TemporalSamPolicy.Part(box.l(), box.t(), box.r(), box.b(), n,
                (float) (sx / (double) n + .5), (float) (sy / (double) n + .5),
                (float) ((sxx * n - sx * sx) / denom), (float) ((syy * n - sy * sy) / denom),
                (float) ((sxy * n - sx * sy) / denom));
    }

    private static long squarePrefix(long end) {
        return (end - 1) * end * (2 * end - 1) / 6;
    }

    private static InstanceMask materialize(Frame frame, Group group) {
        InstanceMask seed = frame.pool.get(group.seed);
        // Crop to the observed foreground rather than the envelope: the v10 shape box
        // may trim a component, and the part track's display box may have margins.
        int left = frame.width, top = frame.height, right = 0, bottom = 0;
        for (int i = group.members.nextSetBit(0); i >= 0; i = group.members.nextSetBit(i + 1)) {
            InstanceMask mask = frame.pool.get(i);
            left = Math.min(left, mask.maskLeft());
            top = Math.min(top, mask.maskTop());
            right = Math.max(right, mask.maskRightExclusive());
            bottom = Math.max(bottom, mask.maskBottomExclusive());
        }
        BitSet foreground = group.bits(frame);
        int stride = right - left;
        BitSet crop = new BitSet(stride * (bottom - top));
        for (int bit = foreground.nextSetBit(0); bit >= 0;) {
            int row = bit / frame.width, rowOffset = row * frame.width;
            int end = Math.min(rowOffset + frame.width, foreground.nextClearBit(bit));
            int dst = (row - top) * stride - rowOffset - left;
            crop.set(bit + dst, end + dst);
            bit = foreground.nextSetBit(end);
        }
        Box b = group.box;
        return new InstanceMask(frame.width, frame.height, left, top, right, bottom,
                group.area(frame), seed.anchorIndex(), b.l, b.t, b.r, b.b, seed.score(), crop);
    }

    private static int overlap(long[] a, long[] b) {
        int count = 0;
        for (int i = 0, n = Math.min(a.length, b.length); i < n; i++) {
            count += Long.bitCount(a[i] & b[i]);
        }
        return count;
    }

    private record Box(float l, float t, float r, float b) {
        double area() { return ((double) r - l) * ((double) b - t); }

        Box union(Box q) {
            return new Box(Math.min(l, q.l), Math.min(t, q.t), Math.max(r, q.r), Math.max(b, q.b));
        }

        double intersection(Box q) {
            return Math.max(0, (double) Math.min(r, q.r) - Math.max(l, q.l)) *
                    Math.max(0, (double) Math.min(b, q.b) - Math.max(t, q.t));
        }

        double iou(Box q) {
            double both = intersection(q);
            return both / Math.max(1, area() + q.area() - both);
        }
    }

    private static final class Group {
        final int seed;
        final BitSet members;
        // Frozen v25 preserves input member order only on its no-op (n < 2) path.
        private List<Integer> baselineOrder;
        Box box;
        private BitSet foreground;
        private long[] packed;
        private int area = -1;

        Group(int seed, Box box, BitSet members) {
            this.seed = seed;
            this.box = box;
            this.members = members == null ? new BitSet() : members;
            if (members == null) this.members.set(seed);
        }

        int[] orderedMembers() {
            int[] result = new int[members.cardinality()];
            if (baselineOrder != null) {
                for (int i = 0; i < result.length; i++) result[i] = baselineOrder.get(i);
            } else {
                int j = 0;
                for (int i = members.nextSetBit(0); i >= 0; i = members.nextSetBit(i + 1)) {
                    result[j++] = i;
                }
            }
            return result;
        }

        void absorb(Group other) {
            box = box.union(other.box);
            members.or(other.members);
            area = -1;
            foreground = null;
            packed = null;
        }

        BitSet bits(Frame frame) {
            if (foreground == null) {
                int first = members.nextSetBit(0), second = members.nextSetBit(first + 1);
                if (second < 0) {
                    foreground = frame.bits(first);
                    packed = frame.words(first);
                    area = frame.area(first);
                } else {
                    foreground = (BitSet) frame.bits(first).clone();
                    for (int i = second; i >= 0; i = members.nextSetBit(i + 1)) foreground.or(frame.bits(i));
                }
            }
            return foreground;
        }

        long[] words(Frame frame) {
            BitSet bits = bits(frame);
            if (packed == null) packed = bits.toLongArray();
            return packed;
        }

        int area(Frame frame) {
            BitSet bits = bits(frame);
            if (area < 0) area = bits.cardinality();
            return area;
        }
    }

    private static final class Frame {
        final List<InstanceMask> pool;
        final int width, height;
        final float[] plane;
        final Box[] boxes;
        final long[][] words;
        private final BitSet[] foreground;
        private final byte[] ground;

        Frame(List<InstanceMask> pool, int width, int height, float[] plane) {
            this.pool = pool;
            this.width = width;
            this.height = height;
            this.plane = plane;
            int size = pool.size();
            boxes = new Box[size];
            foreground = new BitSet[size];
            words = new long[size][];
            ground = new byte[size];
            for (int i = 0; i < size; i++) {
                InstanceMask m = pool.get(i);
                boxes[i] = new Box(m.maskLeft(), m.maskTop(), m.maskRightExclusive(), m.maskBottomExclusive());
            }
        }

        int area(int i) { return pool.get(i).area(); }

        BitSet bits(int i) {
            if (foreground[i] == null) {
                BitSet set = new BitSet();
                pool.get(i).forEachPixel((x, y) -> set.set(y * width + x));
                foreground[i] = set;
            }
            return foreground[i];
        }

        long[] words(int i) {
            if (words[i] == null) words[i] = bits(i).toLongArray();
            return words[i];
        }

        int overlap(int i, int j) {
            return i == j ? area(i) : boxes[i].intersection(boxes[j]) == 0 ? 0 :
                    ResearchSamPolicy.overlap(words(i), words(j));
        }

        double planeMean(BitSet bits, int area) {
            return area == 0 ? 1.0 : new PlaneSum(plane, bits).sum(area) / area;
        }

        boolean openGround(int i) {
            if (ground[i] == 0) ground[i] = (byte) (computeOpenGround(i) ? 1 : -1);
            return ground[i] == 1;
        }

        /** Evidence.open_ground from policy_v11 (not the different Java v10 rule). */
        private boolean computeOpenGround(int i) {
            Box box = boxes[i];
            int l = (int) box.l, t = (int) box.t, r = (int) box.r, b = (int) box.b;
            int w = r - l, h = b - t;
            int margin = Math.max(2, (int) Math.rint(Math.max(width, height) / 192.0) * 2 + 1);
            if (area(i) < .50 * Math.max(1, box.area()) || l >= margin || r <= width - margin ||
                    b <= height - margin) return false;
            BitSet bits = bits(i);
            int[] rows = new int[h];
            int left = 0, right = 0;
            for (int y = t; y < b; y++) {
                int offset = y * width;
                int first = bits.nextSetBit(offset), limit = offset + width;
                if (first < 0 || first >= limit) continue;
                if (first - offset < margin) left++;
                if (bits.previousSetBit(limit - 1) - offset >= width - margin) right++;
                int count = 0;
                for (int bit = first; bit >= 0 && bit < limit;) {
                    int end = Math.min(limit, bits.nextClearBit(bit));
                    count += end - bit;
                    bit = bits.nextSetBit(end);
                }
                rows[y - t] = count;
            }
            if (left / (double) h < .20 || right / (double) h < .20) return false;
            int bottom = 0;
            for (int x = l; x < r; x++) {
                for (int y = Math.max(0, height - margin); y < height; y++) {
                    if (bits.get(y * width + x)) {
                        bottom++;
                        break;
                    }
                }
            }
            if (bottom / (double) w < .85) return false;
            double first = 0, prev = 0;
            int widening = 0;
            // np.array_split gives the first h % 5 bands one additional row each.
            for (int k = 0, from = 0; k < 5; k++) {
                int len = h / 5 + (k < h % 5 ? 1 : 0);
                Arrays.sort(rows, from, from + len);
                double median = len == 0 ? 0 : (rows[from + (len - 1) / 2] + rows[from + len / 2]) / 2.0;
                if (k == 0) first = median;
                else if (median >= .95 * prev) widening++;
                prev = median;
                from += len;
            }
            return prev >= .90 * w && first < .65 * Math.max(1, prev) && widening >= 3;
        }
    }

    /** NumPy's contiguous float32 pairwise sum, over the selected pixels in row-major order. */
    private static final class PlaneSum {
        private final float[] plane;
        private final BitSet bits;
        private int pixel;

        PlaneSum(float[] plane, BitSet bits) {
            this.plane = plane;
            this.bits = bits;
            pixel = bits.nextSetBit(0);
        }

        private float next() {
            float value = plane[pixel];
            pixel = bits.nextSetBit(pixel + 1);
            return value;
        }

        float sum(int n) {
            if (n < 8) {
                float total = -0.0f;
                for (int i = 0; i < n; i++) total += next();
                return total;
            }
            if (n <= 128) {
                float a = next(), b = next(), c = next(), d = next();
                float e = next(), f = next(), g = next(), h = next();
                int i = 8;
                for (; i <= n - 8; i += 8) {
                    a += next(); b += next(); c += next(); d += next();
                    e += next(); f += next(); g += next(); h += next();
                }
                float total = ((a + b) + (c + d)) + ((e + f) + (g + h));
                for (; i < n; i++) total += next();
                return total;
            }
            int half = n / 2;
            half -= half % 8;
            return sum(half) + sum(n - half);
        }
    }
}
