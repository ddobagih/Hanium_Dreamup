"""Prepare and compare a bounded replay against WalkMate's frozen PC SAM research.

`prepare` takes the visualization root and writes probe data and references to SCRATCH.
`compare` consumes the PC reference and Android instrumentation result in SCRATCH.
`compare-backends` compares two Android runs, using CPU and the GLES prototype reducer.
All clips start at zero so Java parts and LK receive the same initialization history.
Only this selected footage is read. Original source, observations and results are untouched.
"""
import argparse
import gzip
import hashlib
import json
from pathlib import Path
from statistics import median, quantiles
import struct
import sys
import tempfile
from time import perf_counter_ns


CLIPS = [('scooter', 0, 4.6), ('stone', 0, 5.0), ('cones', 0, 5.0)]


def load(path):
    return json.loads(path.read_text(encoding='utf-8'))


def save(path, item):
    path.write_text(json.dumps(item, separators=(',', ':')) + '\n', encoding='utf-8')


def ns(start):
    return perf_counter_ns() - start


def prepare(research, scratch):
    import cv2
    import numpy as np
    import torch

    source = research / 'sam_overnight_20261125'
    experiment = research / 'sam_video_temporal_20261126_v1'
    sys.path.insert(0, str(source))
    from decoder_v20 import Runtime, Context, dense
    from plane_runtime_v36 import Predict as RGBPredict
    from proto_context_model_v50 import Predict as ContextPredict
    from isolated_baseline import Replay
    from fast_features_v68 import features
    import shared_features_cached_v159 as shared
    from semantic_mask_features_v142 import compute as distribution_features
    from completion_features import predict_export
    from policy_v16 import select
    from laminar_dedup_v25 import merge as dedup
    from trial_shared_plane_v56 import plane_filter
    import low_extension_v64 as extension
    from threadpoolctl import threadpool_limits

    threadpool_limits(4)
    torch.set_num_threads(4)
    cv2.setNumThreads(4)
    runtime = Runtime()
    plane_model = RGBPredict(source / 'plane_v34/best.pt', 'cpu')
    context_model = ContextPredict(source / 'proto_context_v50/best.pt', 'cpu')
    whole, surface, semantic = [load(source / name) for name in ('expanded_v14/whole_ranker.json',
        'expanded_v14/surface_ranker.json', 'semantic_whole_v142/ranker.json')]
    original_features = shared.features
    extension.CONFIGS = {'semantic80': dict(model='semantic', threshold=.8)}
    refs = {c['name']: c['refs'] for c in load(experiment / 'inputs.json')}
    rows = []
    selected = [(i, r) for i, (clip, start, stop) in enumerate(CLIPS) for r in refs[clip] if start <= r['time'] <= stop]
    frozen = [{x['index']: x['variants']['semantic_parts_hybrid']
               for x in load(experiment / 'parts_ablation' / name / 'merged_all5Hz.json')['rows']}
              for name, _, _ in CLIPS]
    scratch.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=scratch) as directory, gzip.open(scratch / 'fastsam-temporal-replay.bin.gz', 'wb', compresslevel=1) as binary:
        java = Replay(directory)
        try:
            binary.write(struct.pack('>II', 0x53524d31, len(selected)))
            for clip, ref in selected:
                path = Path(ref['path'])
                encoded = path.read_bytes()
                assert hashlib.sha256(encoded).hexdigest() == ref['sha256']
                image = cv2.imdecode(np.frombuffer(encoded, dtype=np.uint8), cv2.IMREAD_COLOR)
                h, w = image.shape[:2]
                assert (w, h) == (ref['width'], ref['height'])
                observed = ref['sample5Hz']
                binary.write(struct.pack('>iiqHH?', clip, ref['index'], 1 + round(ref['time'] * 1e9), w, h, observed))
                binary.write(image.tobytes())
                row = dict(clip=clip, index=ref['index'], observed_input=observed,
                           boxes=[[*(b['box']), b['source'] == 'observed', round(b['age_s'] * 1e9)] for b in frozen[clip][ref['index']]])
                if observed:
                    timing = {}
                    t = perf_counter_ns()
                    det, proto = runtime(image)
                    timing['sam_cpu'] = ns(t)
                    binary.write(det.astype('>f4').tobytes())
                    binary.write(proto.astype('>f4').tobytes())
                    t = perf_counter_ns()
                    ctx = Context(det, proto, w, h)
                    full = ctx.classic(threshold=.05, limit=300)
                    raw_idx = ctx.classic()
                    rgb_idx = ctx.classic(limit=200)
                    assert full[:len(raw_idx)] == raw_idx and full[:len(rgb_idx)] == rgb_idx
                    m, s, b = dense(ctx.instances(full), w, h)
                    timing['decode'] = ns(t)
                    anchors = [i for i in full if ctx.cache[i] is not None]
                    raw_count = sum(ctx.cache[i] is not None for i in raw_idx)
                    rgb_count = sum(ctx.cache[i] is not None for i in rgb_idx)
                    row['counts'] = [raw_count, rgb_count, len(m)]
                    row['pool'] = []
                    for i, box, mask in zip(anchors, b, m, strict=True):
                        l, top, r, bottom = map(int, box)
                        roi = mask[top:bottom,l:r]
                        mask_sha = hashlib.sha256(np.packbits(roi.reshape(-1), bitorder='little').tobytes()).hexdigest()
                        row['pool'].append([i, l, top, r, bottom, int(roi.sum()), mask_sha])
                    t = perf_counter_ns()
                    baseline, _ = java.select(w, h, m[:raw_count], s[:raw_count])
                    timing['raw_v10'] = ns(t)
                    t = perf_counter_ns()
                    rgb = plane_model(image)
                    timing['rgb_head'] = ns(t)
                    t = perf_counter_ns()
                    context = context_model(proto, w, h)
                    timing['context_head'] = ns(t)
                    t = perf_counter_ns()
                    x = features(m[:rgb_count], s[:rgb_count], b[:rgb_count], image)
                    base = features(m, s, b, image)
                    timing['features'] = ns(t)
                    t = perf_counter_ns()
                    # v159 uses the same immutable v68 base rows above. Supply the already
                    # computed rows solely to measure the prototype stage in isolation.
                    shared.features = lambda *_: base
                    try:
                        rep = shared.shared_features(m, s, b, image, det, proto, ctx)
                    finally:
                        shared.features = original_features
                    timing['prototype'] = ns(t)
                    t = perf_counter_ns()
                    dist = distribution_features(m, b, rgb, context)
                    timing['distribution'] = ns(t)
                    t = perf_counter_ns()
                    wh, sf = predict_export(whole, x), predict_export(surface, x)
                    pr = predict_export(semantic, np.concatenate([rep, dist], 1))
                    timing['rf'] = ns(t)
                    t = perf_counter_ns()
                    groups = select(m[:rgb_count], s[:rgb_count], b[:rgb_count], baseline, wh, sf, dict(surface_threshold=1.01))
                    groups, _ = plane_filter(m[:rgb_count], groups, rgb, context, 'rgb')
                    groups, _ = dedup(m[:rgb_count], groups, wh, sf, dict(duplicates_only=True))
                    timing['rgb_policy'] = ns(t)
                    t = perf_counter_ns()
                    extension.execute(m, s, b, groups, dict(semantic=pr), rgb)
                    timing['extension'] = ns(t)
                    row['timing_ns'] = timing
                    print(CLIPS[clip][0], ref['index'], row['counts'], flush=True)
                rows.append(row)
        finally:
            java.close()
    save(scratch / 'fastsam-temporal-reference.json', dict(rows=rows, cv2=cv2.__version__, host='CPU FP32 4 threads'))


