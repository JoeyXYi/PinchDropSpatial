#!/usr/bin/env bash
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
apk="${1:-$root/app/build/outputs/apk/debug/app-debug.apk}"
exec python3 "$root/tools/verify-device.py" rehearsal --rounds 1 --apk "$apk"
