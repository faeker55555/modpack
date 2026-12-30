#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"

echo "== Building mods/bootstrapper =="
(cd "$ROOT/mods/bootstrapper" && ./gradlew --console=plain build)

echo "== Building mods/neoforge_pt =="
(cd "$ROOT/mods/neoforge_pt" && ./gradlew --console=plain build)

echo "== Verifying pack/manifest.json =="
python3 "$ROOT/scripts/verify_manifest.py"

echo "== Artifacts =="
sha256sum \
  "$ROOT/mods/bootstrapper/build/libs/faekpack-bootstrapper-0.1.0.jar" \
  "$ROOT/mods/neoforge_pt/build/libs/texelrt-0.1.0.jar"
