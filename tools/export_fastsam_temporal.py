"""Export frozen 20261126 FastSAM post-processing assets, not the base SAM model.

Run with the research Python environment (torch, torchvision, ONNX, OpenCV):
  python tools/export_fastsam_temporal.py <visualization-root> [--output DIR]
"""
import argparse
import hashlib
import json
from pathlib import Path
import struct
import sys

import cv2
import numpy as np
import onnx
import torch
from torch.nn import functional as F


BASE = '7e65b23c52bc4a78f45c7a26ac49a8b0a3f9fc8b8ba8c98ef40f2bf45f738609'
SOURCES = {
    'plane_v34/best.pt': 'f886f2eb018d63153c453687a195b5075897d36c6ce322633d1a03f3cc202c36',
    'proto_context_v50/best.pt': '247463a054317f64fb5e21aaaa4c303a43998b38634b60679bd54adb5835f3d2',
    'expanded_v14/whole_ranker.json': '81c86361aa83fb008a08e3691a6132ea97ec86ab6f8771d4e5263836935f06af',
    'expanded_v14/surface_ranker.json': '675d6aa78f6db72c0d7f283029ed3a01cf019f1349074a3fb63c5ec89f18b8fb',
    'semantic_whole_v142/ranker.json': 'bc6cf186363df08b6bae5b85182435f75aa7d42d09888620a8175780ea3dac63',
}


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def export_onnx(model, inputs, output, references=None):
    model.eval()
    with torch.inference_mode():
        torch.onnx.export(model, inputs[0], str(output), input_names=['input'], output_names=['output'],
                          opset_version=13, dynamo=False, do_constant_folding=True)
        # Torch aliases equal initializers with Identity. OpenCV DNN 4.13 cannot
        # import Identity on a constant initializer in all these graphs.
        graph = onnx.load(output)
        aliases = {}
        initializers = {node.name for node in graph.graph.initializer}
        for node in list(graph.graph.node):
            if node.op_type == 'Identity' and node.input[0] in initializers | aliases.keys():
                aliases[node.output[0]] = aliases.get(node.input[0], node.input[0])
                graph.graph.node.remove(node)
            else:
                for i, name in enumerate(node.input):
                    node.input[i] = aliases.get(name, name)
        onnx.checker.check_model(graph)
        onnx.save(graph, output)
        net = cv2.dnn.readNetFromONNX(str(output))
        for x in inputs:
            expected = (model if references is None else references)(x).numpy().reshape(-1)
            net.setInput(x.numpy())
            actual = net.forward().reshape(-1)
            delta = np.abs(actual - expected)
            assert actual.shape == expected.shape and np.isfinite(actual).all()
            assert delta.max() <= .001, (output, delta.max())
            # The prototype head interpolates logits before sigmoid on device.
            # Sigmoid's Lipschitz bound limits probability error on any interpolated pixel.
            probability_bound = delta.max() / 4 if references is not None else delta.max()
            assert probability_bound <= .0001, (output, probability_bound)
            print(f'{output.name} max={delta.max():.8g} mean={delta.mean():.8g} probability_bound={probability_bound:.8g}', flush=True)


