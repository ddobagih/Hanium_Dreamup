#!/usr/bin/env python3
"""Compare a fixed gamma candidate on the shipped detector and a separate labeled photo set."""
from collections import Counter, defaultdict
import argparse
import json
import os
from pathlib import Path

from evaluate_walkmate_vision_conditions import VARIANTS, rotate_box
from evaluate_walkmate_vision_review_20261116 import (
    ASSETS, COCO, FIXTURES, Interpreter, area, cv2, greedy_matches, iou,
    letterbox, load_photo, np, predictions, sha, tensor,
)

GAMMA = 0.75
MAX_MEAN_LUMA = 70
GAMMA_LUT = np.rint((np.arange(256) / 255) ** GAMMA * 255).astype(np.uint8)
COCO_ALIASES = {"car": "passenger_car", "traffic light": "traffic_light"}


def coco_name(name):
    return COCO_ALIASES.get(name, name)


def samples(config, selected, coco):
    for row in selected["rows"]:
        height, width = row["height"], row["width"]
        boxes = [
            {"class_name": config["classes"][row["target_class_id"]],
             "xywh": [width * (cx - bw / 2), height * (cy - bh / 2), width * bw, height * bh]}
            for cx, cy, bw, bh in row["target_boxes_xywh_normalized"]
        ]
        pixels = load_photo(FIXTURES / row["photo"], row["photo_sha256"])
        assert pixels.shape[:2] == (height, width)
        yield "original", row["id"], row["kind"], pixels, boxes
    for image in coco["images"]:
        boxes = []
        for a in image["annotations"]:
            assert not a["iscrowd"]
            boxes.append({"class_name": coco_name(a["app_class_name"]), "xywh": a["bbox_xywh"]})
        pixels = load_photo(COCO / image["file_name"], image["sha256"])
        assert pixels.shape[:2] == (image["height"], image["width"])
        yield "coco", str(image["image_id"]), "LABELED_COCO", pixels, boxes


def prepare(rgb, size, angle, boxes):
    pixels, gain, px, py, content = letterbox(rgb, size)
    transformed = [
        {"class_name": obj["class_name"],
         "box": [x*gain+px, y*gain+py, (x + w)*gain+px, (y + h)*gain+py]}
        for obj in boxes for x, y, w, h in [obj["xywh"]]
    ]
    if angle:
        matrix = cv2.getRotationMatrix2D((size / 2, size / 2), angle, 1)
        pixels = cv2.warpAffine(pixels, matrix, (size, size), borderValue=(114,)*3)
        content = rotate_box(content, matrix, size)
        for t in transformed:
            t["box"] = rotate_box(t["box"], matrix, size)
    return pixels, content, [t for t in transformed if area(t["box"]) > 0]


