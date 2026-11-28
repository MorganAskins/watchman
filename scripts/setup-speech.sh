#!/usr/bin/env bash
# Installs self-hosted speech for watchman under models/ (gitignored):
#   whisper.cpp (built from source, CPU) + an English model, Piper + one English voice.
# Idempotent: each step is skipped when its output exists. Re-run on any host (e.g. bjorn).
# Needs: curl, tar, cmake, a C++ compiler. Run from anywhere; installs next to this script's repo.
set -euo pipefail

WHISPER_VERSION=v1.9.6
WHISPER_MODEL=base.en      # ~1 s for a short clip on a 4-core CPU; small.en is more accurate but ~3x slower
PIPER_VERSION=2023.11.14-2 # last release of the standalone Piper binary
VOICE=en_US-lessac-medium
VOICE_PATH=en/en_US/lessac/medium

models="$(cd "$(dirname "$0")/.." && pwd)/models"
mkdir -p "$models"
cd "$models"

fetch() { # url dest: download atomically so an interrupted run is retried
  [ -s "$2" ] && return
  echo "downloading $2"
  curl -fL --retry 3 -o "$2.part" "$1"
  mv "$2.part" "$2"
}

# whisper.cpp
if [ ! -x whisper.cpp/build/bin/whisper-cli ]; then
  fetch "https://github.com/ggml-org/whisper.cpp/archive/refs/tags/$WHISPER_VERSION.tar.gz" "whisper.cpp-$WHISPER_VERSION.tar.gz"
  rm -rf whisper.cpp && mkdir whisper.cpp
  tar -xzf "whisper.cpp-$WHISPER_VERSION.tar.gz" -C whisper.cpp --strip-components=1
  cmake -S whisper.cpp -B whisper.cpp/build -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=OFF \
    -DWHISPER_BUILD_TESTS=OFF -DWHISPER_BUILD_SERVER=OFF
  # -j4: keeps the compiler's memory use modest on small machines.
  cmake --build whisper.cpp/build -j4 --target whisper-cli
fi
fetch "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-$WHISPER_MODEL.bin" "ggml-$WHISPER_MODEL.bin"

# Piper
case "$(uname -m)" in
  x86_64) piper_arch=x86_64 ;;
  aarch64) piper_arch=aarch64 ;;
  *) echo "no Piper build for $(uname -m)" >&2; exit 1 ;;
esac
if [ ! -x piper/piper ]; then
  fetch "https://github.com/rhasspy/piper/releases/download/$PIPER_VERSION/piper_linux_$piper_arch.tar.gz" "piper-$PIPER_VERSION.tar.gz"
  rm -rf piper && tar -xzf "piper-$PIPER_VERSION.tar.gz" # unpacks to piper/
fi
fetch "https://huggingface.co/rhasspy/piper-voices/resolve/main/$VOICE_PATH/$VOICE.onnx" "$VOICE.onnx"
fetch "https://huggingface.co/rhasspy/piper-voices/resolve/main/$VOICE_PATH/$VOICE.onnx.json" "$VOICE.onnx.json"

rm -f ./*.tar.gz
# Smoke test both tools.
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
echo "The weather is sunny today." | piper/piper --model "$VOICE.onnx" --output_file "$tmp/t.wav" 2>/dev/null
whisper.cpp/build/bin/whisper-cli -m "ggml-$WHISPER_MODEL.bin" -f "$tmp/t.wav" -nt -np
echo; echo "ok: $models"
