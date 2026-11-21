"""Prepare co-registered depth inputs, RGB and independent references for Android replay.

KITTI tracklet boxes define object membership for Velodyne references, never input depth.
ARKitScenes Faro ranges score predeclared planar patches; furniture is not a labelled WalkMate person.
"""
from io import BytesIO
import argparse
import hashlib
import json
from pathlib import Path
import xml.etree.ElementTree as ET
from zipfile import ZipFile

import cv2
import numpy as np
from PIL import Image

from fetch_recorded import SCENES, VIDEO, acquire

TARGET = {"Pedestrian": "person", "Car": "passenger_car", "Truck": "truck"}
PATCHES = [("center", .5, .5), ("upper_left", .27, .30), ("upper_right", .73, .30),
           ("lower_left", .27, .70), ("lower_right", .73, .70)]


def frame_files(out, name, rgb, z_mm, confidence):
    assert z_mm.ndim == 2 and confidence.shape == z_mm.shape
    files = {"raw": name + ".u16", "confidence": name + ".u8"}
    (out / files["raw"]).write_bytes(z_mm.astype("<u2").tobytes())
    (out / files["confidence"]).write_bytes(confidence.astype("u1").tobytes())
    if rgb is not None:
        files["rgb"] = name + ".png"
        (out / files["rgb"]).write_bytes(rgb)
    return files


def regions_apple(cache, out):
    frames = []
    annotation = json.loads((cache / f"{VIDEO}_3dod_annotation.json").read_text())
    labels = sorted({item["label"] for item in annotation["data"]})
    with ZipFile(cache / f"{VIDEO}.zip") as source:
        groups = {}
        for kind in ("highres_depth", "lowres_depth", "confidence", "wide"):
            groups[kind] = {Path(p).stem: p for p in source.namelist() if f"/{kind}/" in p and p.endswith(".png")}
        ids = sorted(groups["wide"])
        assert len(ids) == 20 and all(set(v) == set(ids) for v in groups.values())
        for key in ids:
            def array(kind):
                return np.asarray(Image.open(BytesIO(source.read(groups[kind][key]))))
            ref = array("highres_depth")
            depth = array("lowres_depth")
            conf = array("confidence")
            assert set(np.unique(conf)).issubset({0, 1, 2}), np.unique(conf)
            confidence = np.choose(conf, [0, 128, 255]).astype("u1")
            h, w = ref.shape
            row = {"id": "arkit-" + key, "clip": "arkit-" + key, "dataset": "arkit",
                   "time_ms": round(float(key.split("_")[1]) * 1000), "width": w, "height": h,
                   "depth_width": depth.shape[1], "depth_height": depth.shape[0],
                   "refs": [], "ignored": []}
            # All 20 RGB frames were reviewed for physical people, cars and trucks. One contains a printed photograph.
            row["negative_classes"] = sorted(TARGET.values())
            row.update(frame_files(out, row["id"], source.read(groups["wide"][key]), depth, confidence))
            for label, x, y in PATCHES:
                left, top, right, bottom = x - .08, y - .10, x + .08, y + .10
                patch = ref[round(h*top):round(h*bottom), round(w*left):round(w*right)]
                valid = patch[patch > 0].astype(float) / 1000
                ratio = len(valid) / patch.size
                p10, mid, p90 = np.quantile(valid, [.1, .5, .9]) if len(valid) else (0., 0., 0.)
                eligible = ratio >= .8 and .30 <= mid <= 8 and p90-p10 <= max(.06, .04*mid)
                row["refs"].append({"id": label, "cls": "recorded_surface", "bbox": [left, top, right-left, bottom-top],
                                    "ref_z": round(float(mid), 5) if eligible else None,
                                    "ref_count": len(valid), "coverage": round(ratio, 4),
                                    "span": round(float(p90-p10), 4), "source": "Faro_plane"})
            frames.append(row)
    return frames, labels


def floats(line):
    return np.array([float(v) for v in line.split()])


def calibration(cache):
    with ZipFile(cache / "2011_09_26_calib.zip") as source:
        def fields(name):
            text = source.read(next(n for n in source.namelist() if n.endswith(name))).decode()
            return dict(s.split(":", 1) for s in text.splitlines() if ":" in s)
        camera, lidar = fields("calib_cam_to_cam.txt"), fields("calib_velo_to_cam.txt")
    p2 = floats(camera["P_rect_02"]).reshape(3, 4)
    p3 = floats(camera["P_rect_03"]).reshape(3, 4)
    rect = floats(camera["R_rect_00"]).reshape(3, 3)
    rotation = rect @ floats(lidar["R"]).reshape(3, 3)
    offset = rect @ floats(lidar["T"]) + np.linalg.solve(p2[:, :3], p2[:, 3])
    baseline = np.linalg.solve(p2[:, :3], p2[:, 3])[0] - np.linalg.solve(p3[:, :3], p3[:, 3])[0]
    return rotation, offset, p2[:, :3], float(baseline), float(p2[0, 2] - p3[0, 2])


