# TODO

## 0. Ping: can the watch reach the server at all?
- [ ] Server: `GET /ping` → `pong` on the tailnet name (Rust stub, or `python -m http.server` for a first look)
- [ ] Set up Android tooling on this machine (Android Studio or SDK + adb)
- [ ] Watch: Developer options → Wireless debugging; connect with `adb`
- [ ] Watch app: one button → GET /ping → show the result or the error
- [ ] Try it on Bluetooth (via phone) and on Wi-Fi only; note which works

## 1. Spike: a watch app that talks
- [ ] Record a clip on button press, play it back
- [ ] Upload the clip to a dummy server and play a clip it returns
- [ ] Map double press of Home to open the app
- [ ] Receive an FCM push on the watch and play a clip from it

## 2. Server (Rust), voice loop
- [ ] axum server: `POST /talk` takes audio, returns reply audio
- [ ] Speech-to-text (choose: cloud vs whisper.cpp)
- [ ] LLM call (Claude) with a short conversation memory
- [ ] Text-to-speech (choose: cloud vs Piper)
- [ ] Measure round-trip latency; aim for a reply within ~3 s

## 3. Services as tools
- [ ] First tool: armada (ask status, give a command)
- [ ] Tool registry: add a service without touching the core
- [ ] Confirm before anything that changes state ("Merge #167?" → "yes")

## 4. Services calling me
- [ ] `POST /prompt` → text-to-speech → push to watch → chime + play
- [ ] Spoken answer → transcript → LLM maps it to the choice → callback
- [ ] Expiry with a default answer

## 5. Deploy
- [ ] Run on the always-on server, listening on its tailnet address only
- [ ] HTTPS via `tailscale cert` (MagicDNS name)
- [ ] Bearer tokens for watch and services anyway (tailnet is the first lock, not the only one)
