"""Writes commands.txt: thousands of Vani-style commands built from YOUR apps, contacts and phrasing.

  python gen_commands.py --apps apps.txt --contacts contacts.txt --n 3000 --out commands.txt

apps.txt / contacts.txt: one name per line, spelled normally ("WhatsApp", "Priyanka"). Add Hinglish names you really say.
Text is lowercase with no punctuation, which is how the app's matcher sees it.
"""
import argparse, random

VERBS_OPEN = ["open", "launch", "start", "switch to", "go to"]
FILL = ["", "", "", "hey vani ", "ok vani ", "vani ", "please ", "can you ", "could you please "]
CTRL = ["turn on flashlight", "turn off flashlight", "turn on wifi", "turn off wifi", "turn on bluetooth", "turn off bluetooth",
        "volume up", "volume down", "set volume to fifty", "take a screenshot", "go back", "go home", "scroll down", "scroll up",
        "set a timer for five minutes", "set a timer for ten minutes", "set an alarm for seven thirty am", "mute", "pause music", "play music",
        "next song", "open settings", "turn on do not disturb", "increase brightness", "lock the screen", "stop"]
MSG = ["I will be late", "call me when you are free", "are you coming today", "reached home", "ok thanks", "see you tomorrow", "happy birthday",
       "send me the location", "what time is the meeting", "where are you", "good morning", "let us have dinner tonight"]
WHEN = ["in ten minutes", "in an hour", "tomorrow at nine am", "today at five pm", "tonight at eight pm", "on friday at six pm"]
REMIND = ["take medicine", "call mom", "pay the electricity bill", "buy milk", "submit the report", "water the plants"]

def lines(path):
    return [l.strip() for l in open(path, encoding="utf-8") if l.strip()]

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--apps", required=True); ap.add_argument("--contacts", required=True)
    ap.add_argument("--n", type=int, default=3000); ap.add_argument("--out", default="commands.txt"); ap.add_argument("--seed", type=int, default=7)
    a = ap.parse_args(); random.seed(a.seed)
    apps, people = lines(a.apps), lines(a.contacts)
    makers = [
        lambda: f"{random.choice(VERBS_OPEN)} {random.choice(apps)}",
        lambda: f"call {random.choice(people)}",
        lambda: f"message {random.choice(people)} {random.choice(MSG)}",
        lambda: f"send a message to {random.choice(people)} {random.choice(MSG)}",
        lambda: f"remind me to {random.choice(REMIND)} {random.choice(WHEN)}",
        lambda: random.choice(CTRL),
        lambda: f"open {random.choice(apps)} and search for {random.choice(['biryani near me', 'cricket score', 'sunrise tomorrow', 'new songs', 'weather today'])}",
        lambda: f"{random.choice(['play', 'search'])} {random.choice(['arijit singh songs', 'kishore kumar hits', 'ipl highlights', 'bollywood news', 'lofi beats'])} on {random.choice(apps)}",
    ]
    out = set()
    while len(out) < a.n:
        out.add((random.choice(FILL) + random.choice(makers)()).lower())
    open(a.out, "w", encoding="utf-8").write("\n".join(sorted(out)) + "\n")
    print(f"wrote {len(out)} commands to {a.out}")

if __name__ == "__main__":
    main()