def iou(a, b):
    area = lambda x: max(0, x[2]-x[0]) * max(0, x[3]-x[1])
    overlap = max(0, min(a[2], b[2]) - max(a[0], b[0])) * max(0, min(a[3], b[3]) - max(a[1], b[1]))
    return overlap / max(1e-9, area(a) + area(b) - overlap)


def matching(expected, actual, cutoff):
    # Same-type one-to-one assignment; use maximum matching, not per-box best-hit counts.
    candidates = [[j for j, a in enumerate(actual) if iou(e, a) >= cutoff] for e in expected]
    owners = {}

    def assign(i, seen):
        for j in candidates[i]:
            if j in seen:
                continue
            seen.add(j)
            if j not in owners or assign(owners[j], seen):
                owners[j] = i
                return True
        return False

    for i in range(len(candidates)):
        assign(i, set())
    return len(owners)


def timings(rows):
    # Drop each clip's first sample; keep cold samples in the raw reports.
    groups = {}
    seen = set()
    for r in rows:
        if not r['observed_input']:
            continue
        if r['clip'] not in seen:
            seen.add(r['clip']); continue
        for k, v in r['timing_ns'].items():
            groups.setdefault(k, []).append(v / 1e6)
    return {k: {'n': len(v), 'p50': round(median(v), 3), 'p95': round(quantiles(v, n=20, method='inclusive')[-1], 3)}
            for k, v in groups.items() if len(v) >= 2}


