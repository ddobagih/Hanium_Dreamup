#!/usr/bin/env python3
"""Location-only two-model proposal check; FastSAM masks supply no recognized class or distance."""
from __future__ import annotations

import argparse
import json
import os
import subprocess
import tempfile
from pathlib import Path

from evaluate_walkmate_vision_review_20261116 import ASSETS, COCO, ROOT, Interpreter, cv2, np, sha, load_photo, letterbox, tensor, iou


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--primary-report",type=Path,required=True)
    parser.add_argument("--output",type=Path,required=True)
    args=parser.parse_args()
    args.output.mkdir(parents=True,exist_ok=True)
    primary=json.loads(args.primary_report.read_text())
    by_id={row["id"]:row for row in primary["coco_cases"]}
    config_bytes=(ASSETS/"model-config/fastsam_s_768_contract.json").read_bytes()
    config=json.loads(config_bytes)
    model=ASSETS/config["asset"]
    assert sha(model.read_bytes())==config["sha256"]
    runner=Interpreter(model_path=str(model),num_threads=2)
    runner.allocate_tensors()
    inp=runner.get_input_details()
    assert len(inp)==1 and inp[0]["shape"].tolist()==[1,768,768,3] and inp[0]["dtype"]==np.float32
    outputs={tuple(detail["shape"]):detail for detail in runner.get_output_details()}
    assert set(outputs)=={(1,37,12096),(1,192,192,32)}
    assert all(detail["dtype"]==np.float32 for detail in outputs.values())
    decoder_root=ROOT/"apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/inference/unknown"
    sources=[decoder_root/"FastSamModelContract.java",decoder_root/"segmentation/FastSamDecoder.java",
        decoder_root/"segmentation/DecodeResult.java",decoder_root/"segmentation/InstanceMask.java",
        ROOT/"scripts/vision/FastSamHostReview.java"]
    source_hashes={str(path.relative_to(ROOT)):sha(path.read_bytes()) for path in sources}
    rows=[]
    with tempfile.TemporaryDirectory(prefix="walkmate-joint-",dir=os.environ.get("RUNNER_TEMP")) as temporary:
        work=Path(temporary)
        classes=work/"classes"
        classes.mkdir()
        subprocess.run(["javac","--release","17","-d",str(classes),*[str(p) for p in sources]],check=True)
        gt=json.loads((COCO/"gt.json").read_bytes())
        for image in gt["images"]:
            case_id="coco_"+str(image["image_id"])
            known=by_id[case_id]
            rgb=load_photo(COCO/image["file_name"],image["sha256"])
            pixels,gain,px,py,content=letterbox(rgb,768)
            data=tensor(pixels)
            assert sha(data.tobytes())==known["input_sha256"],"Two models need identical preprocessed pixels"
            runner.set_tensor(inp[0]["index"],data)
            runner.invoke()
            detections=runner.get_tensor(outputs[(1,37,12096)]["index"]).astype("<f4")
            prototypes=runner.get_tensor(outputs[(1,192,192,32)]["index"]).astype("<f4")
            assert np.isfinite(detections).all() and np.isfinite(prototypes).all()
            np.savez_compressed(args.output/(case_id+"__fastsam.npz"),detections=detections,prototypes=prototypes)
            det_path,proto_path,json_path=work/"detections.bin",work/"prototypes.bin",work/"masks.json"
            det_path.write_bytes(detections.tobytes())
            proto_path.write_bytes(prototypes.tobytes())
            subprocess.run(["java","-Xmx512m","-cp",str(classes),"FastSamHostReview",str(det_path),str(proto_path),
                str(image["width"]),str(image["height"]),str(json_path)],check=True)
            decoded=json.loads(json_path.read_text())
            candidates=[]
            tight=[]
            for mask in decoded["instances"]:
                box=mask["bbox_xyxy_original_pixels"]
                candidates.append([box[0]*gain+px,box[1]*gain+py,box[2]*gain+px,box[3]*gain+py])
                box=mask["tight_mask_bounds"]
                tight.append([box[0]*gain+px,box[1]*gain+py,box[2]*gain+px,box[3]*gain+py])
            evaluations=[]
            for target in known["targets"]:
                primary_iou=max((iou(p["box_xyxy_model_pixels"],target["box"]) for p in known["accepted"]),default=0.)
                proposal_iou=max((iou(box,target["box"]) for box in candidates),default=0.)
                tight_iou=max((iou(box,target["box"]) for box in tight),default=0.)
                evaluations.append(dict(annotation_id=target["annotation_id"],class_name=target["class_name"],
                    primary_class_agnostic_best_iou=primary_iou,fastsam_box_best_iou=proposal_iou,
                    fastsam_tight_mask_bounds_best_iou=tight_iou,
                    either_box_covers_at_iou_0_5=max(primary_iou,proposal_iou)>=.5))
            rows.append(dict(id=case_id,input_sha256=known["input_sha256"],photo_sha256=image["sha256"],
                detection_output_sha256=sha(detections.tobytes()),prototype_output_sha256=sha(prototypes.tobytes()),
                masks=decoded,target_evaluation=evaluations))
    targets=[value for row in rows for value in row["target_evaluation"]]
    summary=dict(photos=len(rows),annotated_targets=len(targets),
        primary_class_agnostic_covered=sum(t["primary_class_agnostic_best_iou"]>=.5 for t in targets),
        fastsam_box_covered=sum(t["fastsam_box_best_iou"]>=.5 for t in targets),
        either_box_covered=sum(t["either_box_covers_at_iou_0_5"] for t in targets),
        uncovered=sum(not t["either_box_covers_at_iou_0_5"] for t in targets),
        primary_class_correct_one_to_one_matches=primary["summary"]["coco"]["matched_targets"])
    report=dict(summary=summary,source_commit=os.environ.get("GITHUB_SHA"),fastsam_sha256=config["sha256"],
        fastsam_config_sha256=sha(config_bytes),primary_model_sha256=primary["model_sha256"],
        decoder_sources=source_hashes,rows=rows,limitations=[
            "Location proposal coverage only; FastSAM supplies no class label or safe walking authority.",
            "Best-box coverage is an optimistic per-target bound, not one-to-one detection recall.",
            "Tight mask bounds are not segmentation IoU; masks retain holes and disconnected components.",
            "Neither model supplies synchronized ground-truth distance, field safety or Android timing here."])
    (args.output/"report.json").write_text(json.dumps(report,ensure_ascii=False,indent=2)+"\n")
    print("VISION_JOINT_HEADER "+json.dumps({k:v for k,v in report.items() if k!="rows"},separators=(",",":")),flush=True)
    for row in rows:
        print("VISION_JOINT_CASE "+json.dumps(row,separators=(",",":")),flush=True)


if __name__=="__main__":
    main()
