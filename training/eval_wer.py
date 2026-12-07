"""WER of the CTC branch (what the phone runs) on a manifest. Run it on the base model and the fine-tuned one and compare.

  python eval_wer.py --model nvidia/parakeet-tdt_ctc-110m --manifest data/val.jsonl
  python eval_wer.py --model parakeet_vani.nemo           --manifest data/val.jsonl
"""
import argparse, json, re
import jiwer
import nemo.collections.asr as nemo_asr

ap = argparse.ArgumentParser(); ap.add_argument("--model", required=True); ap.add_argument("--manifest", required=True)
ap.add_argument("--show", type=int, default=15)
a = ap.parse_args()
m = nemo_asr.models.ASRModel.from_pretrained(a.model) if "/" in a.model and not a.model.endswith(".nemo") else nemo_asr.models.ASRModel.restore_from(a.model)
m.eval()
if hasattr(m, "change_decoding_strategy"):
    try: m.change_decoding_strategy(decoder_type="ctc")
    except Exception as e: print("could not switch to CTC decoding:", e)
rows = [json.loads(l) for l in open(a.manifest, encoding="utf-8") if l.strip()]
out = m.transcribe([r["audio_filepath"] for r in rows], batch_size=16)
if isinstance(out, tuple): out = out[0]
norm = lambda s: re.sub(r"\s+", " ", re.sub(r"[^a-z0-9 ]", " ", s.lower())).strip()
hyp = [norm(getattr(h, "text", h)) for h in out]; ref = [norm(r["text"]) for r in rows]
print(f"WER {jiwer.wer(ref, hyp) * 100:.2f}%   ({len(rows)} utterances)")
bad = [(r, h) for r, h in zip(ref, hyp) if r != h][: a.show]
for r, h in bad: print(f"  want: {r}\n  got : {h}")
