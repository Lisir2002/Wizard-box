#!/usr/bin/env bash
# 将已构建的 Phase 0 产物装入 App 工程，供本地 make release APK 使用。
# 生成物体积较大，不提交到 git（见 .gitignore）；正式 Phase 1 会改为可下载/可更新镜像包。
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../.." && pwd)"
BUILD_ROOT="${BUILD_ROOT:-/tmp/wmb-phase0}"
ASSET_DIR="$REPO_ROOT/app/src/main/assets/qemu/phase0"
JNI_DIR="$REPO_ROOT/app/src/main/jniLibs/arm64-v8a"

mkdir -p "$ASSET_DIR" "$JNI_DIR"
cp "$BUILD_ROOT/out/vmlinuz" "$ASSET_DIR/vmlinuz"
cp "$BUILD_ROOT/out/initramfs.cpio.gz" "$ASSET_DIR/initramfs.cpio"
if [ -f "$BUILD_ROOT/out/system.ext4" ]; then
  cp "$BUILD_ROOT/out/system.ext4" "$ASSET_DIR/system.ext4"
else
  echo "缺少持久系统盘产物 $BUILD_ROOT/out/system.ext4；请先运行 build-system-image.sh" >&2
  exit 1
fi
cp "$BUILD_ROOT/qemu-android-out/libqemu-system-aarch64.so" "$JNI_DIR/libqemu-system-aarch64.so"
cp "$BUILD_ROOT/qemu-android-out/libslirp.so" "$JNI_DIR/libslirp.so"

TMP_ROOT="$(mktemp -d)"
trap 'rm -rf "$TMP_ROOT"' EXIT
printf 'phase0\n' > "$TMP_ROOT/.wmb-data"

truncate -s 32M "$ASSET_DIR/data.ext4"
mke2fs -q -t ext4 -F -L wmb-data -d "$TMP_ROOT" "$ASSET_DIR/data.ext4"

ls -lh "$ASSET_DIR" "$JNI_DIR/libqemu-system-aarch64.so" "$JNI_DIR/libslirp.so"
