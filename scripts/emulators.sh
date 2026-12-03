#!/usr/bin/env bash
# Local emulator harness: a Pixel 9 phone and a large round Wear OS watch, headless, for real-device screenshots.
#   scripts/emulators.sh up       create the AVDs if missing, build debug APKs, boot both emulators
#   scripts/emulators.sh install  install both APKs and grant the watch's permissions (never builds)
#   scripts/emulators.sh shots    install, then one PNG per watch state and phone screen + contact sheets
#   scripts/emulators.sh down     stop both emulators
# Output: watch/build/shots/ (gitignored). Run it outside the Claude Code sandbox: /dev/kvm, ~/.gradle and
# ~/.android are hidden or read-only inside it.
# The APKs it builds point at the placeholder http://10.0.2.2:8080 (the host, from an emulator), so no real address
# lands in a screenshot. Rebuild before installing on real devices.
# Memory: both emulators leave about 3 GB free on a 15 GB host, so it never runs Gradle while one is up.
set -euo pipefail

REPO=$(cd "$(dirname "$0")/.." && pwd)
SDK=${ANDROID_HOME:-$HOME/Android/Sdk}
JAVA=${JAVA_HOME:-/usr/lib/jvm/java-27-openjdk}
CLI_JAVA=/usr/lib/jvm/java-21-openjdk # the SDK's android CLI needs Java 21; Gradle and avdmanager run on $JAVA
OUT=$REPO/watch/build/shots
PH=http://10.0.2.2:8080
PHONE_IMG='system-images;android-36;google_apis;x86_64'
WATCH_IMG='system-images;android-36;android-wear-signed;x86_64'
PHONE_APK=$REPO/watch/phone/build/outputs/apk/debug/phone-debug.apk
WATCH_APK=$REPO/watch/app/build/outputs/apk/debug/app-debug.apk

die() { echo "emulators.sh: $*" >&2; exit 1; }
adb() { "$SDK/platform-tools/adb" "$@"; }
adb_p() { adb -s emulator-5554 "$@"; }
adb_w() { adb -s emulator-5556 "$@"; }
avdmanager() { JAVA_HOME=$JAVA "$SDK/cmdline-tools/latest/bin/avdmanager" "$@"; }
running() { adb devices | grep -qE '^emulator-555[46]\s'; }

need() {
    [[ -r /dev/kvm && -w /dev/kvm ]] || die "/dev/kvm missing or not accessible. Inside the Claude Code sandbox it is \
hidden: run this outside the sandbox. Otherwise add yourself to the kvm group (sudo usermod -aG kvm \$USER)."
    [[ -x $SDK/emulator/emulator ]] || die "no emulator in $SDK. Install it: \
JAVA_HOME=$CLI_JAVA $SDK/cmdline-tools/latest/bin/android sdk install emulator"
    local img
    for img in "$PHONE_IMG" "$WATCH_IMG"; do
        [[ -d $SDK/${img//;//} ]] || die "system image $img missing. Install it: \
JAVA_HOME=$CLI_JAVA $SDK/cmdline-tools/latest/bin/android sdk install '$img'"
    done
    command -v montage > /dev/null || die "ImageMagick's montage is missing (contact sheets). Install ImageMagick \
(Arch: sudo pacman -S imagemagick)."
}

avds() {
    local have
    have=$(avdmanager list avd -c)
    grep -qx watchman_phone <<<"$have" || echo no | avdmanager create avd -n watchman_phone -k "$PHONE_IMG" -d pixel_9
    grep -qx watchman_watch <<<"$have" || echo no | avdmanager create avd -n watchman_watch -k "$WATCH_IMG" -d wearos_large_round
}

build() {
    running && die "an emulator is up: never run Gradle while they're up (memory). Run: scripts/emulators.sh down"
    # --stop frees the daemon's ~2 GB before the emulators boot.
    (cd "$REPO/watch" && ANDROID_HOME=$SDK JAVA_HOME=$JAVA ./gradlew assembleDebug -PserverUrl=$PH -PhomeUrl=$PH \
        && ./gradlew --stop)
}

boot() { # NAME PORT
    local log=$REPO/watch/build/emulator-$1.log
    mkdir -p "$REPO/watch/build"
    setsid nohup "$SDK/emulator/emulator" -avd "$1" -port "$2" -no-window -no-audio -no-boot-anim \
        -gpu swiftshader_indirect -no-snapshot > "$log" 2>&1 < /dev/null &
    # Short polls, not one long wait-for-device: the emulator runs its own adb (often /usr/bin/adb), which can
    # restart the server and leave a single long wait hanging after the device is back.
    local i
    for i in $(seq 150); do
        if [[ $(timeout 10 "$SDK/platform-tools/adb" -s "emulator-$2" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r') == 1 ]]; then
            echo "$1 up on emulator-$2"
            return
        fi
        sleep 2
    done
    die "$1 did not boot in 5 min; see $log"
}

install() {
    [[ -f $PHONE_APK && -f $WATCH_APK ]] || die "APKs missing. Run: scripts/emulators.sh down, then up"
    running || die "no emulator is up. Run: scripts/emulators.sh up"
    adb_p install -r "$PHONE_APK"
    adb_w install -r "$WATCH_APK"
    adb_w shell pm grant watchman.ping android.permission.RECORD_AUDIO
    adb_w shell pm grant watchman.ping android.permission.POST_NOTIFICATIONS
}

shot() { # SERIAL-FUNCTION COMPONENT EXTRA VALUE FILE WAIT
    "$1" shell am force-stop watchman.ping
    "$1" shell am start -W -n "$2" --es "$3" "$4" > /dev/null
    sleep "$6"
    "$1" exec-out screencap -p > "$5"
}

shots() {
    install
    mkdir -p "$OUT"
    rm -f "$OUT"/*.png
    local s
    # Warm-up: right after a cold boot Wear OS shows its own welcome overlays for a few seconds.
    shot adb_w watchman.ping/.MainActivity state ready /dev/null 10
    for s in ready askmic listening thinking fetching speaking answer message problem silence micdenied connection; do
        shot adb_w watchman.ping/.MainActivity state "$s" "$OUT/watch-$s.png" 2
    done
    adb_p shell pm clear watchman.ping > /dev/null # so setup is the real first run
    for s in setup home assistant connection; do
        shot adb_p watchman.ping/watchman.phone.MainActivity screen "$s" "$OUT/phone-$s.png" 3
    done
    montage "$OUT"/watch-*.png -tile 4x -geometry +8+8 -background '#160B0C' "$OUT/watch-sheet.png"
    montage "$OUT"/phone-*.png -tile 4x -geometry 540x+8+8 -background '#160B0C' "$OUT/phone-sheet.png"
    ls "$OUT"/*.png
}

case ${1:-} in
    up) need; avds; build; boot watchman_phone 5554; boot watchman_watch 5556 ;;
    install) install ;;
    shots) need; shots ;;
    down) adb_p emu kill || true; adb_w emu kill || true ;;
    *) echo "usage: scripts/emulators.sh up|install|shots|down" >&2; exit 2 ;;
esac
