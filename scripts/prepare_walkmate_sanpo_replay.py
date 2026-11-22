#!/usr/bin/env python3
"""Prepare selected SANPO-Real frames for WalkMate's Android RGB-D replay.

Requires Python 3.10+, NumPy and Pillow. Use --suite to select the clip set.
The source objects are cached by their public bucket keys. Only the contents of
recorded-input/ go to the Android replay. References remain in the host cache.
Keep source-info.json with redistributed data for attribution and modifications.
"""

from __future__ import annotations

import argparse
import csv
import gzip
import hashlib
import json
import tempfile
import time
from concurrent.futures import ThreadPoolExecutor
from functools import partial
from http.client import IncompleteRead
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.request import urlopen

import numpy as np
from PIL import Image, __version__ as pillow_version, features


BUCKET = "https://storage.googleapis.com/gresearch/sanpo_dataset/v0/"
RELEASE = "https://github.com/google-research-datasets/sanpo_dataset"
TEST_SPLIT = "sanpo-real/splits/test_session_ids.txt"
CLIPS = {
    "main": (
        ("station", "wta4PcYCd4Kfjw_DuB8Bd-dO2Du3ZcnN", 386, 425),
        ("park", "aB4DNysDqvFy2eQl_EBL1tEt-o-WqvHa", 45, 92),
        ("clear", "i2jglnBfoIqIIA7ojQGe-4vK07hUm4T3", 16, 46),
    ),
    "holdout": (
        ("urban2", "eHxtA669WpN381O4ZjVAmG3-3ZUewuXr", 288, 320),
        ("plaza2", "hxNvEqHKvg9ut5trf5UirAjJzhA4ctme", 0, 24),
    ),
    "walking-controls": (
        ("glass", "ic_BpoiSOIW-7_mffGenT6yissRNiPzT", 146, 180),
        # The first 25 frames also occur in the holdout clip plaza2.
        ("cross", "hxNvEqHKvg9ut5trf5UirAjJzhA4ctme", 0, 36),
        ("walkers", "rvi-MNk-cw0yRg8U9ANH8RyDlJdfAjSt", 0, 54),
    ),
    "distance-voice": (
        ("followpark", "aB4DNysDqvFy2eQl_EBL1tEt-o-WqvHa", 96, 276),
        ("passurban", "eHxtA669WpN381O4ZjVAmG3-3ZUewuXr", 24, 150),
    ),
}
DEPTH_WIDTH, DEPTH_HEIGHT = 320, 180
DISTANCE_VOICE_PEOPLE = {"followpark": 7, "passurban": 5}
HASH_COLUMNS = (
    "session", "frame", "sourceRgb", "sourceRgbSha256", "sourceZed",
    "sourceZedSha256", "replayRgbSha256", "replayDepthSha256", "valid320x180",
)
REFERENCE_COLUMNS = (
    "id", "annotationType", "sourceMask", "sourceMaskSha256", "sourceCre", "sourceCreSha256",
)


def sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def fetch(cache: Path, key: str) -> Path:
    target = cache / key
    if target.is_file():
        return target
    target.parent.mkdir(parents=True, exist_ok=True)
    for attempt in range(3):
        try:
            with urlopen(BUCKET + key, timeout=45) as response:
                data = response.read()
            break
        except (URLError, OSError, IncompleteRead) as error:
            if isinstance(error, HTTPError) and error.code != 429 and error.code < 500:
                raise
            if attempt == 2:
                raise
            time.sleep(2 ** attempt)
    with tempfile.TemporaryDirectory(dir=target.parent) as staging:
        pending = Path(staging) / "object"
        pending.write_bytes(data)
        pending.replace(target)
    return target


def replay_depth(source: Path, source_size: tuple[int, int]) -> np.ndarray:
    # The first two little-endian float16 values are height and width.
    with gzip.open(source, "rb") as stream:
        values = np.frombuffer(stream.read(), dtype="<f2")
    width, height = source_size
    if tuple(values[:2]) != (height, width) or values.size != 2 + height * width:
        raise ValueError(f"ZED shape differs from the source RGB: {source.name}")
    z = values[2:].reshape(height, width)
    x = ((np.arange(DEPTH_WIDTH) + 0.5) * width / DEPTH_WIDTH).astype(int)
    y = ((np.arange(DEPTH_HEIGHT) + 0.5) * height / DEPTH_HEIGHT).astype(int)
    metres = z[y[:, None], x].astype(np.float32)
    valid = np.isfinite(metres) & (metres > 0) & (metres <= 65.534)
    mm = np.zeros(metres.shape, dtype="<u2")
    mm[valid] = np.maximum(1, np.rint(1000 * metres[valid]).astype(np.int32))
    return mm


