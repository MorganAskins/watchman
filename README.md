# watchman

A communicator on my wrist. I press a button on my Galaxy Watch 6, talk, and an
LLM routes what I said to the right app or service and speaks the answer back.
Services can also call me: the watch chimes, plays their message, and I answer
by voice.

## How it works

```
             ┌──────────── watch app (Wear OS) ────────────┐
             │ press, talk → upload clip    play reply ◀─┐ │
             └──────┬─────────────────────────────────┬──┘─┘
                    │ POST /talk (audio)              ▲ push (FCM) + GET audio
                    ▼                                 │
                 watchman (Rust server)
   speech-to-text → LLM (Claude, with each service as a tool) → text-to-speech
                    │                                 ▲
                    ▼ tool calls                      │ POST /prompt
          armada, Orca bots, Linear, …  ──────────────┘ (service wants me)
```

- **Watch app (Kotlin):** push-to-talk screen, mapped to a hardware button
  (double press of Home). Records a clip, uploads it, plays the reply. Gets
  pushes for incoming messages and lets me answer straight away. Colours come
  only from a five-colour palette (`watch/relay/src/main/java/watchman/relay/Palette.kt`, shared by
  both apps and repeated in the launcher icon XML): ink `#160B0C` background, orange `#C86236`, plum
  `#864474`, yellow `#F7D543`, gold `#D2C16D`; every text pair meets WCAG AA
  (asserted in `PaletteTest`).
- **watchman server (Rust):** turns audio into text, gives it to the LLM with
  one tool per service, turns the answer back into audio. Keeps a short
  conversation so follow-ups work ("and the other one?").
- **Services** are tools for the LLM to call, and can also reach me with
  `POST /prompt`; my spoken answer is transcribed, interpreted and sent back to
  the service's callback.

## API (first cut)

- `POST /talk`: audio clip from the watch → reply audio (WAV); transcript and answer in the
  `X-Transcript` / `X-Answer` headers (percent-encoded UTF-8), stage times in `Server-Timing`.
  `Accept: audio/ogg` → Ogg Opus instead (mono 24 kbps, an `encode` stage in `Server-Timing`); WAV if encoding fails
  `X-Confirm: 1` when the reply is a hand-off summary awaiting a spoken yes/no (see *Hand-offs*)
- `POST /prompt`: from a service: `{ service, message, choices?, callback, ttl }`
  → watchman speaks it on the watch; the answer goes to `callback`
- `POST /notify`: from a service (bearer `WATCHMAN_NOTIFY_TOKEN`): `{ "text" }` (1–1000 characters)
  → `{ "id" }` after a push to the watch. 401 bad token, 400 bad body, 413 over 16 KiB, 503 push not
  configured, 409 no device registered, 500 device token unreadable, 502 push failed (body names the FCM
  error, e.g. `UNREGISTERED`); a failed push forgets the message
- `GET /message/{id}`: a pushed message as speech (WAV, or Ogg Opus on `Accept: audio/ogg`), its text in `X-Text` (percent-encoded); 404 unknown id.
  Speech made once: pre-warmed right after the push, then cached with the message
- `POST /device`: the watch registers its push token, `{ "token" }` (unauthenticated for now)
- `GET /config` / `PUT /config` (bearer `WATCHMAN_ADMIN_TOKEN`): runtime settings, see *Companion phone app*
- `GET /status` (bearer `WATCHMAN_ADMIN_TOKEN`): `{ version, uptime_s, last_talk: { ago_s, timing } | null }`

watchman runs on my always-on server and is reachable only on my Tailscale
network. Services and the watch also authenticate with bearer tokens.

## Privacy

Speech is self-hosted (whisper.cpp, Piper), so audio never leaves my machines;
only the transcript text reaches the LLM (Claude, through the signed-in Claude Code CLI).

## Not in scope (yet)

Multiple users, wake word ("hey computer"), history browsing.

## Ping test (step 0)

Question: can the Galaxy Watch 6 reach a server on the tailnet at all?

