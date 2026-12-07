# Vani – progress

Legend: [x] written, [ ] not done. **Nothing here has been compiled or run** (the authoring environment could not reach Google's Maven repo). First step on your machine: `./gradlew assemblePersonalDebug` and fix any compile errors.

- [x] Project skeleton, Gradle wrapper 8.11.1, version catalog, flavors `play` / `personal`, CI workflow
- [x] Data: models, Room (apps, actions, aliases, runs), DataStore settings, Keystore AES-GCM for keys, JSON export/import v1
- [x] Executor: UiNode/ScreenDriver abstraction, node finder (id → text → desc → position), StepExecutor (timeout, retries, verification, cancel)
- [x] AccessibilityService: real driver, gestures, volume-key triggers
- [x] Recorder (events → steps, password fields skipped), floating bubble, review/edit/reorder/variable UI
- [x] Speech with own silence timer, controller (local intents → Gemini plan → approval → run), status pill + Stop
- [x] Wake word service (Porcupine), QS tile, assistant (VoiceInteractionService), floating button
- [x] Gemini client: ListModels, Save & test, plan JSON, function-calling chat, plan validator
- [x] UI: Home (rings, wave grid), Actions, Chat, Settings (collapsible, model dropdown, permissions checklist)
- [x] Unit tests: input substitution, intent matching, plan validation, safety, executor with fake tree
- [ ] Compile + fix errors (needs your machine / CI)
- [ ] Real-device test checklist run (see README)
- [ ] App icon is a placeholder vector; no adaptive icon
- [ ] Permissions not implemented (no feature uses them): SMS, call log, media, camera, location, nearby, calendar, notification access, DND, system settings, usage access, exact alarms
- [ ] Swipe and Back are not captured by the recorder (Android doesn't deliver them as events); add them by hand in the editor

## Round 2 (after first device run)
- [x] Fixed crash on every command: unescaped `{`/`}` in regexes (Android's ICU regex rejects them)
- [x] Controller now catches unexpected errors and shows them instead of crashing
- [x] Fixed invisible text (no Surface => black default content colour) and white chips/"Granted" pills (alpha bug)
- [x] Added RecognitionService `<queries>` (speech availability on Android 11+)
- [x] Bundled original HTML demo (assets + design/) with an in-app preview (Settings > UI demo)

## Round 3
- [x] UI moved to HTML in a WebView + native JSON bridge (WebBridge.kt); custom UI file override; browser preview mode
- [ ] Compose screens (ui/*.kt) now unused; can be deleted once the HTML UI is confirmed on device

## Fix port (automation fallbacks)
Ported from `Vani_Whole_Android_Project` (package `com.example.voiceassistant`) into `com.vani.app.executor`:
- `Automation.kt`: `IntentBypass` (open URL / web search by Intent), `ClipboardPaste`, `ScreenOcr` (screenshot + ML Kit text recognition).
- `SET_TEXT` now focuses and taps the field first, then falls back to clipboard paste if `ACTION_SET_TEXT` is refused.
- New step types `SUBMIT` (Enter/Search: IME action, then Search/Go button, then tap near the keyboard action key), `OPEN_URL`, `WEB_SEARCH`. Wired into the executor, plan validator, Gemini prompts and both step editors.
- `TAP`/`LONG_PRESS` fall back to OCR on a screenshot when no accessibility node matches (Android 11+, needs `canTakeScreenshot`).
- `assets/GeminiLiveToolsSchema.json` copied for reference; the main project has no Live session yet, so it is not wired in.
- Not compiled or run here (no Gradle/Maven access).

## Round 4 – Live mode upgrade (not compiled here either: run `./gradlew assemblePersonalDebug` first)
- [x] Scroll: amount, fast fling, jump to top/bottom, scroll-until-text, drags stay inside the list (no pull-to-refresh), horizontal too
- [x] Pinch / zoom (two-finger gesture, optional target), drag tool
- [x] Typing: field picked by target, else focused input, else first visible; replace/append; clear; clipboard fallback kept
- [x] Text selection: select all / range / start / end / clear, copy / cut / paste, long-press + toolbar fallback for plain text
- [x] Screen understanding: `ScreenReader` gives a numbered list (role, label, id, normalised position, focus/checked/scroll flags, keyboard + lock state), `tap_node(#)`, `look_screen` sends a real screenshot to Gemini, OCR text is added automatically on canvas/video screens
- [x] Live mode talks to the whole engine: new step types PINCH, SELECT_TEXT, GLOBAL, SYSTEM (also usable in saved actions, the editor and Gemini plans)
- [x] Phone control: lock screen (= screen off), wake screen, notifications, quick settings, power menu, screenshot; brightness, volume, mute, media keys, flashlight, DND, rotation, screen timeout, timer, alarm; Wi-Fi / Bluetooth / airplane / NFC / location via the Settings switch; open any settings page; raw `setting_put/get`
- [x] Live keeps running with the screen off (foreground mic service + partial wake lock)
- [x] Skills: `task_start` -> steps are recorded as the model works -> `save_skill` stores them as a normal Action (targets resolved from the real element: id only if unique, text only if stable, plus position) -> next time `run_skill` replays locally in one go. Catalog is injected in the Live system prompt. Failed replay returns control to the model; saving again under the same name repairs the skill. Learned skills also work from the normal voice path (IntentMatcher) and the Actions tab.
- [ ] Real-device test of: pinch on Maps, scroll-until in Settings, select range in Notes, Wi-Fi toggle on the Moto G32, screen-off Live session, save + replay of a WhatsApp message skill
- Limits you cannot get around with accessibility: a PIN/pattern lock must be unlocked by you; banking / DRM / FLAG_SECURE windows return blank screenshots; password fields are never read or typed; Android 10+ blocks apps from toggling Wi-Fi/Bluetooth directly (hence the Settings-switch route); `WRITE_SECURE_SETTINGS` needs a one-time `adb shell pm grant com.vani.app android.permission.WRITE_SECURE_SETTINGS`.

## Round 5 – Live memory, voice save, free wake word, orb overlay (NOT compiled here: run `./gradlew assemblePersonalDebug` first)
- [x] Live tasks are remembered on disk: `TaskJournal` (`live_tasks.json`) is written after every step that worked, including where it tapped (view id / text / description / position), what it typed and who it was for. It survives the session ending, a crash and a new session. `SkillTrace` now needs a Context (`SkillTrace(app)`).
- [x] New sessions start with "Recent tasks" in the system prompt (what you did, which app, for whom, saved or not), so Live no longer starts from nothing.
- [x] Voice save: `save_skill` with an empty name saves a draft immediately, Vani asks "What should I call this action?", and `rename_skill` gives it the name you say. `save_skill` also works for the newest unsaved task of an earlier session.
- [x] `repeat_task` replays a remembered task that was never saved (asks you first when it is risky, e.g. send/delete).
- [x] `task_start(goal, contact)` records who the task is for. If the model forgets task_start, your last spoken sentence becomes the goal.
- [x] Free wake word: `OpenWakeWordService` (openWakeWord, TFLite, no key). Engine switch + threshold in Settings > Wake word. Needs 3 .tflite files in `app/src/main/assets/oww/` (see README.txt there). Notification shows the live score for testing. Porcupine stays as the other engine.
- [x] Live overlay is now the Vani orb (`OrbView`, same geometry as the HTML #orb): fades in large, holds, shrinks and glides to the corner; live caption (You / Vani) beside it; reacts to mic and voice level; drag to move, tap to hide/show the caption.
- [ ] Not tested on a device. openWakeWord tensor shapes are read from the models at start; if a model differs from the reference, the notice says why.
- [ ] UI for browsing remembered tasks is not built yet (they are used by Live and visible only through Vani's answers).

## Round 6 – Live is the only engine (NOT compiled here: run `./gradlew assemblePersonalDebug` first)
- [x] Every trigger now starts Live (and ends it if it is already running): wake word (both engines), Volume Down x2, Volume Up+Down, floating button, Home mic, assistant gesture, tile. Entry point: `LiveSession.trigger(source)`.
- [x] The old non-Live path is unwired from the UI: Home typed box and the Chat tab no longer call the Gemini planner / proposal chat; they call `LiveSession.sendText`. (`Controller.handle`, `GeminiClient` plan/chat and the Compose screens are now dead code; delete them once the build passes. Tasker `RUN_ACTION` still runs a saved action directly.)
- [x] Chat tab = Live transcript: you / Vani (streams while Vani speaks) / action lines, kept across sessions. Typing starts a text-only Live session (mic off); the mic button turns the microphone on or off during a session. Chips: Search the web, Teach a task, Save as action, Earlier tasks.
- [x] Web search opens the default browser (`web_search` tool / WEB_SEARCH step); no Google API or grounding is used. Live then reads the results with `read_screen`.
- [x] Screen off / locked: Live no longer presses Home at start, tells the model the screen state, and `launch_app` / `open_url` / `web_search` fail with a clear message instead of trying. Voice, timers/alarms, flashlight, volume and calls still work.
- [ ] Device tests needed: (1) Live started by the wake word with the screen off (Android 14 may refuse a new microphone foreground service from the background; the code ignores that refusal and relies on the wake-word service keeping the mic allowed); (2) volume-key trigger with the screen off (depends on the phone); (3) `googleSearch` together with function declarations on the chosen Live model; (4) text input (`realtimeInput.text`) on the chosen Live model.
- Limits: Vani cannot enter a PIN, pattern or fingerprint, so apps cannot be driven while the phone is locked.

## Round 7 – Local live mode (NOT compiled here: run `./gradlew assemblePersonalDebug` first)
- [x] Settings > Local live mode: engine switch (Gemini Live cloud / Local), Start/Stop button, model file status + multi-file import, "Speak replies aloud", "Offline only".
- [x] `LocalLive.kt`: sherpa-onnx streaming zipformer (en-20M int8) as the ears, Android TextToSpeech as the mouth, Gemini *text* function-calling as the brain (same phone tools as Gemini Live, via `LiveSession.exec`). Endpoint = the "Silence before action" slider. Half duplex (mic pauses while Vani speaks). Saying "stop" cancels the running task.
- [x] Offline brain: if Gemini is off, has no key, or fails, the utterance goes through `IntentMatcher` (saved actions, open app, call contact).
- [x] `LocalModel.kt`: files kept in files/sherpa/ (encoder/decoder/joiner/tokens); import from the picker or bundle in assets/sherpa/.
- [x] Build: `fetchSherpa` Gradle task downloads sherpa-onnx-2.0.3.aar (~50 MB) into app/libs/ on first build (needs internet; gitignored). ABIs limited to arm64-v8a + armeabi-v7a.
- [x] `LiveSession` gets a `localMode` branch; every trigger (wake word, volume keys, tile, floating button, mic tap, typed chat) follows the selected engine.
- [ ] Device tests: model loads on the Moto G32; endpointing feels right; TTS does not re-trigger the mic; screen-off sessions; `look_screen` image turn on your chat model.
- Limits: English only (model); no barge-in while Vani is speaking; the brain still needs internet unless "Offline only" is on.

## Round 8 – Live controls: multi-step tasks, sending without asking twice, settings (NOT compiled for Android here: run `./gradlew assemblePersonalDebug` first)
- [x] New Live tools: `send_media` (a fresh screenshot, or the newest photo/video, to a WhatsApp contact), `whatsapp_message` (text to a contact), `search_screen` (screenshot, OCR, the most useful words, searched on Google in Chrome; a given query is used as is), `drag_node` (long-press element #from, drop on #to), and `drag` with `holdMs` for drag and drop.
- [x] Web searches open Google in Chrome (was DuckDuckGo in the default browser). Setting: Settings > Sending and speed > "Web searches open in".
- [x] Settings > Sending and speed: "Ask before sending messages" (off = a clear request goes straight through; on = Vani asks once, and the send tools require `confirmed=true`), "Read the screen before each reply" (local mode; off = faster), and the search browser.
- [x] A clear send (WhatsApp text, photo, email) no longer opens an approval card unless "Ask before sending" is on. Risky-word checks still apply to everything else.
- [x] System prompt: compound-task playbooks (screenshot then send, screenshot then search, WhatsApp group with named members, admins and a first message). Explicit requests run without repeat confirmation.
- [x] Live status bar in the Chat tab: shows what Vani is doing now and loading steps such as "Loading local model…" (`LiveStatus` flow, `liveStatus` event).
- [x] `ScreenQuery` (search words from OCR text) with unit tests. Passed under Kotlin 2.0.21 + JUnit 4.13.2 outside Android.
- [ ] Not verified on a device: the continued-stroke drag (`dragHold`: hold stroke + continued move, dispatched together), the WhatsApp share intent (`jid` extra + clipData), the WhatsApp Send button id (`com.whatsapp:id/send`, with contentDesc "Send" as fallback), and the group-creation flow, which is model-driven from the playbook and depends on WhatsApp's labels.
- Limits: Gemini Live still waits on the cloud for each step. In local mode, phone commands already skip Gemini in the default setup. "Gemini transcribes only" keeps its extra round trip on purpose (accuracy). Group creation is several turns, not one fixed macro.
- [x] Voice: "don't ask again" calls `set_ask_before_send` (off) at once, which updates the setting and the send policy for the rest of the session. Sends then go straight through.
- [x] Re-audit fixes: drag-and-drop now dispatches the hold and the continued move as two gestures (the Android contract); contact lookup for sends only trusts saved numbers that start with "+" (wa.me needs a country code); gallery read permissions are declared so "send my last photo" can be allowed in App info.


## Round 9 – speed + control reliability (NOT compiled here: run `./gradlew assemblePersonalDebug testPersonalDebugUnitTest` first)
Found from the round-8 device log (tap that "worked" but did nothing, music that would not stop, `mute:on`, slow every command).
- [x] **Speed.** No screen read/attachment after pure controls (`system_action`, `call`, save/rename, `end_session`...), so flashlight / volume / media / alarm answer in one model round trip. One screen read (not 2-5) after taps, typing, scrolling, launch. Executor polls every 100 ms (was 250) and settles after 250 ms (was 500). `task_start` is hidden from the model (it cost a whole extra round trip per command; tasks are recorded automatically and a new spoken sentence starts a new task). `deviceInfo()` no longer fetches every window root. Session history is written off the UI thread (it rewrote the whole history file on the main thread after every action).
- [x] **Faster turn-taking.** Live setup now sends `realtimeInputConfig.automaticActivityDetection` (high end-of-speech sensitivity, 350 ms silence). If the server refuses the setup, Live reconnects once without it (note in the transcript) so it can never lock you out.
- [x] **Taps.** `tap_node` / `tap_element` now do a real finger tap at the element centre first and only fall back to `ACTION_CLICK`; position lookup ignores invisible nodes and prefers clickable ones; screen-change detection now also sees content-description and checked changes (play/pause icons, switches). A tap with no visible change is reported as "NOT confirmed" so the model stops claiming success.
- [x] **Media.** `media pause|stop` sends PAUSE, then PLAY_PAUSE, then STOP, then an audio-focus grab, checking `isMusicActive` after each, and reports the truth. `play` verifies too. "pause / stop the music / gana band karo" map to it locally.
- [x] **Volume / mute.** `volume=mute:on`, `volume=mute`, `volume=unmute` are accepted; results report the real level / mute state.
- [x] **Open app.** "music", "gallery", "browser", "email", "maps", "calendar", "calculator", "contacts", "messages" open the phone's default app of that kind (was: first label containing the word, e.g. a music *widget*). Other names rank exact > starts-with > shortest, widgets last.
- [x] **Send photo.** If the gallery permission is missing, Vani's app-info page opens and the model is told exactly what to ask (previously: a vague "cannot read it").
- [ ] Still open: "clear all notifications" goes through the shade's button (now a real tap; if a phone still ignores it, a NotificationListenerService is the reliable way). Hindi speech only works in Gemini Live (the local engine is English-only).
- [x] Round 9b: `system_action clear_notifications` through a NotificationListenerService (`NotificationCleaner`, needs Notification access once: Settings > Notification access > Vani). "clear all notifications" is also handled locally. Replaces tapping the shade's Clear all button.
- [x] Round 9c: anything that did not visibly change the screen (tap, home/back/recents/notifications, drag) is returned as ok=false 'NOT confirmed'; prompt rule 'DONE MEANS VERIFIED'.

## Round 10 – speed: act while the user is still speaking (NOT compiled here as a whole: run `./gradlew assemblePersonalDebug testPersonalDebugUnitTest`; `LocalControls.kt` alone was compiled and its checks passed on a JVM)
- [x] **Early firing, local mode.** A phone control that is fully recognised and has stopped changing runs without waiting for the end-of-speech pause (about 0.2 s of unchanged text for plain commands such as "home" / "flashlight on"; 0.5 s when it ends in a number or is a one-word command that people often continue: "volume to 5", "play"). Calls, alarms without am/pm, taps, searches and calculator never fire early.
- [x] **Early firing, Gemini mode.** The same matcher runs on Gemini's live transcript (150 ms after it stops growing). The model's own answer to that sentence is dropped (voice, transcript, repeated tool calls get "already done"), so a toggle cannot flip twice. A short beep replaces the spoken confirmation. "Be quiet / stop talking / cancel" cuts Vani's voice at once.
- [x] **Local controls before Gemini transcription.** With "Gemini transcribe" on, a sentence that matches a phone control is run from the on-device text; Gemini transcribes everything else.
- [x] **Less work per command.** Apps, actions and contact shortcuts, and the matcher built from them, are cached in memory (`Repo.matcher()`, refreshed after any save). All ~40 control patterns and the matcher patterns are compiled once. The run log is written after the action, off the critical path. Settings-page toggles poll every 100 ms and settle 350 ms (was 200 / 700).
- [x] **Number words.** "volume to fifty", "alarm seven thirty pm", "set a five minute timer" work with the on-device recogniser.
- [x] **New controls (no AI):** rotate landscape/portrait, screen timeout / never sleep, wake screen, text size bigger/smaller, play-pause, open camera/clock/calculator/..., all settings, stop timer, cancel alarm, swipe left/right/up/down, refresh, go to top, zoom in/out, press enter/search, tap / long press "<text>", which app is open, Wi-Fi / Bluetooth state, storage left, charging, calculator ("12 times 8"), search on Google/YouTube/Maps, navigate to, open "<site> dot com", "switch to <app>". New system keys: `say`, `dismiss_timer`, `dismiss_alarm`, `wifi_state`, `bluetooth_state`, `storage`, `current_app`, `font_scale up|down`. Manifest: ACCESS_NETWORK_STATE, ACCESS_WIFI_STATE.
- [ ] **Not done (needs new executor code or a permission):** seek 10 s, mic mute, speaker routing, read notifications, "what's on my screen", close/kill app, redial, reminders/calendar, undo/redo/delete word, timed DND ("for 1 hour"), "silent till 8", night light, QR/cast. Wi-Fi / Bluetooth / airplane still go through the Settings page (about 0.5 s); instant switching needs Shizuku or device owner. Dark mode and DND are already direct (dark mode needs the one-time `WRITE_SECURE_SETTINGS` grant). Not measured on a device.
- No server component in this project (no server.js / public/index.html); everything above is the Android app.

- [x] **Always listening (barge-in).** Local mode no longer pauses the microphone while Vani speaks: the recogniser keeps running with echo cancellation, and over Vani's voice it only acts on a phone control or "stop" in the last 1-4 words that are not Vani's own words; it cuts the speech first, then runs the command. Gemini mode keeps streaming the microphone while Vani talks when the phone has echo cancellation (otherwise it still pauses, so Vani does not hear itself). Not tested on a device: echo handling depends on the phone's speaker and AEC.

## Round 11 – truthful sending: proof or failure, never a guess (Android build NOT run here; the pure logic WAS compiled and tested on a JVM)
Root cause found in the device log (WhatsApp/Telegram "hi" that was never sent, Telegram typed into a random group):
- `whatsapp_message`, `send_media` and `telegram_message` ignored what the screen showed after tapping Send and returned a hard-coded "Sent ..." string, so `ok` was always true.
- `telegram_message` typed with no target (first visible text field) and never checked which chat was open.
- The model also treated earlier "sent" lines / repeated requests as proof ("I have already sent that").
Changes:
- [x] New `executor/ChatVerifier.kt` (`ChatVerifier`, `ChatSender`): proves the right chat is open (title shows the name as a whole word, or the number), types the text and READS IT BACK from the box, taps Send, and reports SENT only when the box emptied AND a new bubble with the text appeared (counts bubbles, so sending the same text twice is handled). Outcomes: SENT / NOT_SENT (safe to retry) / UNKNOWN (box changed, bubble not seen: must never be resent).
- [x] The three tools now return `VERIFIED:`, `FAILED:` or `UNCONFIRMED:`; FAILED/UNCONFIRMED are `ok=false`. Wrong chat / group => FAILED before anything is typed.
- [x] Prompt: RESULTS ARE THE ONLY TRUTH, HISTORY IS NOT PROOF, RIGHT PLACE FIRST. `telegram_message` now also wakes the screen first.
- [x] `ChatVerifierTest` (16 tests incl. dead tap, silent clear, slow bubble, same text twice, wrong chat, unsaved contact by number). A mutation check (verifier that claims SENT after the tap) fails 4 of them. Run together with `ExecutorTest`: 29/29 passed on a JVM with stubbed JUnit/serialization.
- [ ] Not verified on a device: header detection (top 22% of the screen), the composer being the lowest editable field, and the Send button (`:id/send` or description "Send") on your WhatsApp/Telegram versions. If a chat app differs, it fails closed (FAILED/UNCONFIRMED), it does not claim success.
- [ ] Still open (next rounds): same proof layer for `tap_node` / `type_text` (type into the wrong field), recorder + task-action replay review, OCR speed/quality, in-app WebView browser tool that reads the real DOM.

### Round 11b – the same proof rule for every tool, not just chats
Found while reading `exec()`: `tap_node` kept only the remembered x/y of "#7" (so after any screen change it tapped whatever was there), `tap_element "Raja"` took the first partial text match, `type_text` with no field typed into the first visible field, the executor's self-healing fallback tapped the first substring match after a refusal, and failure notes sat at the END of the result text.
- [x] New `executor/Guards.kt`: `IndexGuard` (element #n is re-checked against the live screen: same -> tap, moved -> tap its new place, gone/look-alikes -> FAILED, nothing tapped), `AmbiguityGuard` (several different partial matches -> AMBIGUOUS, nothing tapped), `FieldPicker` (typing without a named field: focused field, else exactly one visible field, else AMBIGUOUS), `Honesty` (every result starts VERIFIED / UNCONFIRMED / FAILED; only a clean one is ok=true).
- [x] `StepExecutor(strict = true)` is used by Live `exec()` only; saved skills / the editor keep their old behaviour. Strict mode also disables the substring self-healing fallback (a test caught it overriding the ambiguity refusal).
- [x] Results now name what was hit: `Tap on "Send" via text`, `Text set (5 chars) in field "Message", read back from the field` (typed content is never echoed).
- [x] `GuardsTest` (12 tests). All suites together on a JVM with stubbed JUnit/serialization: 41/41 (ExecutorTest 13, ChatVerifierTest 16, GuardsTest 12).
- [ ] Not done: an optional `expect` argument ("this text should appear after the tap"), the recorder / saved-action replay review, OCR, the WebView DOM tool. Android build still not run.

## Round 11c – recording and learning taps: the right element, and proof the step did its job (NOT compiled or run here: there was no Kotlin compiler; run `./gradlew testPersonalDebugUnitTest assemblePersonalDebug` first)
Found by reading the recorder, `learned()` and `NodeFinder`: a tap on a list row was remembered as the row's view id (every row shares it), so replay tapped whichever row matched first; identical labels (two chats with one name, three "Reply" buttons) were resolved by "clickable, smallest area"; "was this id unique?" was checked on the screen AFTER the tap; wrong turns (tap, then Back) were saved into the skill; and nothing checked that a replayed step did what it did when it was learned.
- [x] `Target.nth` (place number among identical labels, top to bottom then left to right) and `Step.expect` (a short stable text that appeared after the step). Old saved actions load unchanged. HTML step list shows `place=n`.
- [x] `executor/Occurrence.kt` (pure, no Android): `Occurrence` (places, place number, row/card label = first stable text inside it), `Expect` (texts before, pick the new one, check it is visible), `Learn.facts` (what is noticed right BEFORE a tap).
- [x] `NodeFinder`: with several identical labels on screen it takes the place number, else the one nearest to where it was learned; never an arbitrary one. Unique labels behave as before.
- [x] Live learning: the target is the element's label (for a row, the text inside it), the place number, and a view id only if it belonged to exactly one element, checked BEFORE the tap. The step also stores `expect`.
- [x] Replay: after a step with `expect`, waits up to 2.5 s for it; if it never shows, the skill stops there (control returns to the model) instead of carrying on blind.
- [x] Recorder: taps and long-presses on rows/cards are labelled by the text inside them with their place number; clean-up moved to `recorder/RecorderLogic.kt` (testable). `Recorder.cleanRecordedSteps` still works.
- [x] `SkillCompiler.compact` removes wrong turns (tap, optional scroll/wait, then Back); `templatize` drops the place number once the label became an input and templatizes `expect` too.
- [x] `RecordingTests.kt` (26 tests: place numbers, nearest fallback, nested nodes, row labels, recorder clean-up, wrong turns, JSON compatibility, expected text, replay stops / continues).
- [ ] Not verified: that all of this compiles; the tests have not been run; on a device, the place number is counted on the screen at the moment the accessibility event arrives (if the app already navigated, it is left out and the position stays as fallback); an `expect` text that changes between runs would stop a replay early (it is only the newest stable non-digit text, and a stopped replay hands back to the model).

## Round 12 – instant calls by name from the phone's contacts (NOT compiled or run here: no Kotlin compiler; run `./gradlew testPersonalDebugUnitTest assemblePersonalDebug` first)
Cause of the slow calls: "call X" was matched only against saved shortcuts. Anyone who was only in the phone's contacts went to Gemini (a full model round trip), and in Gemini mode a call never fired early at all.
- [x] `assistant/ContactMatch.kt` (pure): exact name > single unambiguous partial > one-letter slip; names compared the way they are saved (case, emoji, punctuation ignored); numbers cleaned; two different people that fit = no match (asks, never guesses).
- [x] `Repo.people()`: the contacts taught to Vani first, then every phone contact (best number per contact: primary, then mobile), kept in memory, loaded at start (`warm()`), reloaded by a ContentObserver when a contact changes. Never blocks.
- [x] `IntentMatcher`: "call / phone / ring / dial / make a call to <name>" resolves from that list, no AI. "on WhatsApp", "video call" and digits are left alone. Saved shortcuts still win.
- [x] Local mode: `dialNow` starts the call at once (no tool lock, no screen read, no spoken sentence over the ringing; the log is written afterwards).
- [x] Gemini mode: `tryFastOpen` now fires calls early, only for a full unambiguous saved name that is really in the sentence ("Raj" is not early when "Raj Kumar" exists; partial / sound-alike guesses wait for the end of the sentence). Waits 450 ms of unchanged text (0 in instant mode), drops the model's own answer, plays the short beep.
- [x] `resolveContact` (the AI's `call` tool) uses the same in-memory list first.
- [x] `PhoneContactsTest.kt` (15 tests).
- [ ] Needs the Contacts and Phone permissions (Settings > Permissions). Without Phone, the dialer opens with the number filled in.

## Round 13 – batch 1 of "all features": centre action popup + texts and calls (NOT compiled or run here: run `./gradlew testPersonalDebugUnitTest assemblePersonalDebug` first)
- [x] **Centre popup.** `executor/ActionCard.kt` (animated card: big icon with a pop, title, line, animated progress bar, accent-coloured glow, red for failures; reuses the card already on screen so quick commands do not flicker; accessibility overlay, or "Display over other apps") and `executor/CardSpec.kt` (pure: which icon / text / progress each tool gets; reading-only tools show nothing). Hooked into `runLocalTool`, `runCalls` and the instant call path. Reach it with `app.overlay.card.show(...)`.
- [x] **New tools** (`executor/PhoneOps.kt`, declared to Gemini and run locally without the AI): `send_sms` (waits for the phone's own "sent" result: VERIFIED / UNCONFIRMED / FAILED), `read_sms`, `call_log` (missed / incoming / outgoing), `redial`, `call_back`, `answer_call`, `end_call` (hang up or reject), `speaker`.
- [x] **Voice, no AI:** "redial", "call back", "answer", "pick up", "hang up", "reject", "speaker on/off", "missed calls", "call history", "read my texts [from Mom]", "send SMS to Mom <text>" (plain "text Mom" still means WhatsApp). "call back" / "call again" are never looked up as a contact name.
- [x] **Permissions** (personal build only, `src/personal/AndroidManifest.xml`): SEND_SMS, READ_SMS, READ_CALL_LOG, ANSWER_PHONE_CALLS, READ_PHONE_STATE. Rows added to Settings > Permissions and the web UI.
- [x] `Round12Tests.kt` (CardSpecsTest, CallAndTextControlsTest).
- [ ] Next batches: (2) read notifications aloud, calendar, reminders, timed Do Not Disturb; (3) close app, mic mute, seek, speaker routing, night light, QR / cast. Not verified on a device: popup look and timing, `TelecomManager.endCall` / `acceptRingingCall` on your phone (some makers block them), `isSpeakerphoneOn` outside a call.

## Round 14 – batch 2 of "all features": notifications, calendar, reminders, timed Do Not Disturb (NOT compiled or run here: run `./gradlew testPersonalDebugUnitTest assemblePersonalDebug` first)
- [x] `executor/WhenParser.kt` (pure): "in 30 minutes", "tomorrow at 5 pm", "friday 6:30 pm", "at 5" (next time the clock shows it), "tonight", "till 8", "for 2 hours". `WhenSpeak` words a moment ("tomorrow 3:30 PM"). `NotificationDigest` (newest first, no duplicates, filter by app, "and N more").
- [x] `executor/Planner.kt`: `read_notifications` (uses the existing notification-listener service; needs Notification access, same switch as clearing), `read_calendar` (today / tomorrow / week), `add_event` (reads the event back: VERIFIED), `remind_me` (calendar event with an alert at the exact time; without Calendar access a labelled alarm in the clock app within 24 h, reported as UNCONFIRMED because it cannot be read back), `dnd_for` (Do Not Disturb on now, off by itself through an AlarmManager alarm and `DndOffReceiver`; saying "do not disturb off" cancels the pending end).
- [x] Voice, no AI: "read my notifications [from WhatsApp]", "any new notifications", "what's on my calendar [tomorrow]", "do I have any meetings today", "do not disturb for 1 hour", "silent till 8", "remind me to <text> at/in/tomorrow ...", "add event <title> tomorrow at 3 pm". ("show notifications" still opens the shade.) Spoken answers no longer include the VERIFIED/FAILED label and are longer for reads (420 characters).
- [x] Permissions (personal build): READ_CALENDAR, WRITE_CALENDAR, SCHEDULE_EXACT_ALARM (without the exact-alarm switch the end of Do Not Disturb can be a few minutes late; Vani says so). Rows in Settings > Permissions.
- [x] `Round13Tests.kt`: WhenParserTest, NotificationDigestTest, PlannerControlsTest.
- [ ] Not verified on a device: calendar writes need a writable calendar (a Google account or a calendar app); some phones delay alarms in Doze; notification text of apps that hide content on the lock screen.
- [ ] Next: batch 3 (close app, mic mute, seek 10 s, speaker routing, night light, QR / cast).

## Round 18 - fewer model round trips (Android build NOT run here: no SDK / network; the pure logic WAS compiled with kotlinc 2.0.21 and 33 new JUnit tests passed on a JVM. Run `./gradlew testPersonalDebugUnitTest assemblePersonalDebug` first)
- [x] **Lower reasoning effort on the agent loop** (`gemini/Thinking.kt`, used by `GeminiClient.generate`). The setting differs by model: Gemini 3.x / 4 use `generationConfig.thinkingConfig.thinkingLevel` (minimal | low | medium | high), Gemini 2.5 uses `thinkingBudget` (0 = off; Pro minimum 128); the two must never be sent together (HTTP 400). Flash / Flash-Lite 3 to 3.6 start at `minimal`; Pro and 3.7+ / 4 start at `low`; voice / native-audio / unknown models send nothing. A 400 that mentions "thinking" steps to the next option and is remembered per model. Transcription and the one-shot planner are unchanged.
- [x] **Early-fire in Local mode** (`FastPaths.kt` `EarlyFire`, `Segmenter`; `LocalLive.onSegment`). Silero VAD now ends a segment after 0.25 s. A complete fast command (phone control, open app, full unambiguous contact name, saved action) runs at once on the on-device text; controls that end in a number or are one word people continue ("volume to 5", "play") wait 0.5 s; everything else is held `holdMs = clamp(silence setting - 0.25 s, 0.5 s .. 4 s)` (about 0.55 s by default, 0 for instant) and merged with the next segment. With Gemini transcription on, the merged audio is what is transcribed; controls skip it.
- [x] **Beep instead of "Done."** Fast commands that worked (controls, open app, saved action, calls) log their line and play the same beep as Gemini Live (`Beep.kt`). Still spoken: answers (battery, time, date, storage, reads of texts / notifications / calendar / call log), things whose confirmation is the content (reminders, events, timed DND, SMS, saved contacts), failures and UNCONFIRMED.
- [x] **Repeated tasks become skills.** After the model solves a sentence with real screen steps and the last tool round was clean, `RepeatStore` counts it; the second time, `SkillEngine.learnRepeat` saves it as a skill named and phrased exactly like the sentence (so the matcher replays it with no model call and no screen read). Never for payments, secrets, deleting, messages, mail or calls. If a replay stops half way, the model takes over from the current screen (with a screen read). Uses the existing "auto save tasks" setting.
- [x] **Lazy screen pre-read.** `ScreenNeed.wanted`: only for "this", "here", screen, tap, click, press, scroll, swipe, select, "first one"... (and after a failed replay). "what's the weather" skips it; the model still gets the screen with tool results and can call `read_screen`. The "auto read screen" setting still switches it off completely.
- [x] **Deep links** (`FastPaths.kt` `DeepLinks`, wired in `LocalControls`): "play / search X on Spotify | YouTube Music | Amazon | Flipkart", "download X on Play Store", "wikipedia X", "images of X" open the page at once (https App Links, so the installed app opens). The Live / Local system prompt lists the same URL patterns (plus YouTube and Maps) so the model uses one `open_url` instead of a search-and-tap loop.
- [x] `Round18Tests.kt` (ThinkingTest, EarlyFireTest, ScreenNeedTest, DeepLinkTest, RepeatPolicyTest: 33 tests).
- [ ] Not verified on a device: 0.25 s VAD splitting quality of Parakeet on real speech (if sentences split too often, raise `EarlyFire.VAD_SILENCE_SEC` or the silence setting); the exact thinking levels your chosen model accepts (the 400 fallback covers a miss, at the cost of one failed call per model per app start); the app link behaviour of Spotify / Play Store on your phone.