def prepare_frame(frame, *, clip, session, start, camera, cache, replay, annotations):
    camera_key = f"sanpo-real/{session}/camera_chest/left"
    stem = f"{frame:06d}"
    frame_id = f"{clip}-{stem}"
    rgb_key = f"{camera_key}/video_frames/{stem}.png"
    zed_key = f"{camera_key}/zed_depth_maps/{stem}.float16.gz"
    rgb_file, zed_file = fetch(cache, rgb_key), fetch(cache, zed_key)
    params = camera["left_camera_params"]
    source_size = (params["image_width"], params["image_height"])
    width, height = (dim // 2 for dim in source_size)
    png, depth = replay / f"{frame_id}.png", replay / f"{frame_id}.u16"
    with Image.open(rgb_file) as source:
        if source.size != source_size:
            raise ValueError(f"RGB size differs from the left-camera calibration: {rgb_key}")
        rgb = source.convert("RGB").resize((width, height), Image.Resampling.LANCZOS)
        rgb.save(png, compress_level=1)
    mm = replay_depth(zed_file, source_size)
    mm.tofile(depth)
    packet = dict(
        id=frame_id, drive=clip, frameNumber=frame, sourceFrame=frame,
        captureOffsetMs=round((frame - start) * 1000 / camera["fps"]),
        width=width, height=height, depthWidth=DEPTH_WIDTH, depthHeight=DEPTH_HEIGHT,
        fx=params["fx"] * width / source_size[0], fy=params["fy"] * height / source_size[1],
        cx=params["cx"] * width / source_size[0], cy=params["cy"] * height / source_size[1],
    )
    hashes = (session, frame, rgb_key, sha256(rgb_file), zed_key, sha256(zed_file),
              sha256(png), sha256(depth), int(np.count_nonzero(mm)))
    reference = None
    if annotations is not None:
        mask = f"{camera_key}/segmentation_masks/{stem}.png"
        cre = f"{camera_key}/depth_maps/{stem}.float16.gz"
        reference = (frame_id, annotations[str(frame)], mask, sha256(fetch(cache, mask)),
                     cre, sha256(fetch(cache, cre)))
    return packet, hashes, reference


def write_csv(path, columns, rows):
    with path.open("w", encoding="utf-8", newline="") as output:
        writer = csv.writer(output)
        writer.writerow(columns)
        writer.writerows(rows)


def write_distance_voice_boxes(path, cache, packets, references):
    """Write the single labelled person's box for the opt-in speech control."""
    boxes = {}
    for packet, reference in zip(packets, references, strict=True):
        frame_id, _, mask_key, _, _, _ = reference
        if packet["id"] != frame_id:
            raise ValueError(f"Unmatched reference for {packet['id']}")
        person = DISTANCE_VOICE_PEOPLE[packet["drive"]]
        with Image.open(cache / mask_key) as source:
            rgb = np.asarray(source.convert("RGB"))
        # SANPO's red channel is the class; green and blue encode the instance.
        mask = (rgb[:, :, 0] == 12) & (rgb[:, :, 1] == person // 256) & (rgb[:, :, 2] == person % 256)
        y, x = np.nonzero(mask)
        height, width = mask.shape
        boxes[frame_id] = [int(x.min()) / width, int(y.min()) / height,
                           (int(x.max()) + 1) / width, (int(y.max()) + 1) / height] if x.size else None
    path.write_text(json.dumps(boxes, separators=(",", ":")), encoding="utf-8")


def prepare(package, cache, suite, with_references, workers):
    replay = package / "recorded-input"
    replay.mkdir(parents=True)
    members = set(fetch(cache, TEST_SPLIT).read_text().splitlines())
    metadata_keys = [TEST_SPLIT]
    if with_references:
        metadata_keys.extend(("labelmap.json", "labeltype.json"))
    scenes, packets, hashes, references = [], [], [], []
    with ThreadPoolExecutor(max_workers=workers) as pool:
        for clip, session, start, end in CLIPS[suite]:
            folder = f"sanpo-real/{session}"
            description = f"{folder}/description.json"
            info = json.loads(fetch(cache, description).read_bytes())
            metadata_keys.append(description)
            if session not in members or info["session_video_metadata"]["ego_motion"] != "EGO_MOTION_WALKING":
                raise ValueError(f"Expected a walking session from the SANPO-Real test split: {session}")
            index = info["session_camera_location"].index("camera_chest")
            camera = info["session_camera_details"][index]
            if camera["fps"] != 15:
                raise ValueError(f"Expected the recorded 15 fps chest camera: {session}")
            annotation_key = f"{folder}/camera_chest/left/frame_segmentation_annotation_type.json"
            annotations = None
            if with_references:
                annotations = json.loads(fetch(cache, annotation_key).read_bytes())
                metadata_keys.append(annotation_key)
            scenes.append(dict(drive=clip, session=session, firstFrame=start, lastFrame=end,
                               nominalFps=camera["fps"], calibration=description, annotationTypes=annotation_key))
            convert = partial(prepare_frame, clip=clip, session=session, start=start, camera=camera,
                              cache=cache, replay=replay, annotations=annotations)
            for packet, row, reference in pool.map(convert, range(start, end + 1)):
                packets.append(packet)
                hashes.append(row)
                if reference is not None:
                    references.append(reference)
            print(f"{clip}: {end - start + 1} frames", flush=True)

    manifest = replay / "manifest.json"
    # Preserve each suite's original serialization for byte-for-byte comparison.
    manifest.write_text(json.dumps(packets, indent=None if suite == "holdout" else 2), encoding="utf-8")
    hash_file = package / "input-file-hashes.csv"
    write_csv(hash_file, HASH_COLUMNS, hashes)
    if with_references:
        write_csv(package / "reference-index.csv", REFERENCE_COLUMNS, references)
        if suite == "distance-voice":
            write_distance_voice_boxes(package / "distance-oracle-recorded-boxes.json", cache, packets, references)
    provenance = {
        "dataset": "SANPO-Real v0, Sagar M. Waghmare et al., WACV 2025, Google Research",
        "release": RELEASE, "datasetLicense": "https://creativecommons.org/licenses/by/4.0/",
        "sourceRoot": BUCKET, "suite": suite, "scenes": scenes,
        "sourceMetadataSha256": {key: sha256(fetch(cache, key)) for key in metadata_keys},
        "adaptation": "Chest-left RGB resized to half each dimension with Lanczos; intrinsics scaled to that grid. "
                      "Aligned ZED camera-Z sampled at 320x180 cell centres in little-endian uint16 millimetres. "
                      "Zero marks missing, nonpositive, nonfinite or out-of-range depth.",
        "timing": "captureOffsetMs is rounded from consecutive source indices and nominal FPS, starting at each clip.",
        "geometry": "Walking replay uses ZED as Full. No ARCore Raw/confidence, world pose or wearer offset is supplied.",
        "referencesDownloaded": with_references,
        "references": "Optional depth_maps (CREStereo) uses the same stereo pair as ZED. "
                      "segmentation_masks holds panoptic labels. frame_segmentation_annotation_type.json "
                      "distinguishes human keyframes from machine-propagated masks. These are host references.",
        "encoding": {"numpy": np.__version__, "Pillow": pillow_version, "PillowZlib": features.version_codec("zlib")},
        "manifestSha256": sha256(manifest), "inputFileHashesSha256": sha256(hash_file),
    }
    (package / "source-info.json").write_text(json.dumps(provenance, indent=2) + "\n", encoding="utf-8")
    print(f"manifest.json SHA-256 {provenance['manifestSha256']}")
    print(f"input-file-hashes.csv SHA-256 {provenance['inputFileHashesSha256']}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True, help="New or empty directory for one replay package")
    parser.add_argument("--suite", choices=CLIPS, default="main",
                        help="main (119 frames), holdout (58), walking-controls (127, 25 overlap holdout), "
                             "or distance-voice (308 for numeric warning follow-up)")
    parser.add_argument("--cache", type=Path, help="Reusable source directory (default: sanpo-source beside output)")
    parser.add_argument("--with-references", action="store_true", help="Also cache CREStereo and original masks and index them")
    parser.add_argument("--workers", type=int, default=4, help="Maximum concurrent frame downloads/conversions (default: 4)")
    args = parser.parse_args()
    out = args.output.resolve()
    cache = (args.cache or out.parent / "sanpo-source").resolve()
    if args.workers < 1:
        parser.error("--workers must be positive")
    if out.exists() and (not out.is_dir() or any(out.iterdir())):
        parser.error("--output must be a new or empty directory")
    if cache.is_relative_to(out):
        parser.error("--cache must be outside the assembled output directory")
    out.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=out.parent) as staging:
        package = Path(staging) / "package"
        prepare(package, cache, args.suite, args.with_references, args.workers)
        package.rename(out)
    print(f"Replay: {out / 'recorded-input'}\nSource cache: {cache}")


if __name__ == "__main__":
    main()