def compare(scratch):
    reference = load(scratch / 'fastsam-temporal-reference.json')
    android = load(scratch / 'fastsam-temporal-replay-result.json')
    counts = {'observed': [0, 0, 0, 0], 'flow': [0, 0, 0, 0]}
    pool_exact = pool_total = same_stage_counts = same_anchors = frames_with_sam = 0
    different = []
    for ref, got in zip(reference['rows'], android['rows'], strict=True):
        assert [ref[k] for k in ('clip', 'index', 'observed_input')] == [got[k] for k in ('clip', 'index', 'observed_input')]
        if ref['observed_input']:
            frames_with_sam += 1
            same_stage_counts += ref['counts'] == got['counts']
            ea, aa = {m[0]: m for m in ref['pool']}, {m[0]: m for m in got['pool']}
            pool_exact += sum(ea[a] == aa.get(a) for a in ea)
            pool_total += len(ea)
            same_anchors += list(ea) == list(aa)
        for key, observed in [('observed', True), ('flow', False)]:
            expected = [b for b in ref['boxes'] if b[4] == observed]
            actual = [b for b in got['boxes'] if b[4] == observed]
            paired, exact = matching(expected, actual, .95), matching(expected, actual, .999999)
            a = counts[key]
            a[0] += len(expected); a[1] += len(actual); a[2] += paired; a[3] += exact
            if paired != len(expected) or paired != len(actual):
                different.append([CLIPS[ref['clip']][0], ref['index'], key, len(expected), len(actual), paired])

    result = dict(android={k: android[k] for k in ('device', 'abi')}, reference_host=reference['host'],
        frames=len(reference['rows']), frames_with_sam=frames_with_sam, same_stage_counts=same_stage_counts,
        same_anchors=same_anchors, masks_sha256_exact=pool_exact, masks_reference=pool_total,
        boxes_columns=['reference', 'android', 'matched_iou_.95', 'exact'], boxes=counts, different_frames=different,
        stage_ms_pc=timings(reference['rows']), stage_ms_android=timings(android['rows']))
    save(scratch / 'fastsam-temporal-comparison.json', result)
    print(json.dumps(result, indent=2))


GPU_STAGES = ('prototype', 'distribution', 'semantic_rf')
GPU_MODES = {'prototype': ('prototype',), 'distribution': ('distribution',),
             'forest': ('semantic_rf',), 'expanded': GPU_STAGES}


def compare_backends(scratch, mode):
    cpu = load(scratch / 'fastsam-temporal-replay-result.json')
    suffix = 'gpu' if mode == 'prototype' else mode
    gpu = load(scratch / f'fastsam-temporal-replay-result-{suffix}.json')
    assert (cpu['device'], cpu['abi']) == (gpu['device'], gpu['abi'])
    assert cpu['prototype_renderer'] == 'CPU' and gpu['prototype_renderer'] != 'CPU'
    observations = gpu_observations = unions = 0
    diff = []
    for c, g in zip(cpu['rows'], gpu['rows'], strict=True):
        keys = ('clip', 'index', 'observed_input')
        assert [c[k] for k in keys] == [g[k] for k in keys]
        if c['observed_input']:
            observations += 1
            active = g['counts'][2] != 0
            for stage in GPU_STAGES:
                field = f'{stage}_backend'
                expected = 'GLES31' if active and stage in GPU_MODES[mode] else 'CPU'
                assert c.get(field, 'CPU') == 'CPU'
                assert g.get(field, 'CPU') == expected, (mode, field, expected, g.get(field))
            gpu_observations += active
            assert c['counts'] == g['counts'] and c['pool'] == g['pool']
            unions += len(c['observed_unions'])
            if c['observed_unions'] != g['observed_unions']:
                diff.append([c['clip'], c['index'], 'observed_unions'])
        if c['boxes'] != g['boxes']:
            diff.append([c['clip'], c['index'], 'boxes'])
    assert gpu_observations > 0
    result = dict(mode=mode, device=gpu['device'], abi=gpu['abi'], renderer=gpu['prototype_renderer'],
        frames=len(gpu['rows']), observations=observations, gpu_observations=gpu_observations,
        cpu_observed_unions=unions, differences=diff,
        stage_ms_cpu=timings(cpu['rows']), stage_ms_gles=timings(gpu['rows']))
    output = 'fastsam-temporal-backend-comparison' if mode == 'prototype' else f'fastsam-temporal-backend-comparison-{mode}'
    save(scratch / f'{output}.json', result)
    print(json.dumps(result, indent=2))
    if diff:
        raise SystemExit('CPU/GLES replay outputs differ')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest='action', required=True)
    create = sub.add_parser('prepare')
    create.add_argument('research', type=Path)
    create.add_argument('scratch', type=Path)
    sub.add_parser('compare').add_argument('scratch', type=Path)
    backends = sub.add_parser('compare-backends')
    backends.add_argument('scratch', type=Path)
    backends.add_argument('--mode', choices=GPU_MODES, default='prototype')
    args = parser.parse_args()
    if args.action == 'prepare':
        prepare(args.research.resolve(), args.scratch.resolve())
    elif args.action == 'compare':
        compare(args.scratch.resolve())
    else:
        compare_backends(args.scratch.resolve(), args.mode)
