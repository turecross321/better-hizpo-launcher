#!/usr/bin/env bash
# Syncs private build/benchmark assets (3D car .glb models + 40-tile MVT benchmark corpus)
# between this workspace and a private Git repo so the main repo can stay public.
#
# Usage:
#   ./tools/sync-assets.sh pull   (default) clone/pull private assets into this checkout
#   ./tools/sync-assets.sh push   copy local private assets into the private repo and push
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
REPO_URL="${HIZPO_ASSETS_REPO:-git@github.com:turecross321/hizpo-private-assets.git}"
CACHE_DIR="${HIZPO_ASSETS_CACHE:-$HOME/.cache/hizpo-private-assets}"
CMD="${1:-pull}"

ensure_repo() {
  if [ -d "$CACHE_DIR/.git" ]; then
    git -C "$CACHE_DIR" fetch origin --quiet || true
    git -C "$CACHE_DIR" pull --ff-only --quiet || true
  else
    mkdir -p "$(dirname "$CACHE_DIR")"
    git clone "$REPO_URL" "$CACHE_DIR"
  fi
}

case "$CMD" in
  pull)
    ensure_repo
    mkdir -p "$ROOT/launcher/app/src/main/assets/model" "$ROOT/dump/maptiles"
    if [ -d "$CACHE_DIR/model" ]; then
      rsync -av "$CACHE_DIR/model/" "$ROOT/launcher/app/src/main/assets/model/"
    fi
    if [ -d "$CACHE_DIR/maptiles" ]; then
      rsync -av "$CACHE_DIR/maptiles/" "$ROOT/dump/maptiles/"
    fi
    if [ -d "$CACHE_DIR/vagvakt" ]; then
      mkdir -p "$ROOT/launcher/app/src/vagvakt"
      rsync -av "$CACHE_DIR/vagvakt/" "$ROOT/launcher/app/src/vagvakt/"
    fi
    echo "Private assets synced into $ROOT"
    ;;
  push)
    ensure_repo
    mkdir -p "$CACHE_DIR/model" "$CACHE_DIR/maptiles"
    rsync -av --delete "$ROOT/launcher/app/src/main/assets/model/" "$CACHE_DIR/model/"
    if [ -d "$ROOT/dump/maptiles" ]; then
      rsync -av --delete "$ROOT/dump/maptiles/" "$CACHE_DIR/maptiles/"
    fi
    if [ -d "$ROOT/launcher/app/src/vagvakt" ]; then
      mkdir -p "$CACHE_DIR/vagvakt"
      rsync -av --delete "$ROOT/launcher/app/src/vagvakt/" "$CACHE_DIR/vagvakt/"
    fi
    cd "$CACHE_DIR"
    git add -A
    if git diff --cached --quiet; then
      echo "No private asset changes to push."
    else
      git commit -m "Sync private assets ($(hostname -s), $(date -u +%Y-%m-%d))"
      git push -u origin HEAD
    fi
    ;;
  *)
    echo "Usage: $0 pull | push" >&2
    exit 2
    ;;
esac
