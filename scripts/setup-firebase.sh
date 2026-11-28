#!/usr/bin/env bash
# One-time Firebase Cloud Messaging setup for watchman, run with YOUR gcloud login.
# Creates a project, adds Firebase + the Android app, writes google-services.json
# and a send-only service-account key to ~/.config/watchman/fcm-sa.json.
set -euo pipefail

# Reuse an existing "watchman" project unless one is named, so re-runs don't make new ones.
P="${1:-$(gcloud projects list --filter=name:watchman --format='value(projectId)' --sort-by=createTime | head -1)}"
P="${P:-watchman-$(openssl rand -hex 3)}"
API=https://firebase.googleapis.com/v1beta1
REPO="$(cd "$(dirname "$0")/.." && pwd)"
SA="watchman-fcm@$P.iam.gserviceaccount.com"

echo "gcloud account: $(gcloud config get-value account 2>/dev/null)  project: $P"
gcloud projects describe "$P" >/dev/null 2>&1 || gcloud projects create "$P" --name=watchman
gcloud services enable firebase.googleapis.com fcm.googleapis.com --project="$P"

T="$(gcloud auth print-access-token)"
H=(-H "Authorization: Bearer $T" -H "x-goog-user-project: $P" -H "Content-Type: application/json")

# Add Firebase (fails harmlessly with 409 if already added; on a ToS error, open
# console.firebase.google.com once, accept the terms, and re-run with: $0 $P)
curl -sS -X POST "${H[@]}" "$API/projects/$P:addFirebase" -d '{}'; echo
sleep 20

LIST="$(curl -sS "${H[@]}" "$API/projects/$P/androidApps")"
echo "$LIST" | jq -e '.error' >/dev/null 2>&1 && { echo "$LIST"; exit 1; }
APP="$(echo "$LIST" | jq -r '.apps[]? | select(.packageName=="watchman.ping") | .appId' | head -1)"
if [ -z "$APP" ]; then
  curl -sS --fail-with-body -X POST "${H[@]}" "$API/projects/$P/androidApps" \
    -d '{"packageName":"watchman.ping","displayName":"Watchman"}' >/dev/null
  sleep 15
  APP="$(curl -sS --fail-with-body "${H[@]}" "$API/projects/$P/androidApps" | jq -r '.apps[] | select(.packageName=="watchman.ping") | .appId' | head -1)"
fi
curl -sS --fail-with-body "${H[@]}" "$API/projects/$P/androidApps/$APP/config" \
  | jq -r .configFileContents | base64 -d > "$REPO/watch/app/google-services.json"

gcloud iam service-accounts describe "$SA" --project="$P" >/dev/null 2>&1 \
  || gcloud iam service-accounts create watchman-fcm --project="$P" --display-name="watchman push sender"
gcloud projects add-iam-policy-binding "$P" --member="serviceAccount:$SA" \
  --role=roles/firebasecloudmessaging.admin --condition=None >/dev/null

mkdir -p ~/.config/watchman && chmod 700 ~/.config/watchman
[ -f ~/.config/watchman/fcm-sa.json ] || {
  gcloud iam service-accounts keys create ~/.config/watchman/fcm-sa.json --iam-account="$SA"
  chmod 600 ~/.config/watchman/fcm-sa.json
}
echo "done: project $P, app $APP"
echo "  $REPO/watch/app/google-services.json"
echo "  ~/.config/watchman/fcm-sa.json"
