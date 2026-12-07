"""Fine-tune nvidia/parakeet-tdt_ctc-110m on your manifests. The app decodes the CTC branch, so the CTC loss weight is raised.

  python finetune_parakeet.py --train data/train.jsonl --val data/val.jsonl --epochs 15 --out parakeet_vani.nemo

Tips for a small dataset (< 5 h): keep --lr 5e-5 or lower, --freeze-layers 8, and ALSO pass --general <a manifest of normal English>
so the model does not forget everything else. Watch val_wer: stop when it stops falling.
"""
import argparse
import torch
import lightning.pytorch as pl          # NeMo 2.x. On NeMo 1.x use: import pytorch_lightning as pl
from omegaconf import open_dict
import nemo.collections.asr as nemo_asr

ap = argparse.ArgumentParser()
ap.add_argument("--base", default="nvidia/parakeet-tdt_ctc-110m")
ap.add_argument("--train", required=True); ap.add_argument("--val", required=True)
ap.add_argument("--general", default=None, help="extra manifest of ordinary English to mix in (stops forgetting)")
ap.add_argument("--epochs", type=int, default=15); ap.add_argument("--batch", type=int, default=16); ap.add_argument("--accum", type=int, default=2)
ap.add_argument("--lr", type=float, default=5e-5); ap.add_argument("--freeze-layers", type=int, default=8)
ap.add_argument("--ctc-weight", type=float, default=0.7); ap.add_argument("--out", default="parakeet_vani.nemo")
a = ap.parse_args()

model = nemo_asr.models.ASRModel.from_pretrained(a.base)
train_manifests = [a.train] + ([a.general] if a.general else [])

def ds(manifest, shuffle, bs):
    return {"manifest_filepath": manifest, "sample_rate": 16000, "batch_size": bs, "shuffle": shuffle, "num_workers": 4,
            "pin_memory": True, "max_duration": 20.0, "min_duration": 0.3, "trim_silence": False}

with open_dict(model.cfg):
    model.cfg.train_ds = ds(train_manifests, True, a.batch)
    model.cfg.validation_ds = ds(a.val, False, a.batch)
    model.cfg.optim = {"name": "adamw", "lr": a.lr, "betas": [0.9, 0.98], "weight_decay": 1e-3,
                       "sched": {"name": "CosineAnnealing", "warmup_steps": 200, "min_lr": 1e-6}}
    model.cfg.spec_augment.freq_masks = 2; model.cfg.spec_augment.time_masks = 5      # keep SpecAugment on: it is the regulariser
model.setup_training_data(model.cfg.train_ds)
model.setup_validation_data(model.cfg.validation_ds)
model.setup_optimization(model.cfg.optim)
if hasattr(model, "ctc_loss_weight"): model.ctc_loss_weight = a.ctc_weight          # hybrid model: weight on the branch the phone uses

for i, layer in enumerate(model.encoder.layers):                                       # freeze the lowest layers (acoustics stay general)
    if i < a.freeze_layers:
        for p in layer.parameters(): p.requires_grad = False

trainer = pl.Trainer(devices=1, accelerator="gpu" if torch.cuda.is_available() else "cpu", max_epochs=a.epochs,
                     precision="bf16-mixed" if torch.cuda.is_available() else 32, accumulate_grad_batches=a.accum,
                     enable_checkpointing=False, logger=False, log_every_n_steps=10, gradient_clip_val=1.0)
model.set_trainer(trainer)
trainer.fit(model)
model.save_to(a.out)
print("saved", a.out)
