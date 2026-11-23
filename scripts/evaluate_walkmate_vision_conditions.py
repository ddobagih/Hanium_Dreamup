#!/usr/bin/env python3
"""Compare controlled image brightness and in-plane roll using the shipped YOLO model."""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path

from evaluate_walkmate_vision_review_20261116 import (
    ASSETS, FIXTURES, Interpreter, area, clip, cv2, greedy_matches, letterbox,
    load_photo, np, predictions, sha, tensor,
)

VARIANTS = {
    "base": (1.0, 0.0),
    "dim_45pct": (0.45, 0.0),
    "roll_10deg": (1.0, 10.0),
    "dim_and_roll": (0.45, 10.0),
}


def rotate_box(box, matrix, size):
    left, top, right, bottom = box
    points = np.array([[left, top], [right, top], [left, bottom], [right, bottom]])
    moved = points @ matrix[:, :2].T + matrix[:, 2]
    return clip([*moved.min(axis=0).tolist(), *moved.max(axis=0).tolist()], [0, 0, size, size])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    config_bytes = (ASSETS / "model-config/two_model_runtime.json").read_bytes()
    config = json.loads(config_bytes)["models"]["unified_walksafe"]
    model_path = ASSETS / config["asset"]
    model_hash = sha(model_path.read_bytes())
    assert model_hash == config["artifact_sha256"]
    assert config["output_format"] == "yolo_end_to_end_xyxy_pixels"
    runner = Interpreter(model_path=str(model_path), num_threads=2)
    runner.allocate_tensors()
    inputs, outputs = runner.get_input_details(), runner.get_output_details()
    assert len(inputs) == len(outputs) == 1
    model_input, model_output = inputs[0], outputs[0]
    assert model_input["shape"].tolist() == config["export"]["input_shape"]
    assert model_output["shape"].tolist() == config["export"]["output_shape"]
    assert model_input["dtype"] == model_output["dtype"] == np.float32

    manifest_bytes = (FIXTURES / "manifest.json").read_bytes()
    manifest = json.loads(manifest_bytes)
    size = config["input_size"]
    cases = []
    for row in manifest["rows"]:
        photo = load_photo(FIXTURES / row["photo"], row["photo_sha256"])
        height, width = photo.shape[:2]
        assert (height, width) == (row["height"], row["width"])
        for name, (brightness, angle) in VARIANTS.items():
            rgb = photo if brightness == 1.0 else np.rint(photo.astype(np.float32) * brightness).astype(np.uint8)
            pixels, gain, px, py, content = letterbox(rgb, size)
            targets = []
            for cx, cy, bw, bh in row["target_boxes_xywh_normalized"]:
                bounds = [(cx-bw/2)*width*gain+px, (cy-bh/2)*height*gain+py,
                          (cx+bw/2)*width*gain+px, (cy+bh/2)*height*gain+py]
                targets.append(dict(class_name=config["classes"][row["target_class_id"]], box=bounds))
            if angle:
                matrix = cv2.getRotationMatrix2D((size / 2, size / 2), angle, 1.0)
                pixels = cv2.warpAffine(pixels, matrix, (size, size), borderValue=(114, 114, 114))
                content = rotate_box(content, matrix, size)
                for target in targets:
                    target["box"] = rotate_box(target["box"], matrix, size)
            assert all(area(target["box"]) > 0 for target in targets)
            data = tensor(np.ascontiguousarray(pixels))
            runner.set_tensor(model_input["index"], data)
            runner.invoke()
            raw = runner.get_tensor(model_output["index"]).astype("<f4")
            assert raw.shape == (1, 300, 6) and np.isfinite(raw).all()
            accepted = predictions(raw, config, content)
            matches = greedy_matches(accepted, targets)
            cases.append(dict(fixture=row["id"], kind=row["kind"], variant=name, photo_sha256=row["photo_sha256"],
                              input_sha256=sha(data.tobytes()), output_sha256=sha(raw.tobytes()),
                              targets=targets, matches=matches, accepted=accepted))

    base = {r["fixture"]: {m["target_index"] for m in r["matches"]}
            for r in cases if r["variant"] == "base"}
    summary = {}
    for variant in VARIANTS:
        rows = [r for r in cases if r["variant"] == variant]
        positives = [r for r in rows if r["targets"]]
        negatives = [r for r in rows if r["kind"] == "REAL_BACKGROUND_NEGATIVE"]
        summary[variant] = dict(positive_images=len(positives), positive_hits=sum(bool(r["matches"]) for r in positives),
            targets=sum(len(r["targets"]) for r in positives), matched=sum(len(r["matches"]) for r in positives),
            lost_matches=sum(len(base[r["fixture"]] - {m["target_index"] for m in r["matches"]}) for r in positives),
            gained_matches=sum(len({m["target_index"] for m in r["matches"]} - base[r["fixture"]]) for r in positives),
            background_images=len(negatives), background_hits=sum(bool(r["accepted"]) for r in negatives),
            background_accepted=sum(len(r["accepted"]) for r in negatives))
    report = dict(
        source_commit=os.environ.get("GITHUB_SHA"), model_sha256=model_hash, config_sha256=sha(config_bytes),
        manifest_sha256=sha(manifest_bytes), inferences=len(cases), variants=VARIANTS, summary=summary, cases=cases,
        limitations=["Controlled digital brightness and image-plane roll", "Partially labeled positive photos",
                     "No scene illumination, 3D viewpoint, physical distance, or formal mAP measurement"],
    )
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, ensure_ascii=False, indent=2, allow_nan=False) + "\n")
    print("MODEL_CONDITIONS " + json.dumps({k: report[k] for k in ("source_commit", "model_sha256", "config_sha256", "inferences", "summary")}))


if __name__ == "__main__":
    main()
