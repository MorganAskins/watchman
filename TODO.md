# TODO

## 0. Ping: can the watch reach the server at all?
- [x] Server: `GET /ping` → `pong` on the tailnet name (Rust stub, or `python -m http.server` for a first look)
- [x] Set up Android tooling on this machine (Android Studio or SDK + adb)
- [x] Watch: Developer options → Wireless debugging; connect with `adb`
- [x] Watch app: one button → GET /ping → show the result or the error
- [x] Try it on Bluetooth (via phone) and on Wi-Fi only; note which works
  - Bluetooth via phone (watch Wi-Fi off): `200: pong`
  - Watch Wi-Fi on: times out (Wi-Fi is the default network; no Tailscale on the watch)
- [x] App pins the request to the Bluetooth network (not enough with Wi-Fi on, see next)
- [x] Found: with Wi-Fi on, the Bluetooth route connects but never returns data (read timeout)
- [x] App routes by active network: Wi-Fi → home-LAN URL over Wi-Fi; otherwise tailnet URL over Bluetooth
- [x] Confirmed on the watch 2026-11-28: Wi-Fi on shows `200 pong · wifi`
- [ ] Confirm on the watch: Wi-Fi off shows `200 pong · bluetooth` (owner turns Wi-Fi off)

## 1. Spike: a watch app that talks
- [x] Record a clip on button press, play it back (built; not yet run on the watch)
- [x] Upload the clip to a dummy server and play a clip it returns (server echo verified with curl)
- [ ] Confirm on the watch: hold, speak, release → hear the clip back (owner)
- [ ] Map double press of Home to open the app (on-watch steps in README; adb route not checked, watch was offline)
- [x] Receive an FCM push on the watch and play a clip from it (built)
- [ ] Confirm on the watch: `/notify` → notification sound/buzz → tap → hear it (owner)

## 2. Server (Rust), voice loop
- [x] axum server: `POST /talk` takes audio, returns reply audio
- [x] Speech-to-text: whisper.cpp `base.en`, self-hosted (`scripts/setup-speech.sh`)
- [x] LLM call (Claude) with a short conversation memory (last 6 exchanges, in memory)
- [x] Text-to-speech: Piper `en_US-lessac-medium`, self-hosted
- [x] Watch shows transcript and answer while the reply plays; recording capped at 30 s
- [x] Server rejects uploads over 512 KiB, keeps only the last 50 clips
- [x] Measure round-trip latency with Claude: ~3.3 s (`claude -p` haiku ~1.9 s, of which ~1.2 s CLI start-up)
- [ ] Confirm on the watch: ask a question, hear the answer, ask a follow-up (owner)
- [x] Whisper hears "you" in silence: fillers count as nothing heard (VAD `--vad` if more slip through)
- [ ] Custom voice for Piper

## 3. Services as tools
- [x] Linear, read-only: one long-lived `claude` stream-json process with only `linear_gql_read` from the `wrappers` MCP server
- [x] Measure latency with the long-lived process (README)
- [ ] Confirm on the watch: "what's the status of BEE-279?" and a follow-up (owner)
- [ ] First tool: armada (ask status, give a command)
- [ ] Tool registry: add a service without touching the core
- [ ] Confirm before anything that changes state ("Merge #167?" → "yes")

## 4. Services calling me
- [x] `POST /notify` (bearer) → FCM signal → watch fetches `/message/{id}`
- [ ] `POST /prompt` → text-to-speech → push to watch → chime + play
- [ ] Spoken answer → transcript → LLM maps it to the choice → callback
- [ ] Expiry with a default answer
- [ ] Retry a failed push-token registration (now: the next app start re-registers)

## 5. Deploy
- [ ] Run on the always-on server, listening on its tailnet address only
- [ ] HTTPS via `tailscale cert` (MagicDNS name)
- [ ] Bearer tokens for watch and services anyway (tailnet is the first lock, not the only one); `/device` is unauthenticated

