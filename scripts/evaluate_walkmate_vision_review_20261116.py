#!/usr/bin/env python3
"""Bounded host evaluation of the shipped end-to-end model; no Android or distance accuracy claim."""
from __future__ import annotations

import argparse
import hashlib
import importlib.metadata
import json
import os
import platform
from pathlib import Path

os.environ.setdefault("OMP_NUM_THREADS", "2")
import cv2
import numpy as np
from ai_edge_litert.interpreter import Interpreter

ROOT = Path(__file__).resolve().parents[1]
ASSETS = ROOT / "apps/android/app/src/main/assets"
FIXTURES = ROOT / "apps/android/app/src/test/resources/inference/full-class-regression"
COCO = ROOT / "apps/android/app/src/androidTest/assets/positive-fixtures"


def sha(data):
    return hashlib.sha256(data).hexdigest()


def clip(box, content):
    return [max(box[0], content[0]), max(box[1], content[1]),
            min(box[2], content[2]), min(box[3], content[3])]


def area(box):
    return max(0., box[2] - box[0]) * max(0., box[3] - box[1])


def iou(a, b):
    intersection = area(clip(a, b))
    return intersection / max(1e-12, area(a) + area(b) - intersection)


def rotate_box(box, turns, size):
    x1, y1, x2, y2 = box
    for _ in range(turns):
        x1, y1, x2, y2 = size-y2, x1, size-y1, x2
    return [x1, y1, x2, y2]


def letterbox(rgb, size):
    height, width = rgb.shape[:2]
    gain = min(size / width, size / height)
    rw, rh = round(width*gain), round(height*gain)
    px, py = round((size-rw)/2-.1), round((size-rh)/2-.1)
    pixels = np.full((size, size, 3), 114, np.uint8)
    pixels[py:py+rh, px:px+rw] = cv2.resize(rgb, (rw, rh), interpolation=cv2.INTER_LINEAR)
    return pixels, gain, px, py, [px, py, px+rw, py+rh]


def tensor(pixels):
    return (pixels.astype(np.float32)[None] / np.float32(255)).astype("<f4")


def load_photo(path, expected_sha):
    encoded = path.read_bytes()
    assert sha(encoded) == expected_sha, f"Photo hash mismatch: {path}"
    bgr = cv2.imdecode(np.frombuffer(encoded, np.uint8), cv2.IMREAD_COLOR)
    assert bgr is not None, f"Photo decode failed: {path}"
    return cv2.cvtColor(bgr, cv2.COLOR_BGR2RGB)


def predictions(raw, config, content, apply_threshold=True):
    result = []
    names = config["classes"]
    thresholds = config["thresholds"]
    per_id = config.get("class_id_thresholds", {})
    size = config["input_size"]
    for index, row in enumerate(raw[0]):
        if not np.isfinite(row).all():
            raise ValueError("Non-finite native output")
        score, floating_id = float(row[4]), float(row[5])
        if not 0 < score <= 1:
            continue
        class_id = int(np.floor(floating_id + .5))
        if abs(floating_id-class_id) > 1e-4 or not 0 <= class_id < len(names):
            raise ValueError("Invalid nonzero-score class ID")
        name = names[class_id]
        if name not in config["allowlist"]:
            continue
        threshold = float(per_id.get(str(class_id), thresholds.get(name, thresholds["default"])))
        if apply_threshold and score < threshold:
            continue
        box = [min(float(row[0]), float(row[2])), min(float(row[1]), float(row[3])),
               max(float(row[0]), float(row[2])), max(float(row[1]), float(row[3]))]
        box = clip(box, [0, 0, size, size])
        box = clip(box, content)
        if area(box) <= 0:
            continue
        result.append(dict(row=index, class_id=class_id, class_name=name,
                           score=score, threshold=threshold, box_xyxy_model_pixels=box))
    return result


