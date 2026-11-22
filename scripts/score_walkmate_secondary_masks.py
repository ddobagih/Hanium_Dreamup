#!/usr/bin/env python3
"""Score real FastSAM foreground against a prepared SANPO test suite. Requires NumPy and Pillow."""

import argparse
from collections import Counter
import csv
import gzip
import hashlib
import json
from pathlib import Path
import zipfile

import numpy as np
from PIL import Image


def load_json(path):
    return json.loads(Path(path).read_text())


def matched_people(people, overlaps):
    """Maximum cardinality with one distinct native proposal per visible person at IoU >= .50."""
    owners = {}

    def reserve(person, visited):
        for index in overlaps.get(person, ()):
            if index in visited:
                continue
            visited.add(index)
            if index not in owners or reserve(owners[index], visited):
                owners[index] = person
                return True
        return False

    return sum(reserve(person, set()) for person in people)


def reference_rays(support, panoptic, target_id, reference, cache_dir):
    """Compare the three registered rays only when all three real pixels belong to the designated person."""
    height, width = panoptic.shape
    cells = support["cells"]
    if len(cells) != 3 or any(not (0 <= x < width and 0 <= y < height and z > 0 and radial >= z)
                              for x, y, radial, z in cells):
        raise ValueError("Invalid native near-surface provenance")
    if any(panoptic[y, x] != target_id for x, y, _, _ in cells):
        return dict(onTarget=False, errorPct=None)
    path = cache_dir / reference["sourceCre"]
    if hashlib.sha256(path.read_bytes()).hexdigest() != reference["sourceCreSha256"]:
        raise ValueError(f"Reference depth hash differs: {path}")
    with gzip.open(path, "rb") as stream:
        values = np.frombuffer(stream.read(), dtype="<f2")
    h, w = map(int, values[:2])
    depth = values[2:].reshape(h, w)
    ranges = []
    for x, y, radial, z in cells:
        ref_z = float(depth[int((y + .5) * h / height), int((x + .5) * w / width)])
        if not np.isfinite(ref_z) or ref_z <= 0:
            return dict(onTarget=True, errorPct=None)
        ranges.append(ref_z * radial / z)
    return dict(onTarget=True, errorPct=100 * abs(support["rangeM"] / min(ranges) - 1))


