"""Record YOURSELF (and friends/family with other accents) reading commands. Real voices beat synthetic ones by a wide margin.

  python record_prompts.py --commands commands.txt --out data/mine --speaker me --count 300

Shows one command at a time. Enter = record, then Enter = stop. 'r' re-record, 's' skip, 'q' quit. Resumable.
Writes data/mine/*.wav (16 kHz mono) and data/mine/manifest.jsonl.
"""
import argparse, json, os, random, queue
import numpy as np, sounddevice as sd, soundfile as sf

SR = 16000

def record():
    q = queue.Queue()
    with sd.InputStream(samplerate=SR, channels=1, dtype="float32", callback=lambda d, f, t, s: q.put(d.copy())):
        input("   recording... press Enter to stop ")
    chunks = []
    while not q.empty(): chunks.append(q.get())
    return np.concatenate(chunks)[:, 0] if chunks else np.zeros(0, dtype="float32")

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--commands", required=True); ap.add_argument("--out", required=True); ap.add_argument("--speaker", default="me")
    ap.add_argument("--count", type=int, default=300); ap.add_argument("--seed", type=int, default=1)
    a = ap.parse_args(); os.makedirs(a.out, exist_ok=True)
    man = os.path.join(a.out, "manifest.jsonl")
    done = {json.loads(l)["text"] for l in open(man, encoding="utf-8")} if os.path.exists(man) else set()
    cmds = [l.strip() for l in open(a.commands, encoding="utf-8") if l.strip() and l.strip() not in done]
    random.Random(a.seed).shuffle(cmds)
    n = len(done)
    for text in cmds[: max(0, a.count - n)]:
        while True:
            print(f"\n[{n + 1}/{a.count}]  SAY:  {text}")
            cmd = input("   Enter = record, s = skip, q = quit > ").strip().lower()
            if cmd == "q": return
            if cmd == "s": break
            wav = record()
            if len(wav) < SR * 0.4: print("   too short, again"); continue
            if input(f"   {len(wav) / SR:.1f}s  keep? (Enter = yes, r = redo) ").strip().lower() == "r": continue
            path = os.path.join(a.out, f"{a.speaker}_{n:05d}.wav"); sf.write(path, wav, SR)
            with open(man, "a", encoding="utf-8") as f:
                f.write(json.dumps({"audio_filepath": os.path.abspath(path), "duration": round(len(wav) / SR, 3), "text": text, "speaker": a.speaker}) + "\n")
            n += 1; break

if __name__ == "__main__":
    main()
