package kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

import org.opencv.calib3d.Calib3d;
import org.opencv.core.CvType;
import org.opencv.core.Mat;
import org.opencv.core.MatOfByte;
import org.opencv.core.MatOfFloat;
import org.opencv.core.MatOfPoint;
import org.opencv.core.MatOfPoint2f;
import org.opencv.core.Size;
import org.opencv.core.TermCriteria;
import org.opencv.imgproc.Imgproc;
import org.opencv.video.Video;

/** Anonymous SAM foreground tracker in research-frame pixels. Call serially in capture order. */
public final class ResearchSamFlow implements AutoCloseable {
    public record Box(long id, float left, float top, float right, float bottom,
                      boolean observed, long observationAgeNs) {}

    // The research expiry comparison includes a 1e-8 second tolerance.
    private static final long MAX_AGE_NS = 650_000_010L;
    private static final int MAX_CORNERS = 48;
    private static final int MIN_FLOW_POINTS = 6;
    private static final double MATCH_MARGIN = .05;
    private static final Comparator<Pair> PAIR_ORDER = Comparator.comparingDouble((Pair p) -> p.cost)
            .thenComparingInt(p -> p.track).thenComparingInt(p -> p.observation);

    private final ArrayList<Track> tracks = new ArrayList<>();
    private long nextId = 1;
    private boolean hasCapture;
    private long lastCaptureNs;
    private int width, height;
    private Mat previousGray;
    private CornerPicker cornerPicker;
    private Flow flow;

    /** The CV_8UC1 frame is borrowed; only an owned copy can be used on the next update. */
    public List<Box> update(long captureNs, Mat gray, List<InstanceMask> observations) {
        int w = gray.cols(), h = gray.rows();
        if (hasCapture && (captureNs <= lastCaptureNs || w != width || h != height)) {
            tracks.clear();
            releasePrevious();
        }
        lastCaptureNs = captureNs;
        hasCapture = true;
        width = w;
        height = h;
        tracks.removeIf(track -> {
            long age = captureNs - track.lastObservedNs;
            return age < 0 || age > MAX_AGE_NS;
        });
        if (previousGray != null && !tracks.isEmpty()) {
            if (flow == null) flow = new Flow();
            flow.move(tracks, previousGray, gray, w, h);
        } else {
            for (Track track : tracks) track.flowValid = false;
        }

        int observationCount = observations == null ? 0 : observations.size();
        ArrayList<Track> emitted = new ArrayList<>(Math.max(observationCount, tracks.size()));
        if (observationCount != 0) {
            observe(captureNs, gray, observations, observationCount, emitted);
        }

        boolean keepGray = false;
        for (Track track : tracks) {
            keepGray |= track.pointCount >= MIN_FLOW_POINTS;
            if (track.lastObservedNs == captureNs || !track.flowValid) continue;
            boolean overlaps = false;
            // Research suppression compares against everything already emitted, including flow-only boxes.
            for (Track shown : emitted) {
                if (iou(track.bounds, shown.bounds) >= .6) {
                    overlaps = true;
                    break;
                }
            }
            if (!overlaps) emitted.add(track);
        }
        if (keepGray) {
            if (previousGray == null) previousGray = new Mat();
            gray.copyTo(previousGray);
        } else {
            releasePrevious();
        }

        if (emitted.isEmpty()) return List.of();
        ArrayList<Box> output = new ArrayList<>(emitted.size());
        for (Track track : emitted) {
            Bounds a = track.bounds;
            long age = captureNs - track.lastObservedNs;
            output.add(new Box(track.id, (float) a.left, (float) a.top, (float) a.right,
                    (float) a.bottom, age == 0, age));
        }
        return output;
    }

