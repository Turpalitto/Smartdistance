#!/usr/bin/env bash
# Run from a checkout with the Android SDK, Gradle and Node dependencies installed.
set -euo pipefail
cd "$(dirname "$0")/.."
node --test tests/*.test.mjs infra/*.test.mjs android/signaling-server/*.test.js
npx --no-install tsc --noEmit
npm run build
check_dir=$(mktemp -d)
trap 'rm -rf -- "$check_dir"' EXIT
VITE_SELF_HOSTED=1 npm run build -- --outDir "$check_dir"
(cd android && gradle :app:testDebugUnitTest :app:assembleDebug)
python3 tests/apk_pages.py android/app/build/outputs/apk/debug/app-debug.apk