def export_forest(source, dest, columns):
    model = json.loads(source.read_text(encoding='utf-8'))
    with dest.open('wb') as f:
        f.write(struct.pack('>IHH', 0x53414d31, columns, len(model['trees'])))
        for tree in model['trees']:
            nodes = list(zip(*(tree[key] for key in ('left', 'right', 'feature', 'threshold', 'positive_probability')), strict=True))
            f.write(struct.pack('>I', len(nodes)))
            for i, (left, right, feature, threshold, probability) in enumerate(nodes):
                if left < 0:
                    assert right < 0 and 0 <= probability <= 1
                    f.write(struct.pack('>i d', -1, probability))
                else:
                    assert i < left < len(nodes) and i < right < len(nodes) and 0 <= feature < columns
                    f.write(struct.pack('>iiHd', left, right, feature, threshold))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('research', type=Path)
    parser.add_argument('--output', type=Path, default=Path(__file__).resolve().parents[1] / 'apps/android/app/src/fastsamTemporal/assets/models/fastsam_temporal')
    args = parser.parse_args()
    root = args.research.resolve()
    source = root / 'sam_overnight_20261125'
    protocol = root / 'sam_video_temporal_20261126_v1'
    out = args.output.resolve()
    contract = json.loads((protocol / 'model_protocol.json').read_text(encoding='utf-8'))
    assert contract['originalSAM'] == BASE and contract['models'] == SOURCES
    for name, sha in SOURCES.items():
        assert digest(source / name) == sha, name
    sys.path.insert(0, str(source))
    from plane_model_v34 import PlaneNet, inputs, letterbox
    from proto_context_model_v50 import ProtoContext
    from decoder_v20 import Runtime
    # Reference modules prepend a research Python path for their own imports.
    # cv2 and numpy above are already loaded from the pinned export environment.
    torch.set_num_threads(4)
    cv2.setNumThreads(4)
    plane = PlaneNet(pretrained=False)
    plane.load_state_dict(torch.load(source / 'plane_v34/best.pt', map_location='cpu', weights_only=True)['model_state_dict'])
    context = ProtoContext()
    context.load_state_dict(torch.load(source / 'proto_context_v50/best.pt', map_location='cpu', weights_only=True)['model_state_dict'])
    context.eval()

    class Plane(torch.nn.Module):
        def forward(self, rgb):
            return plane(rgb).sigmoid().unsqueeze(1)

        def __init__(self):
            super().__init__()
            self.model = plane

    class Context(torch.nn.Module):
        def __init__(self):
            super().__init__()
            self.model = context
            self.register_buffer('reciprocal_area', F.avg_pool2d(torch.ones(1, 1, 192, 192), 17, 1, 8, count_include_pad=True).reciprocal())

        def forward(self, x):
            m = self.model
            a = F.relu(m.depth(F.relu(m.point((x-m.mean)/m.std))))
            around = F.avg_pool2d(a, 17, 1, 8, count_include_pad=True) * self.reciprocal_area
            global_context = a.mean((2, 3), keepdim=True) + a * 0
            return m.output(F.relu(m.fuse(torch.cat([a, around, global_context], 1))))

    out.mkdir(parents=True, exist_ok=True)
    refs = json.loads((protocol / 'inputs.json').read_text(encoding='utf-8'))
    images = [cv2.imread(clip['refs'][len(clip['refs'])//2]['path']) for clip in refs]
    runtime = Runtime()
    plane_inputs = [inputs(torch.from_numpy(letterbox(im)[0][None]), torch.device('cpu')).contiguous() for im in images]
    proto_inputs = [torch.from_numpy(runtime(im)[1]).permute(0, 3, 1, 2).contiguous() for im in images]
    export_onnx(Plane(), plane_inputs, out / 'rgb_plane.onnx')
    export_onnx(Context(), proto_inputs, out / 'proto_context.onnx', lambda x: context(x).unsqueeze(1))
    for (name, columns), source_name in zip((('whole', 47), ('surface', 47), ('semantic', 163)), list(SOURCES)[2:], strict=True):
        export_forest(source / source_name, out / f'{name}.forest', columns)
    (out / 'prototype_normalization.bin').write_bytes(struct.pack('>64f', *context.mean.flatten().tolist(), *context.std.flatten().tolist()))
    receipts = {file.name: digest(file) for file in sorted(out.iterdir()) if file.suffix in ('.onnx', '.forest', '.bin')}
    (out / 'manifest.json').write_text(json.dumps({'base_fast_sam_sha256': BASE, 'research_source_sha256': SOURCES, 'assets_sha256': receipts}, indent=2) + '\n', encoding='utf-8')
    print(json.dumps(receipts, indent=2))


if __name__ == '__main__':
    main()
