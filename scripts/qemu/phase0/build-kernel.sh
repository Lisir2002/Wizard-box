#!/usr/bin/env bash
# 构建 Phase 0 最小 AArch64 内核（直接内核启动 + virtio/9p/ext4 内建）。
# 依赖：Linux 7.3 源码、Android NDK clang/ld.lld、flex/bison/bc、gzip。
# 用法：ANDROID_NDK_HOME=... LINUX_SRC=/path/to/linux-7.3 OUT_DIR=build/phase0 bash scripts/qemu/phase0/build-kernel.sh
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
KERNEL_VERSION="${KERNEL_VERSION:-7.3}"
LINUX_SRC="${LINUX_SRC:-}"
OUT_DIR="${OUT_DIR:-build/phase0}"
ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-${ANDROID_HOME:-$HOME/Android/Sdk}/ndk/27.0.12077973}"

if [ -z "$LINUX_SRC" ]; then
  mkdir -p /tmp/wmb-phase0/src
  LINUX_SRC="/tmp/wmb-phase0/src/linux-${KERNEL_VERSION}"
  if [ ! -d "$LINUX_SRC" ]; then
    curl -fL "https://cdn.kernel.org/pub/linux/kernel/v${KERNEL_VERSION%%.*}.x/linux-${KERNEL_VERSION}.tar.xz" -o "/tmp/linux-${KERNEL_VERSION}.tar.xz"
    tar xf "/tmp/linux-${KERNEL_VERSION}.tar.xz" -C "/tmp/wmb-phase0/src"
  fi
fi
[ -d "$LINUX_SRC" ] || { echo "LINUX_SRC 不存在：$LINUX_SRC" >&2; exit 1; }
[ -d "$ANDROID_NDK_HOME" ] || { echo "NDK 不存在：$ANDROID_NDK_HOME" >&2; exit 1; }
for tool in flex bison bc; do
  command -v "$tool" >/dev/null || { echo "缺少构建工具：$tool" >&2; exit 1; }
done

export PATH="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin:$PATH"
mkdir -p "$OUT_DIR"
cd "$LINUX_SRC"
make LLVM=1 ARCH=arm64 defconfig
./scripts/kconfig/merge_config.sh -m .config "$SCRIPT_DIR/qemu_kernel.config"
make LLVM=1 ARCH=arm64 olddefconfig
make LLVM=1 ARCH=arm64 -j"${JOBS:-$(nproc 2>/dev/null || echo 2)}" Image
# gzip -1 解压速度远快于 -9，内核映像仅增大很小比例，直接缩短 guest 启动阶段。
gzip -1 -c arch/arm64/boot/Image > "$OUT_DIR/vmlinuz"
echo "内核产物：$OUT_DIR/vmlinuz"
