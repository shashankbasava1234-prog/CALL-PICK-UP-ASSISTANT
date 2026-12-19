#!/usr/bin/env bash
# Downloads the small offline English speech model (about 40 MB) into the app's assets.
set -euo pipefail
cd "$(dirname "$0")/.."
DEST=app/src/main/assets/model-en-us
if [ -f "$DEST/README" ] || [ -d "$DEST/am" ]; then
  echo "Model already present in $DEST"; exit 0
fi
TMP=$(mktemp -d)
curl -fsSL -o "$TMP/model.zip" https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip
unzip -q "$TMP/model.zip" -d "$TMP"
mkdir -p "$(dirname "$DEST")"
rm -rf "$DEST"
mv "$TMP/vosk-model-small-en-us-0.15" "$DEST"
rm -rf "$TMP"
echo "Model ready in $DEST"