def stereo_depth(left, right, focal, baseline, center_shift, matcher):
    left_gray = cv2.cvtColor(left, cv2.COLOR_BGR2GRAY)
    right_gray = cv2.cvtColor(right, cv2.COLOR_BGR2GRAY)
    # OpenCV leaves a search-width border even when the actual correspondence is inside both
    # physical camera images. Extend only the cost-volume search domain, then reject any candidate
    # whose left or right matching window touches the extension.
    border = matcher.getNumDisparities() + matcher.getBlockSize()
    w = left_gray.shape[1]
    def disparity(first, second):
        a = cv2.copyMakeBorder(first, 0, 0, border, border, cv2.BORDER_CONSTANT, value=0)
        b = cv2.copyMakeBorder(second, 0, 0, border, border, cv2.BORDER_CONSTANT, value=0)
        return matcher.compute(a, b)[:,border:border+w].astype("f4") / 16
    disp = disparity(left_gray, right_gray)
    reverse = disparity(right_gray[:,::-1], left_gray[:,::-1])[:,::-1]
    y, x = np.indices(disp.shape)
    rx = np.rint(x - disp).astype(int)
    safe = rx.clip(0, disp.shape[1]-1)
    stable = (disp > center_shift) & (rx >= 0) & (rx < disp.shape[1]) & (reverse[y,safe] > 0)
    half = matcher.getBlockSize() // 2
    stable &= (x >= half) & (x < w-half) & (rx >= half) & (rx < w-half)
    stable &= (y >= half) & (y < disp.shape[0]-half)
    stable &= np.abs(reverse[y,safe] - disp) <= 1.5
    mm = np.zeros(disp.shape, dtype=np.float32)
    np.divide(focal * baseline * 1000., disp - center_shift, out=mm, where=stable)
    stable &= (mm >= 200) & (mm <= 60000)
    size = (320, round(320 * left.shape[0] / left.shape[1]))
    raw = np.where(stable, np.rint(mm), 0).astype("uint16")
    d = cv2.resize(raw, size, interpolation=cv2.INTER_NEAREST_EXACT)
    return d, np.where(d > 0, 255, 0).astype("u1")


def tracklets(cache, drive):
    with ZipFile(cache / (drive + "-labels.zip")) as archive:
        root = ET.fromstring(archive.read(next(n for n in archive.namelist() if n.endswith(".xml"))))
    by_frame = {}
    for idx, item in enumerate(root.findall("./tracklets/item")):
        cls = item.findtext("objectType")
        dims = [float(item.findtext(k)) for k in ("l", "w", "h")]
        first = int(item.findtext("first_frame"))
        for i, p in enumerate(item.findall("./poses/item")):
            # KITTI tracklets use a bottom-centred Velodyne box, with yaw around +Z.
            if abs(float(p.findtext("rx"))) > 1e-6 or abs(float(p.findtext("ry"))) > 1e-6:
                raise ValueError("Unexpected non-yaw KITTI tracklet")
            by_frame.setdefault(first+i, []).append((idx, cls, dims, [float(p.findtext(k)) for k in ("tx","ty","tz")],
                                                    float(p.findtext("rz")), int(p.findtext("occlusion") or -1)))
    return by_frame


def kitti_labels(objects, cloud, cal, image_size, sync):
    rcam, tcam, k, _, _ = cal
    w, h = image_size
    refs, ignore = [], []
    surface_camera = cloud @ rcam.T + tcam
    for idx, label, (length, width, height), center, yaw, occlusion in objects:
        c, s = np.cos(yaw), np.sin(yaw)
        rotation = np.array([[c, -s, 0], [s, c, 0], [0, 0, 1.]])
        corners = np.array([[a*length/2, b*width/2, d*height] for a in (-1,1) for b in (-1,1) for d in (0,1)])
        camera = (corners @ rotation.T + center) @ rcam.T + tcam
        visible = camera[:,2] > .1
        if not visible.any():
            continue
        pix = camera[visible] @ k.T
        pix = pix[:,:2] / pix[:,2,None]
        lo, hi = pix.min(axis=0), pix.max(axis=0)
        a = np.maximum([0,0], lo)
        b = np.minimum([w,h], hi)
        if np.any(b <= a):
            continue
        rect = [float(a[0]/w),float(a[1]/h),float((b[0]-a[0])/w),float((b[1]-a[1])/h)]
        if (not visible.all() or label not in TARGET or np.prod(b-a) < .2*np.prod(hi-lo)
                or min(b-a) < 3):
            ignore.append(rect)
            continue
        local = (cloud - center) @ rotation
        inside = ((np.abs(local[:,0]) <= length/2) & (np.abs(local[:,1]) <= width/2)
                  & (local[:,2] >= .12) & (local[:,2] <= height))
        body = surface_camera[inside]
        body = body[body[:,2] > .1]
        if len(body):
            projected = body @ k.T
            uv = projected[:,:2] / projected[:,2,None]
            body = body[(uv[:,0]>=0)&(uv[:,0]<w)&(uv[:,1]>=0)&(uv[:,1]<h)]
        range_ok = sync and len(body) >= 5
        z = float(np.quantile(body[:,2], .2)) if range_ok else None
        radial = float(np.quantile(np.linalg.norm(body,axis=1), .2)) if range_ok else None
        refs.append({"id": str(idx), "cls": TARGET[label], "bbox": rect, "occlusion": occlusion,
                     "ref_count": len(body), "ref_z": z, "ref_radial": radial, "source": "Velodyne_object_surface"})
    return refs, ignore


