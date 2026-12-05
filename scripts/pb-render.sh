#!/usr/bin/env bash
# Run org.iqe.pb.PbRender (render / --bench / --list / --jobs) without a Maven build:
# compiles just the pure-Java org.iqe.pb package into target/pb-classes when a
# source is newer, then runs it. All arguments go to PbRender (try --help).
set -euo pipefail
repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
out="$repo/target/pb-classes"
src="$repo/src/main/java/org/iqe/pb"
cp="$repo/vendor/glxstudio.jar"
zip="$repo/src/main/resources/pixelblaze/vm/library.zip"
stamp="$out/.stamp"
if [ ! -f "$stamp" ] || [ -n "$(find "$src" "$zip" -newer "$stamp" -print -quit)" ]; then
  mkdir -p "$out/pixelblaze/vm"
  javac -nowarn -cp "$cp" -d "$out" "$src"/*.java
  cp "$zip" "$out/pixelblaze/vm/library.zip"
  touch "$stamp"
fi
exec java -cp "$out:$cp" org.iqe.pb.PbRender "$@"
