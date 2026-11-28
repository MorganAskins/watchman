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
  pushes for incoming messages and lets me answer straight away.
- **watchman server (Rust):** turns audio into text, gives it to the LLM with
  one tool per service, turns the answer back into audio. Keeps a short
  conversation so follow-ups work ("and the other one?").
- **Services** are tools for the LLM to call, and can also reach me with
  `POST /prompt`; my spoken answer is transcribed, interpreted and sent back to
  the service's callback.

## API (first cut)

- `POST /talk`: audio clip from the watch → `{ "reply_audio": "/audio/{id}", "text": "..." }`
- `POST /prompt`: from a service: `{ service, message, choices?, callback, ttl }`
  → watchman speaks it on the watch; the answer goes to `callback`
- `GET /audio/{id}`: a reply or prompt clip for the watch to play
- `POST /device`: the watch registers its push token

watchman runs on my always-on server and is reachable only on my Tailscale
network. Services and the watch also authenticate with bearer tokens.

## Privacy

Audio and transcripts go to whichever speech-to-text, LLM and text-to-speech
providers are used. Self-hosted speech (whisper.cpp, Piper) on the always-on
server keeps the audio at home; only text reaches the LLM.

## Not in scope (yet)

Multiple users, a phone UI, wake word ("hey computer"), history browsing.

## Ping test (step 0)

Question: can the Galaxy Watch 6 reach a server on the tailnet at all?

1. **Start the server** on the server (tailnet IP `100.64.0.1`):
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
   # other server: ./gradlew assembleDebug -PserverUrl=http://host:port -PhomeUrl=http://host:port
   # (a different host also needs app/src/main/res/xml/network_security_config.xml)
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
5. **Test** — open *Watchman* (formerly *Ping*) on the watch, tap *Ping*. The top line is a
   short status plus the route used (`200 pong · wifi`, `200 pong · bluetooth`,
   `timeout · …`, `no Bluetooth link · bluetooth`, or an error class); the URL
   and full error scroll below it.

   Results (first build, which used the default network):
   - (a) Watch Wi-Fi **off**, connected to the phone over Bluetooth (phone on
     the tailnet): `200: pong`.
   - (b) Watch Wi-Fi **on**: times out. Wi-Fi is the default network and the
     watch has no Tailscale, so it can't reach `100.64.0.1`.

   **Routes:** the app picks one by the watch's active network.
   - **Wi-Fi** (active network has `TRANSPORT_WIFI`): calls the home-LAN URL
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

## Talk test (step 1)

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
  `serverUrl`). Status line: `recording`, `sending`, `playing`, `done · wifi`,
  or the error and route (`timeout · bluetooth`, `413 · wifi`, `too short`,
  `mic error`). Each status is logged under tag `watchman`:
  `adb logcat -s watchman`.
- **Open with a double press of Home:** on the watch, Settings → Advanced
  features → Customize keys → Double press → choose *Watchman*. Not yet
  checked whether this can be set over adb (watch was offline when tried).
