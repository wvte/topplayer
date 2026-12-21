#!/usr/bin/env bash
# Builds the desktop app (Windows; Linux and macOS for testing) into out/app:
#   topplayer.jar   the TV's Java core + the desktop window and VLC player (+ small stand-ins for Android's classes)
#   lib/            JavaFX, VLC for Java (vlcj), SQLite, JSON, XML
#   ui/             the same interface as the TV, told it runs on a computer (window.__TP_WIN)
# Usage: build.sh [linux|win|mac]   (VERSION=1.0.0 build.sh win)
set -euo pipefail
OS="${1:-linux}"
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(dirname "$HERE")"
OUT="$HERE/out"
# the TV's Java code and the built interface: in the source tree (app/), or copied next to this script (core/)
if [ -d "$HERE/core/java" ]; then JAVA_SRC="$HERE/core/java"; ASSETS="$HERE/core/assets"; else JAVA_SRC="$ROOT/app/java"; ASSETS="$ROOT/app/assets"; fi
PY="$(command -v python3 || command -v python)"
# 1.0 in the VERSION file; the build machine adds its build number (1.0.12), a local build is 1.0.0
VERSION="${VERSION:-$(cat "$HERE/VERSION").0}"
CODE="${CODE:-1}"

"$HERE/fetch-deps.sh" "$OS" > /dev/null
rm -rf "$OUT/classes" "$OUT/app" "$OUT/gen"
mkdir -p "$OUT/classes" "$OUT/app/lib" "$OUT/gen/com/topplayer/tv"

cat > "$OUT/gen/com/topplayer/tv/BuildInfo.java" <<JAVA
package com.topplayer.tv;
final class BuildInfo { static final String VERSION = "$VERSION"; static final int CODE = $CODE; }
JAVA

# the TV's own sources, without the Android screen, player, installer and image resizer (the desktop has its own)
SKIP='/(MainActivity|VideoPlayer|UpdateInstaller|UpdateReceiver|ImageResizer|Power)\.java$'
{
  find "$JAVA_SRC" -name '*.java' | grep -Ev "$SKIP"
  find "$HERE/shim" "$HERE/src" -name '*.java'
  echo "$OUT/gen/com/topplayer/tv/BuildInfo.java"
} > "$OUT/sources.txt"

CLASSES="$OUT/classes"; SOURCES="$OUT/sources.txt"
if command -v cygpath > /dev/null 2>&1; then
  # Git Bash on Windows: javac wants Windows paths, also inside the list of sources
  cygpath -w -f "$OUT/sources.txt" > "$OUT/sources-win.txt"
  SOURCES="$(cygpath -w "$OUT/sources-win.txt")"; CLASSES="$(cygpath -w "$OUT/classes")"
  CP="$(for j in "$HERE/lib/$OS"/*.jar; do cygpath -w "$j"; done | tr '\n' ';')"
else
  CP="$(ls "$HERE/lib/$OS"/*.jar | tr '\n' ':')"
fi
javac --release 21 -encoding UTF-8 -nowarn -d "$CLASSES" -cp "$CP" "@$SOURCES" 2>&1 | grep -v "^Note:" || true
[ -f "$OUT/classes/com/topplayer/tv/Main.class" ] || { echo "compile failed"; exit 1; }

printf 'Main-Class: com.topplayer.tv.Main\nClass-Path: %s\n' \
  "$(cd "$HERE/lib/$OS" && ls *.jar | sed 's|^|lib/|' | tr '\n' ' ')" > "$OUT/manifest.txt"
jar --create --file "$OUT/app/topplayer.jar" --manifest "$OUT/manifest.txt" -C "$OUT/classes" .
cp "$HERE/lib/$OS"/*.jar "$OUT/app/lib/"

# the interface: the TV build, plus the flag that it runs on a computer
mkdir -p "$OUT/app/ui"
cp -R "$ASSETS/ui/." "$OUT/app/ui/"
# the web view on Windows reads TrueType, not woff2: the same Figtree faces as .ttf, listed after the woff2 ones
cp "$HERE/fonts/"*.ttf "$OUT/app/ui/fonts/"
"$PY" - "$OUT/app/ui" <<'PY'
import re, sys
d = sys.argv[1]
p = d + '/index.html'
s = open(p, encoding='utf-8').read()
s = s.replace('<link rel="stylesheet"', '<script>window.__TP_WIN = true;</script>\n<link rel="stylesheet"', 1)
open(p, 'w', encoding='utf-8').write(s)
p = d + '/app.css'
s = open(p, encoding='utf-8').read()
s, n = re.subn(r'url\((fonts/figtree-[a-z-]+-\d+)\.woff2\) format\(["\']woff2["\']\)', r'url(\1.woff2) format("woff2"),url(\1.ttf) format("truetype")', s)
open(p, 'w', encoding='utf-8').write(s)
print('fonts:', n)
PY
# the test playlist: its pictures come with the interface (the TV serves them from its own address)
mkdir -p "$OUT/app/assets" "$OUT/app/ui/demo"
cp -R "$ASSETS/demo/." "$OUT/app/ui/demo/"
sed 's|https://app.topplayer.local/demo/|demo/|g' "$ASSETS/demo.m3u" > "$OUT/app/assets/demo.m3u"
mkdir -p "$OUT/app/icons"
cp "$HERE/icons/"*.png "$OUT/app/icons/" 2>/dev/null || true
echo "built $VERSION for $OS: $(du -sh "$OUT/app" | cut -f1)"