1. **Start the server** (tailnet IP `100.64.0.1` in these examples):
   ```sh
   cargo build --release
   setsid nohup ./target/release/watchman > /tmp/watchman.log 2>&1 < /dev/null &
   curl http://100.64.0.1:8080/ping   # → pong
   ```
   Listen address: `WATCHMAN_ADDR` (default `0.0.0.0:8080`).
   Stop: `pkill -x watchman`.
2. **Build the app** (needs the Android SDK in `~/Android/Sdk` and a JDK with
   `javac`, e.g. `/usr/lib/jvm/java-27-openjdk`):
   ```sh
   cd watch
   echo "sdk.dir=$HOME/Android/Sdk" > local.properties
   JAVA_HOME=/usr/lib/jvm/java-27-openjdk ./gradlew assembleDebug
   # your server: serverUrl=http://host:port and homeUrl=http://host:port in ~/.gradle/gradle.properties
   # (kept out of git; the defaults are placeholders). Cleartext http is allowed only to those two hosts.
   ```
   APK: `watch/app/build/outputs/apk/debug/app-debug.apk`.
3. **Enable debugging on the watch:** Settings → About watch → Software
   information → tap *Software version* 7 times (Developer options appear).
   Settings → Developer options → turn on *ADB debugging* and *Wireless
   debugging*. The watch must be on the same Wi-Fi as the server for this step.
4. **Pair and connect:** in Wireless debugging, tap *Pair new device*; note the
   IP, pairing port and code. Then, using the IP and port shown on the Wireless
   debugging screen (not the pairing port):
   ```sh
   adb pair <watch-ip>:<pair-port>      # enter the pairing code
   adb connect <watch-ip>:<port>
   adb install -r watch/app/build/outputs/apk/debug/app-debug.apk
   ```
5. **Test** — open *Watchman* (formerly *Ping*) on the watch, scroll down and tap
   *Ping*. Under it is a short status plus the route used (`200 pong · wifi`, `200 pong · bluetooth`,
   `timeout · …`, `no Bluetooth link · bluetooth`, or an error class); the URL
   and full error follow below it.

   Results (first build, which used the default network):
   - (a) Watch Wi-Fi **off**, connected to the phone over Bluetooth (phone on
     the tailnet): `200: pong`.
   - (b) Watch Wi-Fi **on**: times out. Wi-Fi is the default network and the
     watch has no Tailscale, so it can't reach `100.64.0.1`.

   **Routes:** since the phone relay (see *Phone relay*), the phone app comes first when it is nearby;
   these direct routes are the fallback. The app picks one by the watch's active network.
   - **Wi-Fi** (any connected network has `TRANSPORT_WIFI`, default or not): calls the home-LAN URL
     (`homeUrl`, default `http://192.168.1.10:8080`) bound to that Wi-Fi
     network. Needed because with Wi-Fi on, the Bluetooth proxy route opens a
     connection but never returns data (read timeout).
   - **Otherwise:** requests a `TRANSPORT_BLUETOOTH` network
     (`ConnectivityManager.requestNetwork`) and calls the tailnet URL
     (`serverUrl`, default `http://100.64.0.1:8080`) through the phone's
     companion proxy. With no Bluetooth link it shows `no Bluetooth link` after
     about 10 s.
   Confirmed: Wi-Fi on → `200 pong · wifi` (2026-11-28). Bluetooth-only not
   yet re-tested, see TODO.md.

## Talk test (step 1, echo; replaced by step 2 below)

Question: can the watch record a clip, send it, and play a reply?

- **Server:** `POST /talk`, body = the raw clip, `Content-Type` as recorded
  (the app sends `audio/mp4`, AAC mono 16 kHz 32 kbps). The clip is saved to
  `$WATCHMAN_DATA` (default `$TMPDIR/watchman`, i.e. `/tmp/watchman`) as `clip-<nanos>`, logged with its
  size, and echoed back with the same `Content-Type`. Empty body → 400, over
  2 MiB → 413. Try it:
  ```sh
  curl -sS -H 'Content-Type: audio/mp4' --data-binary @clip.m4a \
    http://100.64.0.1:8080/talk -o reply.m4a
  ```
