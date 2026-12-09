# Nnvani Autonomous Optimization Rules

## Mission
Make Vani (`com.vani.app` in `vani/`) faster and more accurate than competing Android agents across both Local and Live modes.

## Non-Negotiable Architecture Rules
1. **Execution Tiers:** Always prefer Tier 0 (Intents / Deep Links / Local Controls) -> Tier 1 (Web DOM / JS / clean accessibility actions) -> Tier 2 (Accessibility + Vision/OCR fallback).
2. **Hard Barge-In:** Any new command must immediately cancel active execution coroutines (`turnJob`/`runJob`) and flush pending queues.
3. **Strict Intent Routing:** Never fire speculative GUI tools or web searches during meta-talk (`teach`, `save skill`, `listen`, `remember`, `not in`).
4. **No Hardcoding:** Do not hardcode OEM-only launcher IDs or single-site text hacks when a generalized UI primitive (modal detector, form dropdown helper, delta timer) solves the entire class of bugs.
5. **Peak Speed:** Never fix bugs by adding large blind `delay()` calls. Use event-driven readiness and early-exit target detection.
6. **Minimal Surgical Edits:** Fix only the root causes shown in `eval/eval_digest.txt` and `eval/artifacts/`. Never delete or weaken tests in `eval/eval_suite.json`.
