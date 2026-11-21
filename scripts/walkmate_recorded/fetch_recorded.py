"""Fetch the selected official recording members into a disposable local cache."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from io import BytesIO
from pathlib import Path
import os
import struct
import time
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen
import zipfile
import zlib

APPLE = "https://docs-assets.developer.apple.com/ml-research/datasets/arkitscenes/v1"
KITTI = "https://s3.eu-central-1.amazonaws.com/avg-kitti/raw_data"
SCENES = {
    "2011_09_26_drive_0009": list(range(30, 49, 3)) + list(range(145, 166, 2)) + list(range(362, 381, 2)),
    "2011_09_26_drive_0005": list(range(0, 16, 3)) + list(range(135, 154, 2)),
}
VIDEO = "41069021"


def download(url, headers=None):
    for attempt in range(3):
        try:
            with urlopen(Request(url, headers=headers or {}), timeout=50) as response:
                if headers and headers.get("Range"):
                    expected = headers["Range"][6:]
                    field = response.headers.get("Content-Range", "")
                    if response.status != 206 or not field.startswith("bytes " + expected + "/"):
                        raise ValueError(f"Expected range {expected}, received {field}")
                return response.read()
        except HTTPError as exc:
            if exc.code < 500 or attempt == 2:
                raise
        except (URLError, TimeoutError):
            if attempt == 2:
                raise
        time.sleep(attempt + 1)


def save(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(path.suffix + ".part")
    tmp.write_bytes(data)
    tmp.replace(path)


class RangeArchive:
    """Let ZipFile read the central directory; fetch each selected member in one request."""
    def __init__(self, url):
        self.url = url
        with urlopen(Request(url, headers={"Range": "bytes=0-3"}), timeout=30) as response:
            if response.status != 206 or response.read(4) != b"PK\x03\x04":
                raise ValueError("Expected a range-enabled zip archive")
            self.length = int(response.headers["Content-Range"].split("/")[-1])
        self.pos = 0
        with zipfile.ZipFile(self) as archive:
            self.stream = {entry.filename: entry for entry in archive.infolist()}
            offsets = sorted(entry.header_offset for entry in self.stream.values())
            self.next_offset = dict(zip(offsets, offsets[1:] + [archive.start_dir]))

    def seek(self, offset, whence=0):
        start = (0, self.pos, self.length)[whence]
        self.pos = max(0, min(self.length, start + offset))
        return self.pos

    def tell(self):
        return self.pos

    def seekable(self):
        return True

    def read(self, size=-1):
        start = self.pos
        self.pos = self.length if size < 0 else min(self.length, start + size)
        return self.range(start, self.pos) if self.pos > start else b""

    def range(self, start, stop):
        return download(self.url, {"Range": f"bytes={start}-{stop-1}", "Accept-Encoding": "identity"})

    def member(self, name):
        info = self.stream[name]
        raw = self.range(info.header_offset, self.next_offset[info.header_offset])
        if raw[:4] != b"PK\x03\x04":
            raise ValueError(name)
        name_len, extra_len = struct.unpack_from("<HH", raw, 26)
        start = 30 + name_len + extra_len
        if raw[30:30+name_len].decode() != name:
            raise ValueError("Mismatched header: " + name)
        packed = raw[start:start + info.compress_size]
        if info.compress_type == zipfile.ZIP_STORED:
            data = packed
        elif info.compress_type == zipfile.ZIP_DEFLATED:
            data = zlib.decompress(packed, -15)
        else:
            raise ValueError("Unsupported compression")
        if len(data) != info.file_size or zlib.crc32(data) != info.CRC:
            raise ValueError("Invalid recorded data: " + name)
        return data


def acquire(root):
    root.mkdir(parents=True, exist_ok=True)
    fixed = {
        "41069021.zip": f"{APPLE}/upsampling/Validation/{VIDEO}.zip",
        "41069021_3dod_annotation.json": f"{APPLE}/raw/Validation/{VIDEO}/{VIDEO}_3dod_annotation.json",
        "lowres_wide_intrinsics.zip": f"{APPLE}/raw/Validation/{VIDEO}/lowres_wide_intrinsics.zip",
        "2011_09_26_calib.zip": f"{KITTI}/2011_09_26_calib.zip",
    }
    for drive in SCENES:
        fixed[drive + "-labels.zip"] = f"{KITTI}/{drive}/{drive}_tracklets.zip"
    for name, url in fixed.items():
        if not (root / name).is_file():
            save(root / name, download(url))
    for drive, frames in SCENES.items():
        folders = {"image_02": "png", "image_03": "png", "velodyne_points": "bin"}
        selected = [f"{sensor}/timestamps.txt" for sensor in folders]
        selected.extend(f"{sensor}/data/{frame:010d}.{suffix}" for frame in frames for sensor, suffix in folders.items())
        missing = [name for name in selected if not (root / drive / name).is_file()]
        if not missing:
            continue
        archive = RangeArchive(f"{KITTI}/{drive}/{drive}_sync.zip")
        prefix = drive[:10] + "/" + drive + "_sync/"
        def fetch(name):
            data = archive.member(prefix + name)
            save(root / drive / name, data)
            return len(data)
        with ThreadPoolExecutor(max_workers=8) as pool:
            total = sum(pool.map(fetch, missing))
        print(drive, len(frames), "frames,", total, "bytes downloaded", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("cache", type=Path)
    acquire(parser.parse_args().cache)