- **App:** build and install as in step 0, open *Watchman*. Hold the circle to
  record (first press asks for the microphone), release to send. The reply
  plays back. Same routes as ping (Wi-Fi → `homeUrl`, else Bluetooth →
  `serverUrl`). The talk button shows the state (seconds while recording,
  *Sending*, *Playing*). Errors show in orange under it, marked `error ·`, with the route
  (`timeout · bluetooth`, `413 · wifi`, `too short`, `mic error`); the
  transcript and answer appear below it, ending with `done · wifi`. Each status is logged under tag `watchman`:
  `adb logcat -s watchman`.
- **Open with a double press of Home:** on the watch, Settings → Advanced
  features → Customize keys → Double press → choose *Watchman*. Not yet
  checked whether this can be set over adb (watch was offline when tried).

## Voice loop (step 2)

`POST /talk` now answers: clip → ffmpeg (16 kHz mono WAV, cut at 30 s) →
whisper.cpp (`base.en`) → Claude (haiku, through one long-lived Claude Code CLI
process; can read Linear, see step 3) → Piper (`en_US-lessac-medium`) → WAV reply. Each stage is
one subprocess in `src/speech.rs` (Claude is one long-lived process in `src/claude.rs`, shared by all requests); Claude has 30 s, including waiting for another question's turn. Silence,
no words or only whisper's silence fillers ("you", "thank you") → "Sorry, I
didn't catch that." without calling Claude. `X-Answer` is cut at 500
characters (the audio has all of it). A failed stage returns 500 (502 for
Claude) with `<stage> failed: <reason>` as the body. Uploads over 512 KiB → 413.
The last 50 clips are kept in `$WATCHMAN_DATA` (owner-only, 0600); older ones are deleted.

1. **Install speech** (once per host; re-runnable, idempotent; needs curl,
   cmake, a C++ compiler; ffmpeg must be on `PATH`):
   ```sh
   scripts/setup-speech.sh     # → models/ (gitignored), ~1 GB peak during the build
   cargo test -- --ignored     # Piper → ffmpeg → whisper round trip
   ```
   The server looks for them in `$WATCHMAN_MODELS` (default `./models`, so start
   it from the repo root).
2. **Start the server** as in step 0, as a user whose `claude` CLI is signed in
   (no API key): `setsid nohup ./target/release/watchman > /tmp/watchman.log 2>&1 < /dev/null &`.
   If `claude` is missing or signed out, `/talk` still transcribes, then
   returns `502 llm failed: …`.
3. **Try it with curl:**
   ```sh
   curl -sS -D - -H 'Content-Type: audio/mp4' --data-binary @clip.m4a \
     http://100.64.0.1:8080/talk -o reply.wav
   ```
4. **Watch:** hold, speak (recording stops by itself at 30 s), release. The
   transcript and the answer show on screen while the reply plays; errors show
   the server's reason.

**Latency on the server** (i7-6700K, 4 cores, CPU only; 2 s spoken test clip, 2026-11-28). Over the ~3 s target by ~0.4 s, mostly CLI start-up:

| stage | time |
|-------|------|
| convert (ffmpeg) | 50–80 ms |
| speech-to-text (whisper.cpp base.en) | ~1.0 s (whisper pads every clip to a 30 s window, so this barely grows with clip length) |
| Claude (`claude -p`, haiku) | ~1.9 s (1.84–2.06 s; first call after server start 2.0 s, so no real cold penalty). Of that ~0.7 s is the API, ~1.2 s CLI start-up; sonnet ~3.3 s |
| text-to-speech (Piper, two-sentence answer) | ~0.55 s |
| total, one-sentence answer | ~3.3–3.4 s |
| total, two-sentence follow-up | ~3.9 s (Piper ~0.8 s) |
| total, silence (Claude skipped) | ~1.4 s |

whisper-cli peak memory: ~281 MB (base.en); Piper ~190 MB.


## Linear, read-only (step 3)

