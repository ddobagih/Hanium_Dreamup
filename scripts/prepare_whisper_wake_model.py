#!/usr/bin/env python3
"""Prepare the exact Korean Whisper wake model from pinned upstream sources.

Install scripts/whisper_wake_requirements.txt in a virtual environment first.
No recording, credential, or local file is uploaded. curl preserves TLS validation.
"""
from __future__ import annotations

import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[1]
DESTINATION = ROOT / "apps/android/app/src/main/assets/voice-models/whisper-wake"
MODEL_REV = "15d185f5379a06c7d546d82ca7296763fe8e3675"
CPP_REV = "2eeeba56e9edd762b4b38467bab96c2517163158"
WHISPER_REV = "31243bad24cc746f07d4c8bfdd2d974872cb1803"
VAD_REV = "9ffd54a1e1ee413ddf265af9913beaf518d1639b"
HF = f"https://huggingface.co/seastar105/whisper-base-komixv2/resolve/{MODEL_REV}/"
# relative cache path, HTTPS URL, SHA-256; all are verified before conversion.
SOURCES = [
    ("model/config.json", HF + "config.json", "ec63fa6dba792162a9d0fdffce120f1e033a66f64b08c47092bbc67cd4736ceb"),
    ("model/generation_config.json", HF + "generation_config.json", "b726b0407c5d9bdafd225651fe3801247d76282f60a22f36673633233968b9e0"),
    ("model/vocab.json", HF + "vocab.json", "50d6a919f0a0601d56a04eb583c780d18553aa388254ba3158eb6a00f13e2c1a"),
    ("model/added_tokens.json", HF + "added_tokens.json", "9715fd2243b6f06a5858b5e32950d2853f73dd5bc201aafcf76f5082a2d8acd1"),
    ("model/model.safetensors", HF + "model.safetensors", "a3727bcfcf1b0557718636bcb1f2fdb92a42ccb927a6649730afbd9dca8d356b"),
    ("convert-h5-to-ggml.py", f"https://raw.githubusercontent.com/ggml-org/whisper.cpp/{CPP_REV}/models/convert-h5-to-ggml.py", "9cc282dfcd9a24da03ffa1b4123b5508ee935e19e369c33520b1a73f89440094"),
    ("openai-whisper/whisper/assets/mel_filters.npz", f"https://raw.githubusercontent.com/openai/whisper/{WHISPER_REV}/whisper/assets/mel_filters.npz", "7450ae70723a5ef9d341e3cee628c7cb0177f36ce42c44b7ed2bf3325f0f6d4c"),
    ("vad.bin", f"https://huggingface.co/ggml-org/whisper-vad/resolve/{VAD_REV}/ggml-silero-v6.2.0.bin", "2aa269b785eeb53a82983a20501ddf7c1d9c48e33ab63a41391ac6c9f7fb6987"),
]
OUTPUT_HASHES = {
    "model.bin": "777fc6ff35f369d1cab3e500197fad94a90e75d760bf0a6bedd849ef658194bf",
    "vad.bin": "2aa269b785eeb53a82983a20501ddf7c1d9c48e33ab63a41391ac6c9f7fb6987",
}


def digest(path: Path) -> str:
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def matches(path: Path, expected: str) -> bool:
    return path.is_file() and not path.is_symlink() and digest(path) == expected


def download(url: str, path: Path, expected: str) -> None:
    if matches(path, expected):
        return
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="download-", dir=path.parent) as temporary:
        staged = Path(temporary) / "payload"
        subprocess.run([
            "curl", "--fail", "--location", "--silent", "--show-error",
            "--proto", "=https", "--proto-redir", "=https", "--connect-timeout", "30",
            "--max-time", "600", "--retry", "2", "--output", str(staged), url,
        ], check=True)
        if not matches(staged, expected):
            raise ValueError(f"Downloaded model input checksum mismatch: {path.name}")
        os.replace(staged, path)


def install_verified(model: Path, vad: Path, destination: Path) -> None:
    destination.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="prepare-", dir=destination) as temporary:
        stage = Path(temporary)
        for name, source in [("model.bin", model), ("vad.bin", vad)]:
            shutil.copyfile(source, stage / name)
            if not matches(stage / name, OUTPUT_HASHES[name]):
                raise ValueError(f"Converted model checksum mismatch: {name}")
        # Never overwrite a usable model with an unchecked conversion/download.
        for name in OUTPUT_HASHES:
            os.replace(stage / name, destination / name)


def prepare(destination: Path, cache: Path, check_only: bool = False) -> None:
    if all(matches(destination / name, sha) for name, sha in OUTPUT_HASHES.items()):
        print(f"Whisper wake model verified: {destination}")
        return
    if check_only:
        raise ValueError("Whisper wake assets are missing or have a wrong checksum")
    for relative, url, sha in SOURCES:
        print(f"Preparing {relative}", flush=True)
        download(url, cache / relative, sha)
    with tempfile.TemporaryDirectory(prefix="convert-", dir=cache) as temporary:
        environment = dict(os.environ, HF_HUB_OFFLINE="1", TRANSFORMERS_OFFLINE="1")
        subprocess.run([
            sys.executable, str(cache / "convert-h5-to-ggml.py"), str(cache / "model"),
            str(cache / "openai-whisper"), temporary,
        ], check=True, env=environment)
        install_verified(Path(temporary) / "ggml-model.bin", cache / "vad.bin", destination)
    print(f"Whisper wake model prepared and verified: {destination}")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--destination", type=Path, default=DESTINATION)
    parser.add_argument("--cache", type=Path, default=ROOT / ".cache/whisper-wake")
    parser.add_argument("--check", action="store_true", help="verify only, without downloads or conversion")
    args = parser.parse_args()
    try:
        prepare(args.destination.resolve(), args.cache.resolve(), args.check)
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        print(f"Whisper preparation failed: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
