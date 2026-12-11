#!/bin/bash
# Builds KevinTV.apk for the Fire TV Stick.
#   ./build.sh [path to the Kevin TV web app folder]     (default: ~/Downloads/KevinTV 2)
# Takes the catalog (data/catalog.json.gz) and the provider login (config.json) from that folder.
set -euo pipefail
cd "$(dirname "$0")"
source .toolchain/env.sh
WEB="${1:-${KEVINTV_WEB:-$HOME/Downloads/KevinTV 2}}"
ASSETS=app/src/main/assets

if [ ! -f "$WEB/data/catalog.json.gz" ]; then echo "No catalog at $WEB/data/catalog.json.gz"; exit 1; fi
if [ ! -f $ASSETS/catalog.db ] || [ "$WEB/data/catalog.json.gz" -nt $ASSETS/catalog.db ]; then
  python3 tools/build_catalog.py "$WEB/data/catalog.json.gz" $ASSETS/catalog.db
fi
if [ -f "$WEB/config.json" ]; then
  cp "$WEB/config.json" $ASSETS/default_config.json
  echo "Baking in the provider login from config.json (don't share the APK)."
else
  rm -f $ASSETS/default_config.json
  echo "No config.json found: the app will ask for the provider link on first start."
fi

gradle --console=plain -q :app:assembleRelease
cp app/build/outputs/apk/release/app-release.apk KevinTV.apk
echo "Built $(pwd)/KevinTV.apk ($(du -h KevinTV.apk | cut -f1 | tr -d ' '))"