Spoken questions can look things up in Linear ("what's the status of BEE-279?",
"what's assigned to me?"). Nothing can be changed.

- **One long-lived Claude process** (`src/claude.rs`), started when the server starts
  instead of one `claude -p` per question, so CLI and MCP start-up are
  paid once: `claude -p --model haiku --input-format stream-json
  --output-format stream-json --verbose`. Each question is one JSON user
  message on its stdin; the answer is the `result` event on its stdout.
  Questions take turns (one at a time); each has 30 s, waiting included.
- **Memory** is the session's own, so follow-ups work. After 6 answers, a
  refusal, an error, a timeout or a dropped request, the process is killed and
  a fresh one (empty memory) takes over; a process that died is replaced on the
  next question. Lost on server restart.
- **Tools:** no built-in tools (`--tools ''`), user/project settings ignored
  (`--setting-sources ''`), and exactly one MCP server, the owner's `wrappers`
  (`python3 ~/.homefiles/mcp/server.py`), passed inline with `--mcp-config` and
  `--strict-mcp-config`. Only `mcp__wrappers__linear_gql_read` is allowed; every
  other wrappers tool (GitHub, Slack, Jira, Notion, Discord, Gmail, gcloud and
  `linear_gql_write`) is in `--disallowedTools`, and `--permission-mode dontAsk
  --permission-prompts none` denies anything else without asking.
- **Accounts:** the system prompt picks `alvearics` for BEE- issues and
  `armada` for ARM- issues (or by team name); when it can't tell ("assigned to
  me"), it queries both.
- Live check (real CLI and Linear): `cargo test live_linear -- --ignored --nocapture`.

**Latency on the server** (`POST /talk`, Piper-recorded clips, warm process; Claude stage / total):
no tool ("capital of Sweden?") 0.63 s / 2.0 s (was ~1.9 s for `claude -p` per call);
follow-up from memory 0.62 s / 2.1 s; one Linear lookup ("status of BEE-279?")
1.8 s / 3.7 s; both accounts ("assigned to me?") 2.9 s / 5.2 s. Speech-to-text is
a steady ~1 s; text-to-speech grows with the answer (0.4–1.3 s).

## Push (step 4, first cut)

A service sends text; the watch buzzes, and a tap plays it.

- **Server env:** `WATCHMAN_FCM_SA` is the path to the Firebase service-account JSON
  (`project_id` is read from it; nothing from it is ever logged). `WATCHMAN_NOTIFY_TOKEN`
  is the bearer token services must send. Unset either and `/notify` refuses (503 / 401).
- **Send:**
  ```sh
  curl -sS -H "Authorization: Bearer $WATCHMAN_NOTIFY_TOKEN" -H 'Content-Type: application/json' \
    -d '{"text":"Build finished"}' http://100.64.0.1:8080/notify
  ```
- **Watch:** registers its FCM token (`POST /device`) on every start and whenever the token
  changes. A push posts a notification whose channel uses the default sound and vibration, so
  ringer mode, Do Not Disturb and Bedtime apply. Tapping it opens Watchman, which fetches
  `/message/{id}`, plays it and shows the text. A tap cuts short a reply that is playing;
  mid-recording, the message plays after that talk's reply. If speech fails, the text still
  shows. Without notification permission the push is only logged.
- **Privacy:** the push carries only `type` and `id`; the text stays on the server and is
  fetched over the tailnet. Messages are kept in memory (last 50) and lost on restart.
- **Build:** `watch/app/google-services.json` (from the Firebase console) is needed to build
  the watch app and is gitignored.

## Companion phone app (first slice)

A phone app (`watch/phone`, Kotlin + Compose, same palette, edge to edge with no system action bar) configures
the server and the watch. A bottom bar switches between **Home**, **Assistant** and **Connection**:

- **Setup** (first launch only; *Skip* on every step, then Home): 1. server address (Tailscale), home network address
  and access token; 2. a live test with a clear pass or problem and its remedy (*Try again*); 3. *Send to watch*.
  An install that already has a saved token skips it.