    private void observe(long captureNs, Mat gray, List<InstanceMask> observations,
                         int observationCount, ArrayList<Track> emitted) {
        Bounds[] bounds = null;
        Track[] assigned = null;
        if (!tracks.isEmpty()) {
            bounds = new Bounds[observationCount];
            int i = 0;
            for (InstanceMask mask : observations) bounds[i++] = observedBounds(mask);
            assigned = associate(bounds);
        }
        int j = 0;
        for (InstanceMask mask : observations) {
            Track track = assigned == null ? null : assigned[j];
            if (track == null) {
                track = new Track(nextId++);
                tracks.add(track);
            }
            track.bounds = bounds == null ? observedBounds(mask) : bounds[j];
            track.lastObservedNs = captureNs;
            track.flowValid = true;
            if (mask.area() > 0) {
                if (cornerPicker == null) cornerPicker = new CornerPicker();
                cornerPicker.pick(gray, mask, track, width, height);
            } else {
                track.pointCount = 0;
            }
            emitted.add(track);
            j++;
        }
    }

    private static Bounds observedBounds(InstanceMask mask) {
        return new Bounds(mask.bboxLeft(), mask.bboxTop(), mask.bboxRight(), mask.bboxBottom());
    }

    private Track[] associate(Bounds[] observations) {
        Track[] assigned = new Track[observations.length];

        ArrayList<Pair> pairs = new ArrayList<>();
        for (int i = 0; i < tracks.size(); i++) {
            Bounds a = tracks.get(i).bounds;
            double area = Math.max(1, a.area());
            double normalizerX = Math.max(8, 2 * (a.right - a.left));
            double normalizerY = Math.max(8, 2 * (a.bottom - a.top));
            int start = pairs.size();
            double best = Double.POSITIVE_INFINITY, second = Double.POSITIVE_INFINITY;
            for (int j = 0; j < observations.length; j++) {
                Bounds b = observations[j];
                double overlap = iou(a, b);
                if (overlap < .15) continue;
                double ratio = b.area() / area;
                if (ratio < .45 || ratio > 2.5) continue;
                double error = Math.hypot(((a.left + a.right) - (b.left + b.right)) / normalizerX,
                        ((a.top + a.bottom) - (b.top + b.bottom)) / normalizerY);
                if (error > .8) continue;
                double cost = 1 - overlap + .2 * error + .1 * Math.abs(Math.log(ratio));
                pairs.add(new Pair(cost, i, j));
                if (cost < best) {
                    second = best;
                    best = cost;
                } else if (cost < second) {
                    second = cost;
                }
            }
            if (second - best < MATCH_MARGIN) pairs.subList(start, pairs.size()).clear();
        }

        pairs.sort(PAIR_ORDER);
        Pair[] firstByObservation = new Pair[observations.length];
        for (int i = pairs.size() - 1; i >= 0; i--) {
            Pair p = pairs.get(i);
            p.nextForObservation = firstByObservation[p.observation];
            firstByObservation[p.observation] = p;
        }
        boolean[] takenTracks = new boolean[tracks.size()];
        for (Pair p : pairs) {
            if (takenTracks[p.track] || assigned[p.observation] != null) continue;
            Pair first = firstByObservation[p.observation];
            while (first != null && takenTracks[first.track]) first = first.nextForObservation;
            firstByObservation[p.observation] = first;
            Pair rival = first == p ? p.nextForObservation : first;
            while (rival != null && takenTracks[rival.track]) rival = rival.nextForObservation;
            if (rival != null && rival.cost - p.cost < MATCH_MARGIN) continue;
            takenTracks[p.track] = true;
            assigned[p.observation] = tracks.get(p.track);
        }
        return assigned;
    }

    private static double iou(Bounds a, Bounds b) {
        double intersection = Math.max(0, Math.min(a.right, b.right) - Math.max(a.left, b.left))
                * Math.max(0, Math.min(a.bottom, b.bottom) - Math.max(a.top, b.top));
        return intersection / Math.max(1e-9, a.area() + b.area() - intersection);
    }

    private void releasePrevious() {
        if (previousGray != null) {
            previousGray.release();
            previousGray = null;
        }
    }

    /** Releases native storage and resets the tracker for reuse. */
    @Override public void close() {
        tracks.clear();
        hasCapture = false;
        nextId = 1;
        releasePrevious();
        if (cornerPicker != null) {
            cornerPicker.release();
            cornerPicker = null;
        }
        if (flow != null) {
            flow.release();
            flow = null;
        }
    }

