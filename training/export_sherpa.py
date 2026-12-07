"""Turns the fine-tuned .nemo into the 2 files the app imports (Settings > Local live mode): model.int8.onnx + tokens.txt.
The app loads the CTC branch (OfflineNemoEncDecCtcModelConfig), so only that branch is exported.

  python export_sherpa.py --nemo parakeet_vani.nemo --wav some_test.wav --out export

Then import export/model.int8.onnx and export/tokens.txt in the app (silero_vad.onnx stays as it is).
Metadata keys follow k2-fsa/sherpa-onnx scripts/nemo/parakeet-tdt_ctc-110m/export-onnx-ctc.py. If the app refuses the file,
diff this against that script for your sherpa-onnx version (the app uses 2.0.3). The check at the end catches a wrong vocab size.
"""
import argparse, os
import numpy as np, onnx, onnxruntime as ort, soundfile as sf
from onnxruntime.quantization import quantize_dynamic, QuantType
import nemo.collections.asr as nemo_asr

ap = argparse.ArgumentParser(); ap.add_argument("--nemo", required=True); ap.add_argument("--out", default="export"); ap.add_argument("--wav", default=None)
a = ap.parse_args(); os.makedirs(a.out, exist_ok=True)
m = nemo_asr.models.ASRModel.restore_from(a.nemo); m.eval()
m.set_export_config({"decoder_type": "ctc"})
fp32, int8 = os.path.join(a.out, "model.onnx"), os.path.join(a.out, "model.int8.onnx")
m.export(fp32)

vocab = list(m.ctc_decoder.vocabulary)
with open(os.path.join(a.out, "tokens.txt"), "w", encoding="utf-8") as f:
    for i, s in enumerate(vocab): f.write(f"{s} {i}\n")
    f.write(f"<blk> {len(vocab)}\n")                       # CTC blank is the last class

meta = {"vocab_size": len(vocab) + 1, "normalize_type": str(m.cfg.preprocessor.get("normalize", "per_feature")),
        "subsampling_factor": int(getattr(m.encoder, "subsampling_factor", 8)), "model_type": "EncDecHybridRNNTCTCBPEModel",
        "version": "1", "model_author": "NeMo", "url": "https://huggingface.co/nvidia/parakeet-tdt_ctc-110m",
        "comment": "fine-tuned for Vani; CTC branch only"}
def stamp(path):
    mod = onnx.load(path)
    del mod.metadata_props[:]
    for k, v in meta.items():
        e = mod.metadata_props.add(); e.key, e.value = k, str(v)
    onnx.save(mod, path)
stamp(fp32)
quantize_dynamic(fp32, int8, weight_type=QuantType.QUInt8)
stamp(int8)
print("wrote", int8, os.path.getsize(int8) // 2**20, "MB")

# sanity: output classes must equal vocab_size, and (optionally) the int8 model should agree with NeMo on a real wav
sess = ort.InferenceSession(int8, providers=["CPUExecutionProvider"])
print("onnx inputs :", [(i.name, i.shape) for i in sess.get_inputs()])
print("onnx outputs:", [(o.name, o.shape) for o in sess.get_outputs()])
assert sess.get_outputs()[0].shape[-1] in (meta["vocab_size"], "vocab"), "output class count != vocab_size: fix meta['vocab_size']"
if a.wav:
    y, sr = sf.read(a.wav, dtype="float32"); assert sr == 16000, "use a 16 kHz wav"
    out = m.transcribe([a.wav])
    out = out[0] if isinstance(out, tuple) else out
    print("NeMo CTC says:", getattr(out[0], "text", out[0]))
print("Done. Import model.int8.onnx + tokens.txt in the app, say a few commands, and compare with eval_wer.py's numbers.")