- **Home:** three health rows, each icon + words + colour: *Server* (version, uptime, round trip and whether it
  went via Tailscale or the home network), *Watch* (connected or not, when settings were last sent) and *Relay*
  (the last request the watch sent through this phone, and how long ago). Under them, the last talk's stage times as
  a proportional bar with a legend (Convert audio, Speech to text, Claude, Voice). Refreshes every 15 s while on
  screen, and on pull. A server problem (unreachable, wrong token) offers *Fix connection*.
- **Assistant:** edits `/config`: model (Haiku, Sonnet, Opus), memory (1–20 answers), voice (a file
  `$WATCHMAN_MODELS/<voice>.onnx` must exist) and Linear lookups on or off. *Save* confirms in a snackbar. Changes
  apply from the next question; a new model or Linear setting replaces the Claude process (and forgets the
  conversation). If the server can't be reached or refuses the token, it says so and offers *Go to Connection*.
- **Connection:** *This phone*: the two server addresses (Tailscale first, then the home network) and the access
  token (the server's admin token), checked as you type (must start with `http://` or `https://`); *Save and test*
  calls `/status`. *Watch*: the addresses the watch uses when the phone isn't nearby (*Same addresses as this phone*
  by default) and an optional watch token, sent over the Wearable Data Layer with *Send to watch*. The admin token is
  never sent to the watch. The watch reads them each time Watchman comes forward (not while it is open) and keeps
  them while the phone is away; blank or never sent → the build's defaults (`-PserverUrl`, `-PhomeUrl`). The watch
  sends its token as a bearer; the server does not check it yet (step 5). An http host must be one of those two.
  Both token fields have show/hide.

Every problem is written out in words (starting "Problem:") with what to do about it, as well as in orange.

**Server:** set `WATCHMAN_ADMIN_TOKEN` (unset → `/config` and `/status` answer 401). The config is
saved owner-only as `$WATCHMAN_DATA/config.json`; a missing or broken file means the defaults
(haiku, 6 answers, `en_US-lessac-medium`, Linear on). `PUT /config` takes any subset of
`{ "model", "memory_turns", "voice", "linear" }`; an unknown key or bad value → 400 and nothing
changes.
```sh
curl -sS -H "Authorization: Bearer $WATCHMAN_ADMIN_TOKEN" http://100.64.0.1:8080/config
curl -sS -X PUT -H "Authorization: Bearer $WATCHMAN_ADMIN_TOKEN" -d '{"model":"sonnet"}' http://100.64.0.1:8080/config
```