    private record Bounds(double left, double top, double right, double bottom) {
        double area() { return Math.max(0, right - left) * Math.max(0, bottom - top); }

        Bounds transform(double[] m) {
            double xl = m[0] * left, xr = m[0] * right, xt = m[1] * top, xb = m[1] * bottom;
            double yl = m[3] * left, yr = m[3] * right, yt = m[4] * top, yb = m[4] * bottom;
            return new Bounds(Math.min(xl, xr) + Math.min(xt, xb) + m[2],
                    Math.min(yl, yr) + Math.min(yt, yb) + m[5],
                    Math.max(xl, xr) + Math.max(xt, xb) + m[2],
                    Math.max(yl, yr) + Math.max(yt, yb) + m[5]);
        }
    }

    private static final class Track {
        final long id;
        Bounds bounds;
        long lastObservedNs;
        boolean flowValid;
        float[] points;
        int pointCount;

        Track(long id) { this.id = id; }
    }

    private static final class Pair {
        final double cost;
        final int track, observation;
        Pair nextForObservation;

        Pair(double cost, int track, int observation) {
            this.cost = cost;
            this.track = track;
            this.observation = observation;
        }
    }

    private static final class CornerPicker {
        private final Mat mask = new Mat();
        private final MatOfPoint corners = new MatOfPoint();
        private final int[] xy = new int[2 * MAX_CORNERS];
        private byte[] pixels = new byte[0];

        void pick(Mat gray, InstanceMask observation, Track track, int width, int height) {
            if (pixels.length != width * height) pixels = new byte[width * height];
            mask.create(height, width, CvType.CV_8UC1);
            observation.forEachPixel((x, y) -> pixels[y * width + x] = (byte) 255);
            mask.put(0, 0, pixels);
            for (int y = observation.maskTop(); y < observation.maskBottomExclusive(); y++) {
                int row = y * width;
                Arrays.fill(pixels, row + observation.maskLeft(), row + observation.maskRightExclusive(), (byte) 0);
            }
            Imgproc.goodFeaturesToTrack(gray, corners, MAX_CORNERS, .01, 4, mask, 5, false, .04);
            track.pointCount = (int) corners.total();
            if (track.pointCount == 0) return;
            corners.get(0, 0, xy);
            if (track.points == null) track.points = new float[2 * MAX_CORNERS];
            for (int i = 0; i < 2 * track.pointCount; i++) track.points[i] = xy[i];
        }

        void release() {
            corners.release();
            mask.release();
        }
    }

    private static final class Flow {
        private static final Size WINDOW = new Size(21, 21);
        private static final TermCriteria CRITERIA = new TermCriteria(TermCriteria.COUNT | TermCriteria.EPS, 20, .03);

        private final MatOfPoint2f from = new MatOfPoint2f();
        private final MatOfPoint2f to = new MatOfPoint2f();
        private final MatOfPoint2f back = new MatOfPoint2f();
        private final MatOfByte forwardStatus = new MatOfByte();
        private final MatOfByte backwardStatus = new MatOfByte();
        private final MatOfFloat errors = new MatOfFloat();
        private final MatOfPoint2f fitFrom = new MatOfPoint2f();
        private final MatOfPoint2f fitTo = new MatOfPoint2f();
        private final Mat inliers = new Mat();
        private final byte[] inlierFlags = new byte[MAX_CORNERS];
        private final double[] transform = new double[6];
        private final float[] fitSource = new float[2 * MAX_CORNERS];
        private float[] source = new float[0], target, roundTrip;
        private byte[] forwardFlags, backwardFlags;