def measure_frame(frame, source, reference, cache_dir, masks, target):
    mask_path = cache_dir / reference["sourceMask"]
    if hashlib.sha256(mask_path.read_bytes()).hexdigest() != reference["sourceMaskSha256"]:
        raise ValueError(f"Reference hash differs for {frame['id']}")
    size = (source["width"], source["height"])
    with Image.open(mask_path) as image:
        rgb = np.asarray(image.convert("RGB").resize(size, Image.Resampling.NEAREST), dtype=np.int32)
    panoptic = (rgb[..., 0] << 16) | (rgb[..., 1] << 8) | rgb[..., 2]
    ids, counts = np.unique(panoptic, return_counts=True)
    areas = dict(zip(ids.tolist(), counts.tolist()))
    people = [gid for gid in areas if gid >> 16 == 12]
    target_id = (12 << 16) | target if target is not None else None
    proposals = []
    overlaps = {}
    for index, mask in enumerate(frame["masks"]):
        left, top, right, bottom = mask["roi"]
        if not (0 <= left < right <= size[0] and 0 <= top < bottom <= size[1]):
            raise ValueError(f"Outside source geometry: {frame['id']}/{index}")
        height, width = bottom - top, right - left
        blob = masks.read(f"{frame['id']}/{index}.bits")
        bits = np.unpackbits(np.frombuffer(blob, dtype=np.uint8), bitorder="little")
        if len(blob) != (width*height + 7)//8 or bits[width*height:].any():
            raise ValueError(f"Invalid packed length or padding: {frame['id']}/{index}")
        foreground = bits[:width*height].reshape(height, width).astype(bool)
        area = int(foreground.sum())
        if not area or area != mask["area"]:
            raise ValueError(f"Native foreground area differs: {frame['id']}/{index}")
        ids, counts = np.unique(panoptic[top:bottom, left:right][foreground], return_counts=True)
        intersections = dict(zip(ids.tolist(), counts.tolist()))
        ious = {gid: overlap / (area + areas[gid] - overlap) for gid, overlap in intersections.items()}
        best = max(ious, key=ious.get)
        majority = max(intersections, key=intersections.get)
        for person in people:
            if ious.get(person, 0.) >= .50:
                overlaps.setdefault(person, []).append(index)
        proposals.append(dict(index=index, bestPanopticId=best, bestIoU=ious[best], majorityPanopticId=majority,
                              purity=intersections[majority]/area, targetIoU=ious.get(target_id, 0.)))
    best_target = max(proposals, key=lambda row: row["targetIoU"], default=None)
    target_visible = target_id in areas
    target_matched = target_visible and best_target is not None and best_target["targetIoU"] >= .50
    ray_reference = None
    if target_matched:
        support = frame["masks"][best_target["index"]].get("measuredRaySupport")
        if support is not None:
            ray_reference = reference_rays(support, panoptic, target_id, reference, cache_dir)
    return dict(id=frame["id"], sourceFrame=source["frameNumber"], annotation=reference["annotationType"],
                rayReference=ray_reference,
                masks=len(proposals), people=len(people), matches=matched_people(people, overlaps),
                targetVisible=target_visible, targetMatched=target_matched,
                targetMaskIndex=best_target["index"] if target_matched else None), proposals


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--package", type=Path, required=True, help="prepare_walkmate_sanpo_replay output with references")
    parser.add_argument("--cache", type=Path, required=True, help="SANPO source cache from the preparation step")
    parser.add_argument("--nominal", type=Path, required=True, help="secondary-walking-nominal.json")
    parser.add_argument("--masks", type=Path, required=True, help="secondary-walking-masks.zip")
    parser.add_argument("--target", action="append", default=[], metavar="CLIP,INSTANCE,START_FRAME")
    parser.add_argument("--per-mask", type=Path, help="Optional JSON with panoptic overlaps for each native proposal")
    args = parser.parse_args()
    targets = {}
    for value in args.target:
        clip, instance, start = value.split(",")
        if clip in targets:
            parser.error(f"Repeated target for {clip}")
        targets[clip] = int(instance), int(start)
    manifest = {r["id"]: r for r in load_json(args.package / "recorded-input/manifest.json")}
    with (args.package / "reference-index.csv").open(newline="") as stream:
        references = {r["id"]: r for r in csv.DictReader(stream)}
    totals = {}
    joined = {}
    seen = set()
    with zipfile.ZipFile(args.masks) as masks:
        for group in load_json(args.nominal):
            clip = group["drive"]
            if group["live"] or clip in totals:
                raise ValueError(f"Expected one all-frame replay of {clip}")
            target, start = targets.get(clip, (None, 0))
            counts = Counter()
            for frame in group["frames"]:
                fid = frame["id"]
                if fid in seen or manifest[fid]["drive"] != clip:
                    raise ValueError(f"Duplicate frame or source drive mismatch: {fid}")
                seen.add(fid)
                row, proposals = measure_frame(frame, manifest[fid], references[fid], args.cache, masks, target)
                if args.per_mask:
                    joined[fid] = proposals
                counts.update(frames=1, masks=row["masks"], visiblePeople=row["people"], matchedPeople=row["matches"])
                if row["annotation"] == "HUMAN_ANNOTATED":
                    counts.update(humanVisiblePeople=row["people"], humanMatchedPeople=row["matches"])
                if target is not None and row["sourceFrame"] >= start:
                    counts.update(targetVisible=row["targetVisible"], targetMatched=row["targetMatched"])
                    rays = row["rayReference"]
                    if rays is not None:
                        valid = rays["errorPct"] is not None
                        counts.update(targetThreeCellOutputs=1, targetThreeCellsOnPerson=rays["onTarget"],
                                      targetThreeCellsComparable=valid,
                                      targetThreeRaysWithinFivePercent=valid and rays["errorPct"] <= 5)
            totals[clip] = counts
    if seen != set(manifest) or not targets.keys() <= totals.keys():
        raise ValueError("The native replay and the requested reference suite differ")
    if args.per_mask:
        args.per_mask.write_text(json.dumps(joined))
    print(json.dumps(totals, indent=2))


if __name__ == "__main__":
    main()