**Build** both apps (as in step 0; `ANDROID_HOME` works instead of `local.properties`):
```sh
cd watch
JAVA_HOME=/usr/lib/jvm/java-27-openjdk ./gradlew assembleDebug
./gradlew --stop
```
APKs: `watch/phone/build/outputs/apk/debug/phone-debug.apk` and the watch's as before. Both use
applicationId `watchman.ping` and must be signed with the same key (the same machine's debug key)
or the Data Layer won't connect them; reinstall the watch app from this build too.

**UI tests** (JVM, Robolectric + Compose ui-test, no device; a JDK `HttpServer` fakes the server):
`cd watch && JAVA_HOME=/usr/lib/jvm/java-27-openjdk ./gradlew :phone:testDebugUnitTest`. `PhoneUiTest` (13 tests) covers
Save and test (ok, 401, bad URL refused before any request, home fallback), Home (health, stage times, *Fix
connection* on a wrong token), Assistant (PUT body and bearer, wrong token → *Go to Connection*), the watch URL check,
token show/hide and first-run setup (skip, pass, wrong token); not the Data Layer send. Golden screenshots: see
*Emulators and visual tests*.

**Install on the phone:** Settings → About phone → Software information → tap *Build number* 7
times; Settings → Developer options → *USB debugging* on. Plug in USB, accept the RSA prompt, then:
```sh
adb devices                       # phone and watch both listed? add -s <serial> below
adb -s <phone-serial> install -r watch/phone/build/outputs/apk/debug/phone-debug.apk
adb -s <watch-ip>:<port> install -r watch/app/build/outputs/apk/debug/app-debug.apk
```

## Phone relay (watch ↔ phone ↔ server)

The watch's default route. Its requests (ping, talk, device registration, pushed messages) go to the phone app over
the Wearable Data Layer; the phone forwards them to the server and sends the reply back.

- **Watch:** finds a phone with the app (capability `watchman_relay`, `CapabilityClient`, reachable and *nearby*:
  a phone reached only through Google's cloud is skipped, so audio stays off third-party relays). It opens a
  `ChannelClient` channel at `/watchman/relay`, writes one request and reads one reply (length-prefixed frames,
  `watch/relay`; channels rather than `MessageClient`, whose messages are capped near 100 KB). The route label is
  `phone` (`200 pong · phone`, `done · phone`, `timeout · phone`).
- **Fallback:** no nearby phone, no channel, or the phone reached no server URL → the direct route as before
  (`wifi`, else `bluetooth`), and Ping's detail says why the phone was skipped. A talk that already reached the
  phone is not sent again (it may have been answered); ping, device and message fetches are.
- **Phone:** `RelayService` (a `WearableListenerService`, started by Play Services, so the app need not be open)
  forwards to the Connection screen's Tailscale address, then the home-LAN URL if that one can't connect. Only the watch's own
  requests are relayed (`GET /ping`, `POST /talk`, `POST /device`, `GET /message/{id}`); the watch's token passes
  through, the phone's admin token is never sent. Home's *Relay* row shows the last relayed request.
- **Bandwidth:** relayed talks and messages ask for Ogg Opus (`Accept: audio/ogg`): ~3 kB per second of speech
  instead of ~44 kB for Piper's WAV (measured on a 5 s test tone with this machine's ffmpeg: 221 kB → 21 kB).
  Android's `MediaPlayer` plays Ogg Opus (Android 5+); the direct routes still get WAV.
- **Timeouts:** the phone waits for the server as the watch did (talk 60 s, message 30 s, else 10 s), after up to
  5 s per URL to connect. From the moment its request is written, the watch waits that worst case plus 15 s, then
  closes the channel (`timeout · phone`). The phone always answers: a refused path or bad frame counts as
  unreachable (fallback); a server that fails mid-request comes back as 502/504.
- **One at a time:** the phone serves relayed requests in turn (in its listener callback, so the app stays awake
  for the network). A request made while another is in flight (a message tapped during a talk) takes the direct
  route; tapping a message also closes the talk's channel.

**Verified so far:** both apps build; `./gradlew :relay:testDebugUnitTest` (frames, path allow-list, route
order, no re-sent talk) and `cargo test` (Ogg/WAV choice) pass. **Not yet run on the phone or watch**: see TODO.md.
Untested risks: whether Doze or battery optimisation delays the phone app's network access when it is woken in
the background (if so: Settings → Apps → Watchman → Battery → *Unrestricted*), and channel behaviour on a weak link.

**Install for the relay** (from the machine whose debug key signed the installed watch app, or reinstall both):
```sh
cd watch
JAVA_HOME=/usr/lib/jvm/java-27-openjdk ./gradlew assembleDebug   # both APKs, same debug key
adb -s <phone-serial> install -r phone/build/outputs/apk/debug/phone-debug.apk
adb -s <watch-ip>:<port> install -r app/build/outputs/apk/debug/app-debug.apk
```
Then on the phone: Tailscale connected; open Watchman once; setup (or *Connection*) → server address, home network
address, access token → *Save and test* (`Saved. Connected to … via Tailscale.`). On the watch: open Watchman, tap
*Connection* at the end of the list, then *Ping* → `200 pong · phone`. The phone's Home then shows *Relay*: `Last
request from the watch: GET /ping · 200 · … ms via Tailscale`.
Rollback: `git revert` the relay commits and reinstall both APKs; the server change is backwards compatible
(clients that don't send `Accept: audio/ogg` get WAV as before).

## Watch app flow (UX stage 2)

The first screen is only the talk disc; developer details live on a *Connection* page reached from the chip at the end
of the list (Ping, the two URLs, the last problem's raw detail; *Back* or the back gesture returns).

- **Six states**, each with its own shape or icon, word and colour (never colour alone): *Ready* (orange disc, mic,
  "Talk"), *Listening* (yellow disc, seconds, a ring that fills to the 30 s limit), *Thinking* (spinner), *Speaking*
  (plum disc, "Stop", pulsing ring; the text follows in Answer), *Answer* (the answer as the main scrollable text,
  rotary too; "You said …" under it, a *Talk* button, a *via phone / Wi-Fi / Bluetooth* pill and *Replay*) and
  *Problem* (warning, plain words, the remedy and *Try again*, or *Talk* when retrying can't help: "Can't reach the
  server — check the phone is nearby", "Didn't hear anything", …).
- **Talking:** hold the disc and release to send, or tap once to start and tap again to send (a press shorter than
  400 ms is a tap). From an answer or a problem, the *Talk* button works the same way: tap to start, or hold and
  release to send. Tapping while it speaks stops playback. Leaving the app mid-recording discards the clip (the screen stays on while listening, so a timeout cannot do that). Haptics differ for start, stop, answer and problem;
  TalkBack reads the disc's state ("Listening, 12 of 30 seconds") and action.
- **Permissions in context:** the first talk explains the microphone, then asks (*Allow* / *Not now*); notifications
  are asked once, after the first answer or message, or on the next open after a push arrived without permission.
  Nothing is asked cold at launch.
- **Pushed messages** show as *New message* with the text, an *Answer* button (tap or hold) and *Replay* (no *Replay*
  when the message came without audio).
- Debug builds keep the canned-state hook for screenshots: `adb shell am start -n watchman.ping/.MainActivity --es
  state <name>` with `ready askmic listening thinking fetching speaking answer message problem silence micdenied
  connection` (the old `idle recording sending playing error ping` still work). The phone has `--es screen
  setup|home|assistant|connection` on `watchman.ping/watchman.phone.MainActivity`.

## Emulators and visual tests

**Gate** (run before every commit; no device needed):
```sh
cd watch
ANDROID_HOME=$HOME/Android/Sdk JAVA_HOME=/usr/lib/jvm/java-27-openjdk \
  ./gradlew assembleDebug testDebugUnitTest :app:verifyRoborazziDebug :phone:verifyRoborazziDebug
cd .. && cargo test
```
That builds both apps, runs every unit and Robolectric test (`PaletteTest` for WCAG contrast, `WatchUiTest`,
`PhoneUiTest`, relay) and compares the golden screenshots.

**Golden screenshots** ([Roborazzi](https://github.com/takahirom/roborazzi) 1.81.0 on Robolectric, JVM only):
`WatchScreenshotTest` renders every watch state on a 454 px round watch (clipped to the circle, time fixed at 10:10)
and `PhoneScreenshotTest` every phone screen (setup steps, Home, Assistant, Connection; loaded, loading and problem)
on a Pixel 9, all from fixed placeholder data. Goldens live in `watch/app/src/test/screenshots/` and
`watch/phone/src/test/screenshots/`. After a deliberate UI change, re-record and look at every changed PNG:
```sh
./gradlew :app:recordRoborazziDebug :phone:recordRoborazziDebug -PserverUrl=http://10.0.2.2:8080 -PhomeUrl=http://10.0.2.2:8080
```
Always pass the placeholder URLs when recording: your `~/.gradle/gradle.properties` holds real addresses, and nothing
real may land in a committed image. (The tests never read `BuildConfig`, so the gate passes without the flags.)

**Emulators** (real rendering, the round bezel, the system theme): `scripts/emulators.sh`, run outside any sandbox
(it needs `/dev/kvm` and writes under `~/.android`):
```sh
scripts/emulators.sh up       # create AVDs watchman_phone (Pixel 9) and watchman_watch (Wear OS large round) if missing,
                              # build debug APKs with the 10.0.2.2 placeholder URLs, boot both headless
scripts/emulators.sh shots    # install, grant mic/notifications, one PNG per watch state and phone screen,
                              # contact sheets watch/build/shots/watch-sheet.png and phone-sheet.png
scripts/emulators.sh down     # stop both
```
`install` alone reinstalls without building. Memory: the two emulators leave ~3 GB free on a 15 GB host, so the script
never runs Gradle while one is up (`down` first) and stops the Gradle daemon before booting. Its APKs point at
`10.0.2.2` (the host as seen from an emulator): rebuild before installing on real devices. Missing `/dev/kvm` or system
images fail with the command that fixes them.

**What emulators cannot cover** (the two are not paired): the phone relay and *Send to watch* (Wearable Data Layer),
the real microphone and speaker, haptics, the rotary bezel, and Doze. Those are on-device checks in TODO.md.

## Hand-offs (changes go to Jeeves)

Watchman never changes anything itself. A spoken request that would change something ("comment looks good on
PR 12", "move BEE-279 to Done", "post in #general that I'm late") is handed to the Jeeves bot through the Orca CLI,
after a spoken yes.

1. **The hand-off tool.** The system prompt (`HANDOFF` in `src/claude.rs`) tells Claude to answer such a request with
   only `{"handoff": {"summary": "I'll …", "request": "…"}}` after any read-only lookups it needs. It is a reply format,
   not a callable tool, so Claude has no way to make the change; the server acts on it (`src/handoff.rs`).
2. **Confirmation.** `/talk` speaks the summary plus "Shall I send that to Jeeves? Say yes or no." and sets
   `X-Confirm: 1`. The watch then records for 4 s on its own (tap to send sooner) and sends that as the next `/talk`.
   The server keeps the hand-off for 60 s and the next talk uses it up, whatever it says: a clear yes (yes, yeah,
   okay, send it…) sends it; a no (no, don't, cancel, wait… wins over a yes), silence or anything else sends nothing
   and says so; a yes after 60 s gets "That request timed out, so nothing was sent." Claude is not asked in between.
3. **Sending.** On yes the server runs, with each value as its own argument (no shell):
   ```sh
   orca orchestration send --environment local --to bot:Jeeves --chat new --type handoff \
     --subject 'Watch: <summary>' --body '<request, the words heard, the confirmed summary, how to report back>'
   ```
   `WATCHMAN_ORCA` overrides the `orca` binary path. The server must run as the owner, outside any sandbox, so
   the CLI can reach Orca; if `orca` fails, the watch hears "I couldn't reach Jeeves, so nothing was sent."
4. **Result back.** The hand-off tells Jeeves to report on the watch through the existing push path, `POST /notify`
   on this host (port from `WATCHMAN_ADDR`, default 8080): the watch vibrates/chimes and reads the text.
   Jeeves runs:
   ```sh
   curl -sS -H "Authorization: Bearer $WATCHMAN_NOTIFY_TOKEN" -H 'Content-Type: application/json' \
     -d '{"text":"Commented on PR 12."}' http://127.0.0.1:8080/notify
   ```
   The token never goes into the hand-off message: put the same `WATCHMAN_NOTIFY_TOKEN` the server runs with into
   Jeeves's environment. `/notify` needs `WATCHMAN_FCM_SA` and a registered watch (see *Push*).

Tests: `cargo test` covers the reply format, yes/no parsing, the Orca arguments (with a fake `orca` script) and the
confirm/deny/timeout flow; `WatchUiTest.handoffSummaryListensForTheYesNo` covers the watch listening after a summary.

**Try it on the watch:** start the server as above (with `WATCHMAN_NOTIFY_TOKEN` and `WATCHMAN_FCM_SA` set), install
the new watch build, then say "comment 'looks good' on watchman pull request 4". The watch speaks the summary and
shows *Listening*; say "yes". It answers "Sent to Jeeves…", a new Jeeves chat opens in Orca, and when Jeeves is done
the watch buzzes with the result. Say "no" (or nothing) instead and nothing is sent.
