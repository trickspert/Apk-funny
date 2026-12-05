#!/usr/bin/env python3
"""
Run an exported model.tflite exactly the way app/.../vision/Detector.kt (TfliteDetector) does, on held-out
labelled arena frames, and report precision / recall at IoU 0.5 plus per-class recall.

Mirrors the app: letterbox the ROI into a square with grey 114 (0xFF727272) using nearest-neighbour sampling,
RGB/255 input (NHWC or NCHW from the tensor shape), output [1,4+C,N] or [1,N,4+C], coordinates in pixels or
0..1 (decided from the first 64 rows like the app), score >= DET_SCORE_MIN (0.35), class-aware NMS at 0.45.

  python check_tflite.py --model export/model.tflite --labels export/labels.txt --images ds/images/val --out report.txt
"""
import argparse, collections, glob
from pathlib import Path
import numpy as np
from PIL import Image

DET_SCORE_MIN, NMS_IOU = 0.35, 0.45


def iou(a, b):
    l, t = max(a[0], b[0]), max(a[1], b[1]); r, bt = min(a[2], b[2]), min(a[3], b[3])
    inter = max(0, r - l) * max(0, bt - t)
    u = (a[2] - a[0]) * (a[3] - a[1]) + (b[2] - b[0]) * (b[3] - b[1]) - inter
    return inter / u if u > 0 else 0


class AppDetector:
    def __init__(self, model, labels):
        from ai_edge_litert.interpreter import Interpreter
        self.it = Interpreter(model_path=str(model), num_threads=4); self.it.allocate_tensors()
        self.inp = self.it.get_input_details()[0]; self.outd = self.it.get_output_details()[0]
        s = self.inp['shape']
        self.nchw = s[1] == 3 and s[2] == s[3]
        self.size = s[2] if self.nchw else s[1]
        o = self.outd['shape']; C = len(labels)
        assert o[1] == 4 + C or o[2] == 4 + C, f'output {o} vs {C} labels'
        self.transposed = o[1] != 4 + C
        self.labels = labels

    def detect(self, img: Image.Image):
        W, H = img.size; S = self.size
        scale = min(S / W, S / H); nw, nh = int(W * scale), int(H * scale)
        padX, padY = (S - nw) // 2, (S - nh) // 2
        src = np.asarray(img.convert('RGB'))
        canvas = np.full((S, S, 3), 114, np.uint8)
        xs = np.minimum((np.arange(nw) / scale).astype(int), W - 1); ys = np.minimum((np.arange(nh) / scale).astype(int), H - 1)
        canvas[padY:padY + nh, padX:padX + nw] = src[ys][:, xs]
        x = canvas.astype(np.float32) / 255.0
        x = x.transpose(2, 0, 1)[None] if self.nchw else x[None]
        self.it.set_tensor(self.inp['index'], x); self.it.invoke()
        o = self.it.get_tensor(self.outd['index'])[0]
        if self.transposed: o = o.T                      # -> [4+C, N]
        maxc = max(o[0, :64].max(), o[1, :64].max())
        cs = S if maxc <= 2 else 1.0
        scores = o[4:]; best = scores.argmax(0); bs = scores.max(0)
        keep = bs >= DET_SCORE_MIN
        dets = []
        for i in np.nonzero(keep)[0]:
            cx, cy, w, h = o[0, i] * cs, o[1, i] * cs, o[2, i] * cs, o[3, i] * cs
            box = ((cx - w / 2 - padX) / scale, (cy - h / 2 - padY) / scale, (cx + w / 2 - padX) / scale, (cy + h / 2 - padY) / scale)
            dets.append((self.labels[best[i]], box, float(bs[i])))
        out = []
        for lab in {d[0] for d in dets}:
            g = sorted([d for d in dets if d[0] == lab], key=lambda d: -d[2])
            while g:
                top = g.pop(0); out.append(top); g = [d for d in g if iou(d[1], top[1]) <= NMS_IOU]
        return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--model', required=True); ap.add_argument('--labels', required=True)
    ap.add_argument('--images', required=True); ap.add_argument('--out')
    ap.add_argument('--limit', type=int, default=0)
    a = ap.parse_args()
    labels = Path(a.labels).read_text().split()
    det = AppDetector(a.model, labels)
    files = sorted(glob.glob(str(Path(a.images) / '*.jpg')))
    if a.limit: files = files[:a.limit]
    tp = fp = fn = 0; per = collections.defaultdict(lambda: [0, 0]); conf = collections.Counter()
    import time; t0 = time.time()
    for f in files:
        img = Image.open(f); W, H = img.size
        gt = []
        lf = Path(f.replace('/images/', '/labels/')).with_suffix('.txt')
        for line in open(lf):
            c, cx, cy, w, h = line.split(); cx, cy, w, h = float(cx) * W, float(cy) * H, float(w) * W, float(h) * H
            gt.append((labels[int(c)], (cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2)))
        dets = det.detect(img); used = set()
        for lab, box in gt:
            per[lab][1] += 1
            m = max(((iou(box, d[1]), j) for j, d in enumerate(dets) if j not in used and d[0] == lab), default=(0, -1))
            if m[0] >= 0.5: used.add(m[1]); tp += 1; per[lab][0] += 1
            else:
                fn += 1
                alt = max(((iou(box, d[1]), d[0]) for d in dets), default=(0, None))
                if alt[0] >= 0.5: conf[(lab, alt[1])] += 1
        fp += len(dets) - len(used)
    dt = (time.time() - t0) / max(1, len(files))
    lines = [f'frames {len(files)}  tp {tp} fp {fp} fn {fn}  precision {tp / max(1, tp + fp):.3f}  recall {tp / max(1, tp + fn):.3f}  ({dt * 1000:.0f} ms/frame host CPU)',
             'per-class recall (hit/total):']
    lines += [f'  {k:22s} {v[0]:4d}/{v[1]:<4d} {v[0] / v[1]:.2f}' for k, v in sorted(per.items(), key=lambda kv: -kv[1][1])]
    lines += ['top confusions (truth -> predicted):'] + [f'  {k[0]} -> {k[1]}: {n}' for k, n in conf.most_common(10)]
    print('\n'.join(lines))
    if a.out: Path(a.out).write_text('\n'.join(lines) + '\n')


if __name__ == '__main__':
    main()