def kitti_frames(cache, out):
    cal = calibration(cache)
    matcher = cv2.StereoSGBM_create(minDisparity=0, numDisparities=256, blockSize=5,
        P1=8*25, P2=32*25, disp12MaxDiff=1, uniquenessRatio=10, speckleWindowSize=50,
        speckleRange=2, mode=cv2.STEREO_SGBM_MODE_SGBM_3WAY)
    frames = []
    for drive, selected in SCENES.items():
        directory = cache / drive
        labels = tracklets(cache, drive)
        times = {s: np.array((directory/s/"timestamps.txt").read_text().splitlines(),dtype="datetime64[ns]").astype("int64")
                 for s in ("image_02","image_03","velodyne_points")}
        clip, previous = -1, -99
        for index in selected:
            if index - previous > 3:
                clip += 1
            previous = index
            seq = f"{drive}-{clip}"
            col = f"{index:010d}"
            png = (directory/"image_02"/"data"/(col+".png")).read_bytes()
            left = cv2.imdecode(np.frombuffer(png,dtype="u1"), cv2.IMREAD_COLOR)
            right = cv2.imread(str(directory/"image_03"/"data"/(col+".png")))
            assert right.shape == left.shape
            h,w = left.shape[:2]
            raw,confidence = stereo_depth(left,right,cal[2][0,0],cal[3],cal[4],matcher)
            lidar_dt = abs(int(times["velodyne_points"][index])-int(times["image_02"][index])) / 1e6
            stereo_dt = abs(int(times["image_03"][index])-int(times["image_02"][index])) / 1e6
            sync = lidar_dt <= 50 and stereo_dt <= 20
            cloud = np.fromfile(directory/"velodyne_points"/"data"/(col+".bin"),dtype="<f4").reshape(-1,4)[:,:3]
            refs,ignore = kitti_labels(labels.get(index,[]), cloud, cal, (w,h), sync)
            row = {"id": drive + "-" + col, "clip": seq, "dataset": "kitti",
                   "time_ms": round((int(times["image_02"][index])-int(times["image_02"][0]))/1e6)+1000,
                   "width": w, "height": h, "depth_width": raw.shape[1], "depth_height": raw.shape[0],
                   "intrinsics": [float(cal[2][0,0]),float(cal[2][1,1]),float(cal[2][0,2]),float(cal[2][1,2])],
                   "refs": refs, "ignored": ignore, "stereo_skew_ms": stereo_dt, "laser_skew_ms": lidar_dt}
            row.update(frame_files(out, row["id"], png, raw, confidence))
            frames.append(row)
    return frames


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("cache", type=Path)
    parser.add_argument("out", type=Path)
    args = parser.parse_args()
    acquire(args.cache)
    args.out.mkdir(parents=True,exist_ok=True)
    cv2.setNumThreads(1)
    apple, furniture = regions_apple(args.cache,args.out)
    kitti = kitti_frames(args.cache,args.out)
    manifest = {"schema": 1, "apple_classes": furniture, "frames": apple+kitti}
    encoded = json.dumps(manifest,allow_nan=False,separators=(",",":")).encode()
    (args.out/"recordings.json").write_bytes(encoded)
    for name,frames in (("arkit",apple),("kitti",kitti)):
        refs=[r for f in frames for r in f["refs"]]
        print("RECORDING_INPUT",name,"frames",len(frames),"objects_or_patches",len(refs),
              "has_reference",sum(r["ref_z"] is not None for r in refs),
              "within_8m",sum(r["ref_z"] is not None and .2<=r["ref_z"]<=8 for r in refs),flush=True)
    print("RECORDING_MANIFEST_SHA256",hashlib.sha256(encoded).hexdigest(),flush=True)


if __name__ == "__main__":
    main()