## 6. Companion phone app
- [x] Phone module `watch/phone` (Compose, owner's palette), same applicationId as the watch for the Data Layer
- [x] Server: `GET/PUT /config` (model, memory length, voice, Linear on/off), saved to `config.json`; `GET /status`
- [x] Phone screens: server connection, status, server settings, watch settings (reworked in step 8)
- [x] Watch reads URLs/token pushed from the phone, falls back to the build's defaults
- [ ] Confirm on the phone: Save and test → `connected`; Status shows version and the last talk (owner)
- [ ] Confirm: change the model on the phone, ask on the watch, server log shows the new `--model` (owner)
- [ ] Confirm: send watch settings, reopen Watchman on the watch, Ping shows the sent URL (owner)
- [ ] Watch applies new settings while open (WearableListenerService), not only when it comes forward
- [ ] Voice picker: list installed Piper voices instead of a text field
- [ ] Server checks the watch's bearer token (step 5); http hosts beyond serverUrl/homeUrl are refused (cleartext)
- [ ] Later: update the watch/server software from the phone
- [ ] Later: push new watch APKs from the phone

## 7. Phone relay (watch ↔ phone ↔ server)
- [x] Server: Ogg Opus reply on `Accept: audio/ogg` (`/talk`, `/message/{id}`), WAV otherwise
- [x] Shared `watch/relay` module: channel frames, allow-list, route order (unit tests)
- [x] Phone: `RelayService` forwards the watch's requests (tailnet, then home LAN); Status tab shows the last one
- [x] Watch: phone route first (nearby phone with the app), falls back to Wi-Fi/Bluetooth direct routes
- [ ] Confirm on the watch: Ping shows `200 pong · phone` with the phone app closed (owner)
- [ ] Confirm: talk over the phone route; reply plays (Ogg Opus) with transcript and answer; time it against `wifi` (owner)
- [ ] Confirm: tap a pushed message with the phone near → plays via `phone` (owner)
- [ ] Confirm: phone Bluetooth off → Ping falls back to `wifi` and says why (owner)
- [ ] Check: phone idle for an hour (Doze) → does the relay still answer, or does it need *Unrestricted* battery?


## 8. UX stage 2 (watch and phone flow, emulator and visual-test harness)
- [x] `scripts/emulators.sh up|install|shots|down`: headless phone + watch emulators, placeholder-URL builds, screenshots and contact sheets
- [x] Golden screenshots (Roborazzi) for every watch state and phone screen; verify is part of the gate
- [x] One palette (`watch/relay/.../Palette.kt`) for both apps; WCAG AA asserted in `PaletteTest`
- [x] Watch: talk disc only on the first screen; diagnostics on a Connection page; six distinct states; plain-word problems with Try again; tap or hold; stop playback and Replay; pushed messages as messages; permissions asked in context
- [x] Phone: themed edge to edge; first-run setup; Home health (server, watch, relay, last talk) with auto refresh; Assistant; Connection with validation, show/hide tokens, Send to watch; bottom navigation
- [ ] Confirm on the watch: tap vs hold feels right (400 ms threshold); haptics distinct for start, stop, answer, problem (owner)
- [ ] Confirm: rotary bezel scrolls a long answer; nothing clipped by the real bezel (owner)
- [ ] Confirm: TalkBack on the watch reads the disc's state and action (owner)
- [ ] Confirm: fresh install on the watch asks for the mic only on the first talk, notifications only after the first answer or on the next open after a missed push (owner)
- [ ] Known limit: a push that arrives before the notification permission is granted is neither shown nor buzzed; the permission is asked on the next open (owner: confirm on device)
- [ ] Confirm: leaving mid-recording (wrist down, crown) sends nothing (owner)
- [ ] Confirm: setup step 3 / Connection → Send to watch reaches the watch; Home shows "settings sent … ago" (owner)
- [ ] Confirm: Home's Relay row after a talk over the phone route (owner)
- [ ] Check: Home's auto refresh under Doze / after a long idle (owner)