        void move(List<Track> tracks, Mat previous, Mat gray, int width, int height) {
            int count = 0;
            for (Track track : tracks) {
                track.flowValid = false;
                if (track.pointCount >= MIN_FLOW_POINTS) count += track.pointCount;
            }
            if (count == 0) return;
            if (count * 2 > source.length) {
                int capacity = Math.max(count, source.length);
                source = new float[2 * capacity];
                target = new float[2 * capacity];
                roundTrip = new float[2 * capacity];
                forwardFlags = new byte[capacity];
                backwardFlags = new byte[capacity];
            }
            int offset = 0;
            for (Track track : tracks) {
                if (track.pointCount < MIN_FLOW_POINTS) continue;
                System.arraycopy(track.points, 0, source, 2 * offset, 2 * track.pointCount);
                offset += track.pointCount;
            }
            // LK is independent per point; batch tracks to build each frame pyramid once per direction.
            from.alloc(count);
            from.put(0, 0, source);
            lk(previous, gray, from, to, forwardStatus);
            if (to.empty()) return;
            lk(gray, previous, to, back, backwardStatus);
            if (back.empty()) return;
            to.get(0, 0, target);
            back.get(0, 0, roundTrip);
            forwardStatus.get(0, 0, forwardFlags);
            backwardStatus.get(0, 0, backwardFlags);

            offset = 0;
            for (Track track : tracks) {
                int pointCount = track.pointCount;
                if (pointCount < MIN_FLOW_POINTS) continue;
                moveTrack(track, offset, pointCount, width, height);
                offset += pointCount;
            }
        }

        private void lk(Mat before, Mat after, MatOfPoint2f input, MatOfPoint2f output, MatOfByte status) {
            Video.calcOpticalFlowPyrLK(before, after, input, output, status, errors,
                    WINDOW, 3, CRITERIA, 0, 1e-4);
        }

        private void moveTrack(Track track, int offset, int pointCount, int width, int height) {
            int good = 0;
            for (int i = offset; i < offset + pointCount; i++) {
                if (forwardFlags[i] == 0 || backwardFlags[i] == 0) continue;
                int index = 2 * i;
                float x = target[index], y = target[index + 1];
                float dx = roundTrip[index] - source[index], dy = roundTrip[index + 1] - source[index + 1];
                if (!(dx * dx + dy * dy <= 1.5f * 1.5f && x >= 0 && x < width && y >= 0 && y < height)) continue;
                fitSource[2 * good] = source[index];
                fitSource[2 * good + 1] = source[index + 1];
                track.points[2 * good] = x;
                track.points[2 * good + 1] = y;
                good++;
            }
            track.pointCount = good;
            if (good < MIN_FLOW_POINTS) return;

            fitFrom.alloc(good);
            fitTo.alloc(good);
            fitFrom.put(0, 0, fitSource);
            fitTo.put(0, 0, track.points);
            Mat affine = Calib3d.estimateAffinePartial2D(fitFrom, fitTo, inliers,
                    Calib3d.RANSAC, 2.5, 200L, .99, 10L);
            try {
                if (affine.empty()) return;
                inliers.get(0, 0, inlierFlags);
                int count = 0;
                for (int i = 0; i < good; i++) if (inlierFlags[i] != 0) count++;
                if (5 * count < 3 * good) return;
                affine.get(0, 0, transform);
                double scale = Math.hypot(transform[0], transform[1]);
                if (!(scale >= .7 && scale <= 1.5)) return;

                Bounds raw = track.bounds.transform(transform);
                double cx = (raw.left + raw.right) / 2, cy = (raw.top + raw.bottom) / 2;
                if (cx < 0 || cx >= width || cy < 0 || cy >= height) {
                    track.bounds = raw;
                } else {
                    track.bounds = new Bounds(Math.max(0, raw.left), Math.max(0, raw.top),
                            Math.min(width, raw.right), Math.min(height, raw.bottom));
                    if (track.bounds.area() <= 1) return;
                    track.flowValid = true;
                }
                int kept = 0;
                for (int i = 0; i < good; i++) {
                    if (inlierFlags[i] == 0) continue;
                    track.points[2 * kept] = track.points[2 * i];
                    track.points[2 * kept + 1] = track.points[2 * i + 1];
                    kept++;
                }
                track.pointCount = kept;
            } finally {
                affine.release();
            }
        }

        void release() {
            inliers.release();
            fitTo.release();
            fitFrom.release();
            errors.release();
            backwardStatus.release();
            forwardStatus.release();
            back.release();
            to.release();
            from.release();
        }
    }
}
