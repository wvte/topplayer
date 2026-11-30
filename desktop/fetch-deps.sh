#!/usr/bin/env bash
# Downloads the libraries of the desktop app from Maven Central into lib/<os>/. Usage: fetch-deps.sh linux|win
set -euo pipefail
OS="${1:-linux}"
HERE="$(cd "$(dirname "$0")" && pwd)"
OUT="$HERE/lib/$OS"
mkdir -p "$OUT"
grep -v '^#' "$HERE/deps.txt" | grep -v '^\s*$' | while IFS=: read -r g a v c; do
  c="${c//\{os\}/$OS}"
  f="$a-$v${c:+-$c}.jar"
  [ -s "$OUT/$f" ] && continue
  url="https://repo1.maven.org/maven2/${g//.//}/$a/$v/$f"
  curl -fsSL --retry 3 -o "$OUT/$f" "$url" || { echo "failed: $url"; exit 1; }
done
ls "$OUT"