def inspect_target(target, before_threshold):
    ranked = sorted(
        [(iou(p["box_xyxy_model_pixels"], target["box"]), p) for p in before_threshold],
        key=lambda pair: (-pair[0], -pair[1]["score"]),
    )
    same = [(overlap, p) for overlap, p in ranked if p["class_name"] == target["class_name"]]
    eligible = [(overlap, p) for overlap, p in same if p["score"] >= p["threshold"]]

    def describe(entry):
        overlap, p = entry
        return {"iou": round(overlap, 4), "score": round(p["score"], 4),
                "threshold": p["threshold"], "class": p["class_name"]}

    overlaps = [(overlap, p) for overlap, p in same if overlap >= .5]
    return {
        "class": target["class_name"],
        "best_same_class": describe(same[0]) if same else None,
        "best_accepted_same_class": describe(eligible[0]) if eligible else None,
        "best_score_at_iou_50": describe(max(overlaps, key=lambda pair: pair[1]["score"])) if overlaps else None,
        "overlapping_other_classes": sorted({p["class_name"] for overlap, p in ranked
            if overlap >= .5 and p["class_name"] != target["class_name"]}),
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    config_path = ASSETS / "model-config/two_model_runtime.json"
    config_bytes = config_path.read_bytes()
    config = json.loads(config_bytes)["models"]["unified_walksafe"]
    weights = ASSETS / config["asset"]
    assert sha(weights.read_bytes()) == config["artifact_sha256"]
    assert config["output_format"] == "yolo_end_to_end_xyxy_pixels"
    runner = Interpreter(model_path=str(weights), num_threads=2)
    runner.allocate_tensors()
    inp, out = runner.get_input_details()[0], runner.get_output_details()[0]
    assert inp["shape"].tolist() == config["export"]["input_shape"]
    assert out["shape"].tolist() == config["export"]["output_shape"]
    assert inp["dtype"] == out["dtype"] == np.float32

    with (FIXTURES / "manifest.json").open() as f:
        selected = json.load(f)
    with (COCO / "gt.json").open() as f:
        coco = json.load(f)
    assert not ({r["photo_sha256"] for r in selected["rows"]} & {r["sha256"] for r in coco["images"]})
    coco_classes = {coco_name(c["app_class_name"]) for c in coco["category_mapping"]}
    stats = defaultdict(Counter)
    classes = defaultdict(lambda: defaultdict(Counter))
    lost = []
    inferences = 0
    for group, fixture, kind, rgb, boxes in samples(config, selected, coco):
        matched_in_base = set()
        for variant, (brightness, angle) in VARIANTS.items():
            darkened = np.rint(rgb.astype(np.float32) * brightness).astype(np.uint8)
            luma = float(cv2.cvtColor(darkened, cv2.COLOR_RGB2GRAY).mean())
            for policy in ("base", "gamma"):
                active = policy == "gamma" and luma < MAX_MEAN_LUMA
                image = cv2.LUT(darkened, GAMMA_LUT) if active else darkened
                pixels, content, targets = prepare(image, config["input_size"], angle, boxes)
                runner.set_tensor(inp["index"], tensor(np.ascontiguousarray(pixels)))
                runner.invoke()
                inferences += 1
                output = runner.get_tensor(out["index"]).astype("<f4")
                assert output.shape == (1, 300, 6) and np.isfinite(output).all()
                accepted = predictions(output, config, content)
                matches = greedy_matches(accepted, targets)
                matched = {m["target_index"] for m in matches}
                key = "/".join((group, variant, policy))
                stats[key].update(images=1, targets=len(targets), hits=len(matches), adjusted=int(active))
                if kind == "REAL_BACKGROUND_NEGATIVE":
                    stats[key].update(background_false_detections=len(accepted))
                elif group == "coco":
                    matched_rows = {m["prediction_row"] for m in matches}
                    stats[key].update(labeled_class_false_detections=sum(
                        p["class_name"] in coco_classes and p["row"] not in matched_rows for p in accepted
                    ))
                    for ti, target in enumerate(targets):
                        classes[key][target["class_name"]].update(targets=1, hits=int(ti in matched))
                    for p in accepted:
                        if p["class_name"] in coco_classes and p["row"] not in matched_rows:
                            classes[key][p["class_name"]].update(false_detections=1)
                if group == "original" and variant == "base" and policy == "base":
                    matched_in_base = matched
                if group == "original" and variant == "dim_and_roll" and policy == "base":
                    unfiltered = predictions(output, config, content, apply_threshold=False)
                    for ti in sorted(matched_in_base - matched):
                        lost.append({"fixture": fixture, "target": ti, **inspect_target(targets[ti], unfiltered)})

    assert stats["original/base/base"]["hits"] == 26
    assert stats["original/dim_and_roll/base"]["hits"] == 22
    report = dict(commit=os.environ.get("GITHUB_SHA"), model_sha256=config["artifact_sha256"],
                  config_sha256=sha(config_bytes), gamma=GAMMA, max_mean_luma=MAX_MEAN_LUMA,
                  inferences=inferences, overall=stats, coco_by_class=classes, dim_roll_lost=lost,
                  limitations=["Separate COCO photos and seven exhaustively annotated classes in this evaluation",
                               "Original positive labels are partial",
                               "Darkening and image-plane roll are synthetic; Android latency is unmeasured"])
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, indent=2, allow_nan=False) + "\n")
    print("LOW_LIGHT_SUMMARY " + json.dumps(report, separators=(",", ":")), flush=True)


if __name__ == "__main__":
    main()
