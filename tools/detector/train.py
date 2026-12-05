#!/usr/bin/env python3
"""
Fine-tune YOLOv8n on the dataset from build_dataset.py and export a TFLite model the app can import.

  python train.py --data /path/ds/data.yaml --epochs 30 --imgsz 416 --weights yolov8n.pt --out /path/run
  python train.py --export-only /path/run/weights/best.pt --imgsz 416 --out /path/run

Export: float32 TFLite, input [1,416,416,3] RGB 0..1, output [1, 4+C, N] (cx,cy,w,h in input pixels or 0..1, then
class scores), which is exactly what app/.../vision/Detector.kt (TfliteDetector) reads. NMS is done in the app.
The app letterboxes the arena ROI with grey 114, the same padding Ultralytics trains with.
"""
import argparse, shutil
from pathlib import Path


def export(pt: Path, imgsz: int, out: Path, labels: Path | None):
    from ultralytics import YOLO
    m = YOLO(str(pt))
    f = Path(m.export(format='tflite', imgsz=imgsz, half=False, int8=False, nms=False))
    out.mkdir(parents=True, exist_ok=True)
    shutil.copy(f, out / 'model.tflite')
    names = [m.names[i] for i in range(len(m.names))]
    (out / 'labels.txt').write_text('\n'.join(names) + '\n')
    if labels and labels.exists():
        assert labels.read_text().split() == names, 'labels.txt from the dataset does not match the model class order'
    print('exported', out / 'model.tflite', len(names), 'classes')


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--data', type=Path)
    ap.add_argument('--weights', default='yolov8n.pt')
    ap.add_argument('--epochs', type=int, default=30)
    ap.add_argument('--imgsz', type=int, default=416)
    ap.add_argument('--batch', type=int, default=32)
    ap.add_argument('--fraction', type=float, default=1.0)
    ap.add_argument('--out', type=Path, required=True)
    ap.add_argument('--export-only', type=Path)
    a = ap.parse_args()
    if a.export_only:
        export(a.export_only, a.imgsz, a.out, None); return
    from ultralytics import YOLO
    m = YOLO(a.weights)
    m.train(data=str(a.data), epochs=a.epochs, imgsz=a.imgsz, batch=a.batch, device='cpu', workers=4,
            project=str(a.out.parent), name=a.out.name, exist_ok=True, fraction=a.fraction,
            # Arena frames: no vertical flips (front/back matters), mild colour jitter, no mosaic in the last epochs.
            flipud=0.0, fliplr=0.5, hsv_h=0.01, hsv_s=0.4, hsv_v=0.3, mosaic=1.0, close_mosaic=5,
            degrees=0.0, scale=0.3, translate=0.1, patience=50, plots=False, cache=False, amp=False)
    best = a.out / 'weights' / 'best.pt'
    export(best, a.imgsz, a.out / 'export', a.data.parent / 'labels.txt')


if __name__ == '__main__':
    main()
