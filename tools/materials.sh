#!/usr/bin/env bash
# Compiles launcher/materials/*.mat into the app's assets. Needs matc from the Filament release
# that matches launcher/app/build.gradle (1.70.0): put it in dump/filament-1.70.0 or set MATC.
set -euo pipefail
cd "$(dirname "$0")/.."
matc=${MATC:-dump/filament-1.70.0/filament/bin/matc}
for source in launcher/materials/*.mat; do
  "$matc" -a opengl -p mobile -O -o "launcher/app/src/main/assets/mat/$(basename "$source" .mat).filamat" "$source"
done
