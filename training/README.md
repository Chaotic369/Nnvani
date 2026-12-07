# Fine-tuning Parakeet for Vani (Indian accents)

The app runs `nvidia/parakeet-tdt_ctc-110m` through sherpa-onnx, **CTC branch only**. This folder fine-tunes it and exports the same
two files the app already imports (Settings > Local live mode). It needs a GPU machine (Colab/Kaggle/any 12 GB+ card); it cannot run on the phone.

## 1. Data (the part that matters most)
| Source | What it gives | Notes |
|---|---|---|
| `record_prompts.py` (you, family, friends) | real accents, your mic, your commands | **Aim for 300+ utterances per speaker, 5+ speakers** (Tamil, Bengali, Punjabi, Hindi, Malayalam... whoever really uses it) |
| `synth_tts.py` | your app/contact vocabulary in en-IN voices | supplement only (<50% of the mix); it does not make accents real |
| An open Indian-English corpus | accent variety | check each licence; keep one set untouched for testing |

```
python gen_commands.py --apps apps.txt --contacts contacts.txt --n 3000 --out commands.txt
python record_prompts.py --commands commands.txt --out data/mine --speaker me --count 300
python synth_tts.py --commands commands.txt --out data/synth --count 4000
python split_manifest.py --in data/mine/manifest.jsonl data/synth/manifest.jsonl --out data
```

## 2. Baseline, train, compare
```
python eval_wer.py --model nvidia/parakeet-tdt_ctc-110m --manifest data/val.jsonl     # write this number down
python finetune_parakeet.py --train data/train.jsonl --val data/val.jsonl --epochs 15
python eval_wer.py --model parakeet_vani.nemo --manifest data/val.jsonl
```
Only ship it if WER on **unseen speakers** drops. If real WER got worse while training WER fell, you overfit: fewer epochs, lower `--lr`,
more `--freeze-layers`, add `--general` (a manifest of normal English).

## 3. Export and install
```
python export_sherpa.py --nemo parakeet_vani.nemo --wav some_16k_test.wav --out export
```
Copy `export/model.int8.onnx` and `export/tokens.txt` to the phone and import them in Settings > Local live mode.
The in-app phonetic layer (`Phonetics.kt`) still runs after the model, so the two improvements add up.