def greedy_matches(predicted, targets):
    used = set()
    hits = []
    for detection in sorted(predicted, key=lambda x: -x["score"]):
        choices = [(iou(detection["box_xyxy_model_pixels"], target["box"]), index)
                   for index, target in enumerate(targets)
                   if index not in used and detection["class_name"] == target["class_name"]]
        if choices:
            overlap, index = max(choices)
            if overlap >= .5:
                used.add(index)
                hits.append(dict(target_index=index, prediction_row=detection["row"], iou=overlap))
    return hits


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    config_bytes = (ASSETS / "model-config/two_model_runtime.json").read_bytes()
    cfg = json.loads(config_bytes)["models"]["unified_walksafe"]
    assert cfg["output_format"] == "yolo_end_to_end_xyxy_pixels"
    model = ASSETS / cfg["asset"]
    assert sha(model.read_bytes()) == cfg["artifact_sha256"]
    manifest_bytes = (FIXTURES / "manifest.json").read_bytes()
    manifest = json.loads(manifest_bytes)
    gt_bytes = (COCO / "gt.json").read_bytes()
    coco = json.loads(gt_bytes)
    runner = Interpreter(model_path=str(model), num_threads=2)
    runner.allocate_tensors()
    inputs, outputs = runner.get_input_details(), runner.get_output_details()
    assert len(inputs) == len(outputs) == 1
    inp, out = inputs[0], outputs[0]
    assert inp["shape"].tolist() == cfg["export"]["input_shape"] == [1, 768, 768, 3]
    assert out["shape"].tolist() == cfg["export"]["output_shape"] == [1, 300, 6]
    assert inp["dtype"] == out["dtype"] == np.float32
    size = cfg["input_size"]
    native = {}
    cases = []
    coco_cases = []
    variants = ("base", "horizontal_blur_9_model_pixels", "shift_x_minus4_model_pixels",
                "shift_x_plus4_model_pixels", "rotate_90_cw", "rotate_180_cw", "rotate_270_cw")

    def infer(case_id, pixels, content, targets):
        data = tensor(np.ascontiguousarray(pixels))
        runner.set_tensor(inp["index"], data)
        runner.invoke()
        raw = runner.get_tensor(out["index"]).astype("<f4")
        assert raw.shape == (1, 300, 6) and np.isfinite(raw).all()
        native[case_id] = raw
        accepted = predictions(raw, cfg, content)
        unfiltered = predictions(raw, cfg, content, apply_threshold=False)
        matches = greedy_matches(accepted, targets)
        per_target = []
        for target in targets:
            named = [p for p in accepted if p["class_name"] == target["class_name"]]
            same_raw = [p for p in unfiltered if p["class_name"] == target["class_name"]]
            overlapping = [p for p in unfiltered if iou(p["box_xyxy_model_pixels"], target["box"]) >= .5]
            per_target.append(dict(class_name=target["class_name"],
                max_accepted_iou=max((iou(p["box_xyxy_model_pixels"], target["box"]) for p in named), default=0.),
                max_raw_same_class_iou=max((iou(p["box_xyxy_model_pixels"], target["box"]) for p in same_raw), default=0.),
                best_same_class_overlapping_score=max((p["score"] for p in same_raw
                    if iou(p["box_xyxy_model_pixels"], target["box"]) >= .5), default=None),
                overlapping_raw_classes=sorted(set(p["class_name"] for p in overlapping))))
        return dict(id=case_id, input_sha256=sha(data.tobytes()), raw_sha256=sha(raw.tobytes()),
                    accepted=accepted, targets=targets, matches=matches, target_evaluation=per_target)

    for row in manifest["rows"]:
        rgb = load_photo(FIXTURES / row["photo"], row["photo_sha256"])
        assert rgb.shape[:2] == (row["height"], row["width"])
        pixels, gain, px, py, content = letterbox(rgb, size)
        height, width = rgb.shape[:2]
        targets = []
        for cx, cy, bw, bh in row["target_boxes_xywh_normalized"]:
            targets.append(dict(class_name=cfg["classes"][row["target_class_id"]],
                box=[(cx-bw/2)*width*gain+px, (cy-bh/2)*height*gain+py,
                     (cx+bw/2)*width*gain+px, (cy+bh/2)*height*gain+py]))
        for variant in variants if targets else ("base",):
            transformed, bounds = pixels, list(content)
            transformed_targets = [dict(t, box=list(t["box"])) for t in targets]
            if variant == "horizontal_blur_9_model_pixels":
                transformed = cv2.blur(pixels, (9, 1), borderType=cv2.BORDER_REPLICATE)
            elif variant.startswith("shift_x"):
                dx = -4 if "minus" in variant else 4
                transformed = np.full_like(pixels, 114)
                if dx > 0:
                    transformed[:, dx:] = pixels[:, :-dx]
                else:
                    transformed[:, :dx] = pixels[:, -dx:]
                bounds = clip([content[0]+dx, content[1], content[2]+dx, content[3]], [0, 0, size, size])
                for target in transformed_targets:
                    b = target["box"]
                    target["box"] = clip([b[0]+dx, b[1], b[2]+dx, b[3]], bounds)
            elif variant.startswith("rotate_"):
                turns = int(variant.split("_")[1]) // 90
                transformed = np.rot90(pixels, -turns)
                bounds = rotate_box(content, turns, size)
                for target in transformed_targets:
                    target["box"] = rotate_box(target["box"], turns, size)
            transformed_targets = [t for t in transformed_targets if area(t["box"]) > 0]
            result = infer(row["id"]+"__"+variant, transformed, bounds, transformed_targets)
            result.update(fixture_id=row["id"], kind=row["kind"], variant=variant,
                          photo_sha256=row["photo_sha256"])
            if variant == "base":
                result["historical_decoded_rgb_matches"] = sha(rgb.tobytes()) == row["decoded_rgb_sha256"]
                result["historical_input_matches"] = result["input_sha256"] == row["input_sha256"]
            cases.append(result)

    aliases = {"car": "passenger_car", "traffic light": "traffic_light"}
    for image in coco["images"]:
        rgb = load_photo(COCO / image["file_name"], image["sha256"])
        assert rgb.shape[:2] == (image["height"], image["width"])
        pixels, gain, px, py, content = letterbox(rgb, size)
        targets = []
        for annotation in image["annotations"]:
            assert not annotation["iscrowd"], "Crowd evaluation needs an explicit matching policy"
            x, y, width, height = annotation["bbox_xywh"]
            target_area = float(annotation["area"])
            targets.append(dict(class_name=aliases.get(annotation["app_class_name"], annotation["app_class_name"]),
                box=[x*gain+px, y*gain+py, (x+width)*gain+px, (y+height)*gain+py],
                annotation_id=annotation["annotation_id"], area_original_pixels=target_area,
                size_bin="small" if target_area < 32**2 else "medium" if target_area < 96**2 else "large"))
        result = infer("coco_"+str(image["image_id"]), pixels, content, targets)
        result["photo_sha256"] = image["sha256"]
        coco_cases.append(result)

    summary = dict(inferences=len(cases)+len(coco_cases), primary_only=True,
                   android_runtime_verified=False, distance_accuracy_evaluated=False,
                   formal_map=False, source_commit=os.environ.get("GITHUB_SHA"))
    for variant in variants:
        selected = [r for r in cases if r["variant"] == variant and r["kind"] == "CLASS_POSITIVE"]
        summary[variant] = dict(photos=len(selected),
            photos_with_target_hit=sum(any(t["max_accepted_iou"] >= .5 for t in r["target_evaluation"]) for r in selected),
            annotated_targets=sum(len(r["targets"]) for r in selected),
            matched_targets=sum(len(r["matches"]) for r in selected))
    negatives = [r for r in cases if r["kind"] == "REAL_BACKGROUND_NEGATIVE"]
    summary["background"] = dict(photos=len(negatives),
        photos_with_accepted_detections=sum(bool(r["accepted"]) for r in negatives),
        accepted_detections=sum(len(r["accepted"]) for r in negatives))
    summary["coco"] = dict(photos=len(coco_cases),
        annotated_targets=sum(len(r["targets"]) for r in coco_cases),
        matched_targets=sum(len(r["matches"]) for r in coco_cases), by_size={}, by_class={})
    for key, grouping in (("by_size", "size_bin"), ("by_class", "class_name")):
        values = sorted({target[grouping] for case in coco_cases for target in case["targets"]})
        for value in values:
            denominator = numerator = 0
            for case in coco_cases:
                matched = {m["target_index"] for m in case["matches"]}
                denominator += sum(t[grouping] == value for t in case["targets"])
                numerator += sum(t[grouping] == value and i in matched for i, t in enumerate(case["targets"]))
            summary["coco"][key][value] = dict(annotated_targets=denominator, matched_targets=numerator)
    report = dict(summary=summary, model_sha256=cfg["artifact_sha256"], config_sha256=sha(config_bytes),
        full_class_manifest_sha256=sha(manifest_bytes), coco_gt_sha256=sha(gt_bytes),
        runtime=dict(python=platform.python_version(), numpy=np.__version__, opencv=cv2.__version__,
                     litert=importlib.metadata.version("ai-edge-litert"), threads=2),
        limitations=["Selected target labels are partial; no overall precision/mAP is inferred.",
            "Transforms affect the 768px model-input canvas; boxes/content move with pixels.",
            "Rotation is not physical viewpoint/occlusion, horizontal blur is synthetic.",
            "Scooter IDs 9/10 share the configured e_scooter name; no motion-state truth is inferred.",
            "CPU host results do not verify Android GPU, CameraX, ARCore, speech, heat or distance.",
            "FastSAM joint coverage and new field samples remain unmeasured."],
        full_class_cases=cases, coco_cases=coco_cases)
    (args.output / "report.json").write_text(json.dumps(report, ensure_ascii=False, indent=2)+"\n")
    np.savez_compressed(args.output / "native_outputs.npz", **native)
    header = {key: value for key, value in report.items() if key not in ("full_class_cases", "coco_cases")}
    print("VISION_MODEL_REVIEW_HEADER "+json.dumps(header, ensure_ascii=False, separators=(",", ":")), flush=True)
    for result in cases:
        print("VISION_MODEL_REVIEW_CASE "+json.dumps(result, ensure_ascii=False, separators=(",", ":")), flush=True)
    for result in coco_cases:
        print("VISION_MODEL_REVIEW_COCO "+json.dumps(result, ensure_ascii=False, separators=(",", ":")), flush=True)


if __name__ == "__main__":
    main()
