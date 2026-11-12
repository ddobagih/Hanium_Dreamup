"""Model preparation failures must not replace valid installed model files."""
import hashlib
import importlib.util
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location(
    "whisper_preparer", Path(__file__).resolve().parents[1] / "scripts/prepare_whisper_wake_model.py"
)
prep = importlib.util.module_from_spec(spec)
spec.loader.exec_module(prep)


class WhisperPreparationTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.model = self.root / "model"
        self.vad = self.root / "vad"
        self.model.write_bytes(b"test model")
        self.vad.write_bytes(b"test vad")
        self.destination = self.root / "assets"
        self.hashes = {"model.bin": prep.digest(self.model), "vad.bin": prep.digest(self.vad)}
        patcher = patch.object(prep, "OUTPUT_HASHES", self.hashes)
        patcher.start()
        self.addCleanup(patcher.stop)

    def test_verified_pair_installs_and_check_does_not_download_or_convert(self):
        prep.install_verified(self.model, self.vad, self.destination)
        with patch.object(prep.subprocess, "run") as runner:
            prep.prepare(self.destination, self.root / "cache", check_only=True)
            prep.prepare(self.destination, self.root / "cache")
        runner.assert_not_called()
        self.assertEqual(self.model.read_bytes(), (self.destination / "model.bin").read_bytes())

    def test_bad_vad_preserves_both_previously_installed_files(self):
        prep.install_verified(self.model, self.vad, self.destination)
        self.vad.write_bytes(b"corrupt")
        with self.assertRaises(ValueError):
            prep.install_verified(self.model, self.vad, self.destination)
        self.assertEqual(b"test model", (self.destination / "model.bin").read_bytes())
        self.assertEqual(b"test vad", (self.destination / "vad.bin").read_bytes())
        self.assertEqual(["model.bin", "vad.bin"], sorted(p.name for p in self.destination.iterdir()))

    def test_missing_and_corrupt_assets_fail_check_without_network(self):
        with patch.object(prep.subprocess, "run") as runner:
            with self.assertRaises(ValueError):
                prep.prepare(self.destination, self.root / "cache", check_only=True)
            prep.install_verified(self.model, self.vad, self.destination)
            (self.destination / "model.bin").write_bytes(b"corrupt")
            with self.assertRaises(ValueError):
                prep.prepare(self.destination, self.root / "cache", check_only=True)
        runner.assert_not_called()

    def test_download_hash_failure_preserves_previous_cache(self):
        cached = self.root / "cached"
        cached.write_bytes(b"previous")
        def fake_download(args, **kwargs):
            Path(args[args.index("--output") + 1]).write_bytes(b"bad download")
        with patch.object(prep.subprocess, "run", side_effect=fake_download):
            with self.assertRaises(ValueError):
                prep.download("https://example.invalid/model", cached, self.hashes["model.bin"])
        self.assertEqual(b"previous", cached.read_bytes())
        self.assertEqual([], list(self.root.glob("download-*")))

    def test_download_transport_failure_leaves_no_installed_payload(self):
        target = self.root / "cached"
        with patch.object(prep.subprocess, "run", side_effect=subprocess.CalledProcessError(22, "curl")):
            with self.assertRaises(subprocess.CalledProcessError):
                prep.download("https://example.invalid/model", target, self.hashes["model.bin"])
        self.assertFalse(target.exists())
        self.assertEqual([], list(self.root.glob("download-*")))

    def test_model_symlink_is_not_accepted_as_verified_asset(self):
        link = self.root / "link"
        link.symlink_to(self.model)
        self.assertFalse(prep.matches(link, self.hashes["model.bin"]))


if __name__ == "__main__":
    unittest.main()
