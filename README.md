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
