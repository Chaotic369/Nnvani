"""Splits manifests into train/val. Splits by SPEAKER when there are several, so validation tests unseen voices.

  python split_manifest.py --in data/mine/manifest.jsonl data/synth/manifest.jsonl --val-frac 0.1 --out data
"""
import argparse, json, random, os

ap = argparse.ArgumentParser()
ap.add_argument("--in", dest="inp", nargs="+", required=True); ap.add_argument("--val-frac", type=float, default=0.1)
ap.add_argument("--out", default="data"); ap.add_argument("--seed", type=int, default=5)
a = ap.parse_args(); rng = random.Random(a.seed)
rows = [json.loads(l) for p in a.inp for l in open(p, encoding="utf-8") if l.strip()]
real = [r for r in rows if "synth" not in os.path.basename(r["audio_filepath"])]
synth = [r for r in rows if r not in real]
speakers = sorted({r.get("speaker", "") for r in real})
if len(speakers) >= 4:                       # hold out whole speakers
    val_sp = set(rng.sample(speakers, max(1, round(len(speakers) * a.val_frac))))
    val = [r for r in real if r.get("speaker") in val_sp]; train = [r for r in real if r.get("speaker") not in val_sp]
else:                                        # few speakers: hold out unseen sentences
    texts = sorted({r["text"] for r in real}); val_t = set(rng.sample(texts, max(1, int(len(texts) * a.val_frac))))
    val = [r for r in real if r["text"] in val_t]; train = [r for r in real if r["text"] not in val_t]
train += [r for r in synth if r["text"] not in {v["text"] for v in val}]
rng.shuffle(train)
for name, part in (("train", train), ("val", val)):
    with open(os.path.join(a.out, f"{name}.jsonl"), "w", encoding="utf-8") as f:
        for r in part: f.write(json.dumps({k: r[k] for k in ("audio_filepath", "duration", "text")}) + "\n")
    print(name, len(part), "utterances,", round(sum(r["duration"] for r in part) / 3600, 2), "h")
