#!/usr/bin/env bash
# 构建 Phase 0 最小 initramfs（Alpine minirootfs + 静态 Go Guest Agent 原型）。
# 依赖：go、tar、gzip、cpio、curl。
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ALPINE_VERSION="${ALPINE_VERSION:-3.25.1}"
OUT_DIR="${OUT_DIR:-build/phase0}"
WORK="${WORK:-/tmp/wmb-phase0}"
MINI="$WORK/alpine/alpine-minirootfs-${ALPINE_VERSION}-aarch64.tar.gz"
ROOT="$WORK/initramfs"

mkdir -p "$WORK/alpine" "$OUT_DIR"
if [ ! -f "$MINI" ]; then
  curl -fL "https://dl-cdn.alpinelinux.org/alpine/v$(printf '%s' "$ALPINE_VERSION" | cut -d. -f1,2)/releases/aarch64/alpine-minirootfs-${ALPINE_VERSION}-aarch64.tar.gz" -o "$MINI"
fi
rm -rf "$ROOT" && mkdir -p "$ROOT"
tar xzf "$MINI" -C "$ROOT"

(
  cd "$SCRIPT_DIR/guest-agent"
  CGO_ENABLED=0 GOOS=linux GOARCH=arm64 go build -trimpath -ldflags='-s -w' -o "$WORK/wmb-agent" main.go
)
install -m 0755 "$WORK/wmb-agent" "$ROOT/usr/local/bin/wmb-agent"
install -m 0755 "$SCRIPT_DIR/init" "$ROOT/init"
printf 'image=phase0\n' > "$ROOT/etc/wizard-vm-release"

(
  cd "$ROOT"
  find . -print0 | sort -z | cpio --null -o -H newc 2>/dev/null | gzip -9 > "$OUT_DIR/initramfs.cpio.gz"
)
echo "initramfs 产物：$OUT_DIR/initramfs.cpio.gz"
