"""Adds synthetic Indian-English speech from commands.txt (edge-tts, needs internet), with speed/noise variety.
This is a SUPPLEMENT: it teaches the vocabulary (app names, Indian names), not real accents. Keep it under ~50% of the mix.

  python synth_tts.py --commands commands.txt --out data/synth --count 4000
"""
import argparse, asyncio, json, os, random, subprocess, tempfile
import numpy as np, soundfile as sf, librosa

VOICES = ["en-IN-NeerjaNeural", "en-IN-PrabhatNeural", "en-IN-NeerjaExpressiveNeural"]   # list yours: edge-tts --list-voices | grep en-IN
SR = 16000

async def tts(text, voice, rate, path):
    import edge_tts
    await edge_tts.Communicate(text, voice, rate=rate).save(path)

def to_wav16k(src):
    y, _ = librosa.load(src, sr=SR, mono=True)
    return y

def augment(y, rng):
    if rng.random() < 0.7:   # background noise at 8-25 dB SNR
        snr = rng.uniform(8, 25); noise = rng.standard_normal(len(y)).astype("float32")
        p = np.mean(y ** 2) + 1e-9; noise *= np.sqrt(p / (10 ** (snr / 10)) / (np.mean(noise ** 2) + 1e-9)); y = y + noise
    gain = 10 ** (rng.uniform(-9, 3) / 20)
    return np.clip(y * gain, -1, 1).astype("float32")

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--commands", required=True); ap.add_argument("--out", required=True); ap.add_argument("--count", type=int, default=4000)
    ap.add_argument("--seed", type=int, default=3)
    a = ap.parse_args(); rng = random.Random(a.seed); nrng = np.random.default_rng(a.seed)
    os.makedirs(a.out, exist_ok=True)
    cmds = [l.strip() for l in open(a.commands, encoding="utf-8") if l.strip()]
    with open(os.path.join(a.out, "manifest.jsonl"), "w", encoding="utf-8") as man, tempfile.TemporaryDirectory() as tmp:
        for i in range(a.count):
            text = rng.choice(cmds); voice = rng.choice(VOICES); rate = f"{rng.choice([-15, -8, 0, 8, 15]):+d}%"
            mp3 = os.path.join(tmp, "x.mp3")
            try: asyncio.run(tts(text, voice, rate, mp3))
            except Exception as e: print("skip:", e); continue
            y = augment(to_wav16k(mp3), nrng)
            path = os.path.abspath(os.path.join(a.out, f"synth_{i:05d}.wav")); sf.write(path, y, SR)
            man.write(json.dumps({"audio_filepath": path, "duration": round(len(y) / SR, 3), "text": text, "speaker": voice}) + "\n")
            if i % 200 == 0: print(i, text)

if __name__ == "__main__":
    main()
