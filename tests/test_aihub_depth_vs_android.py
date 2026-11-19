import csv
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path


SCRIPT = Path(__file__).resolve().parents[1] / "scripts/evaluate_aihub_depth_vs_android.py"


class AndroidDistanceEvaluationTest(unittest.TestCase):
    """Known numbers exercise the reporting CLI, independently of model accuracy."""

    def evaluate(self, gt_frames, predictions, *args):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            labels = root / "labels.json"
            labels.write_text(json.dumps(gt_frames), encoding="utf-8")
            pred = root / "predictions.csv"
            with pred.open("w", newline="", encoding="utf-8") as stream:
                writer = csv.DictWriter(stream, fieldnames=[
                    "frame_id", "class", "bbox", "distance_m", "depth_source", "source_valid"
                ])
                writer.writeheader()
                writer.writerows(predictions)
            subprocess.run(
                [sys.executable, str(SCRIPT), "--dataset-root", str(labels),
                 "--predictions-csv", str(pred), "--out-dir", str(root), *args],
                capture_output=True, text=True, check=True,
            )
            with (root / "match_detail.csv").open(newline="", encoding="utf-8") as stream:
                detail = {row["frame_id"]: row for row in csv.DictReader(stream)}
            return json.loads((root / "match_summary.json").read_text()), detail

    def test_relative_boundaries_and_coverage_include_misses(self):
        # A 2 m target permits 10 cm of error in either direction.
        distances = {
            "upper": 2.10, "lower": 1.90, "outside": 2.1001, "missing_depth": "",
            "invalid": 2, "pseudo": 2, "no_source": 2, "zero": 0,
            "nonfinite": "NaN", "false_positive": 2,
        }
        annotated = [frame for frame in distances if frame != "false_positive"] + ["miss"]
        gt = [{"frame_id": frame, "3d_list": [
            {"class": "person", "bbox": [20, 20, 80, 80], "distance": 2}
        ]} for frame in annotated]
        pred = [{
            "frame_id": frame, "class": "person", "bbox": "[0.2,0.2,0.8,0.8]",
            "distance_m": distance,
            "depth_source": {"pseudo": "OBJECT_SIZE_PRIOR", "no_source": ""}.get(frame, "ARCORE_RAW_DEPTH"),
            "source_valid": "false" if frame == "invalid" else "",
        } for frame, distance in distances.items()]
        summary, detail = self.evaluate(gt, pred, "--frame-width", "100", "--frame-height", "100")
        goal = summary["distance_goal"]["overall"]
        self.assertEqual((10, 3, 2), (goal["eligible_gt"], goal["metric_outputs"], goal["within_5pct"]))
        self.assertAlmostEqual(goal["metric_output_rate"], 3 / 10)
        self.assertAlmostEqual(goal["within_5pct_per_output"], 2 / 3)
        self.assertAlmostEqual(goal["within_5pct_per_gt"], 2 / 10)
        self.assertEqual(goal, summary["distance_goal"]["by_class"]["person"])
        self.assertEqual(1, summary["pairing"]["unmatched_gt"])
        self.assertEqual(1, summary["pairing"]["unmatched_pred"])
        self.assertEqual("True", detail["upper"]["within_5pct"])
        self.assertEqual("True", detail["lower"]["within_5pct"])
        self.assertEqual("False", detail["outside"]["within_5pct"])
        self.assertAlmostEqual(5.005, float(detail["outside"]["abs_relative_error_pct"]))
        for frame in ("missing_depth", "invalid", "pseudo", "no_source", "zero", "nonfinite", "miss", "false_positive"):
            self.assertEqual("", detail[frame]["within_5pct"], frame)

    def test_flat_labels_and_partial_locations_do_not_invent_ground_truth(self):
        gt = [{"frame_id": "pixel", "annotations": [
            {"class": "person", "bbox": [0, 0, 1, 1], "distance": 1},
        ]}, {"frame_id": "partial", "annotations": [
            {"class": "car", "bbox": [0, 0, 4, 4], "location": {"z": 2}},
        ]}]
        pred = [{"frame_id": "pixel", "class": "person", "bbox": "[0,0,1,1]",
                 "distance_m": 1.051, "depth_source": "ARCORE_FULL_DEPTH"},
                {"frame_id": "partial", "class": "car", "bbox": "[0,0,4,4]",
                 "distance_m": 2, "depth_source": "ARCORE_FULL_DEPTH"}]
        summary, detail = self.evaluate(gt, pred, "--dataset-id", "71626", "--bbox-pixel")
        self.assertEqual(2, summary["pairing"]["matched_count"])
        self.assertEqual("", detail["partial"]["gt_distance_m"])
        car = summary["distance_goal"]["by_class"]["car"]
        self.assertEqual(0, car["eligible_gt"])
        self.assertIsNone(car["metric_output_rate"])
        self.assertIsNone(car["within_5pct_per_output"])
        self.assertEqual("False", detail["pixel"]["within_5pct"])
        self.assertEqual(1, summary["overall"]["within_05_m"])

    def test_unusable_box_preserves_the_miss_and_does_not_score_the_range(self):
        gt = [{"frame_id": "broken_box", "3d_list": [
            {"class": "person", "bbox": [10, 10, 60, 60], "distance": 2}
        ]}]
        pred = [{"frame_id": "broken_box", "class": "person", "bbox": "[10,10,60]",
                 "distance_m": 2, "depth_source": "ARCORE_RAW_DEPTH"}]
        summary, _ = self.evaluate(gt, pred)
        self.assertEqual(1, summary["pairing"]["unmatched_gt"])
        self.assertEqual(1, summary["pairing"]["unmatched_pred"])
        goal = summary["distance_goal"]["overall"]
        self.assertEqual(0.0, goal["metric_output_rate"])
        self.assertEqual(0.0, goal["within_5pct_per_gt"])
        self.assertIsNone(goal["within_5pct_per_output"])


if __name__ == "__main__":
    unittest.main()
