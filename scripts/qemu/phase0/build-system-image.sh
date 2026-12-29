#!/usr/bin/env bash
# 构建 Phase 1 持久系统盘 system.ext4。
# 内容：Alpine 3.25.1 minirootfs + OpenRC + 基础工具 + wmb-agent + guest 启动脚本。
# 进程 1 的 initramfs 只负责挂盘，随后 switch_root 到本系统盘。
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ALPINE_VERSION="${ALPINE_VERSION:-3.25.1}"
OUT_DIR="${OUT_DIR:-$SCRIPT_DIR/build/phase1}"
WORK="${WORK:-/tmp/wmb-phase0}"
MINI="$WORK/alpine/alpine-minirootfs-${ALPINE_VERSION}-aarch64.tar.gz"
ROOT="$WORK/system-root"
IMG="$OUT_DIR/system.ext4"
SYSTEM_SIZE_MB="${SYSTEM_SIZE_MB:-512}"
IMAGE_VERSION="${IMAGE_VERSION:-phase1-1}"
APK_TOOLS_STATIC_VERSION="${APK_TOOLS_STATIC_VERSION:-3.0.15-r0}"

mkdir -p "$WORK/alpine" "$OUT_DIR"
if [ ! -f "$MINI" ]; then
  curl -fL "https://dl-cdn.alpinelinux.org/alpine/v$(printf '%s' "$ALPINE_VERSION" | cut -d. -f1,2)/releases/aarch64/alpine-minirootfs-${ALPINE_VERSION}-aarch64.tar.gz" -o "$MINI"
fi

# 宿主为 x86_64 时，用 Alpine 官方 x86 apk-tools-static 跨架构安装 aarch64 包；
# --no-scripts 跳过无法在 x86 上执行的 aarch64 维护脚本（本镜像所需包脚本只做旧版迁移）。
APK_STATIC="$WORK/apk-tools-static/sbin/apk.static"
if [ ! -x "$APK_STATIC" ]; then
  mkdir -p "$WORK/apk-tools-static"
  curl -fsSL "https://dl-cdn.alpinelinux.org/alpine/v$(printf '%s' "$ALPINE_VERSION" | cut -d. -f1,2)/main/x86_64/apk-tools-static-${APK_TOOLS_STATIC_VERSION}.apk" \
    -o "$WORK/apk-tools-static.apk"
  python3 - "$WORK/apk-tools-static.apk" "$WORK/apk-tools-static" <<'PY'
import gzip, io, os, sys, tarfile
apk, out = sys.argv[1], sys.argv[2]
data = gzip.decompress(open(apk, "rb").read())
tf = tarfile.open(fileobj=io.BytesIO(data))
for m in tf.getmembers():
    norm = os.path.normpath(m.name.lstrip("./"))
    if norm.startswith("..") or os.path.isabs(norm):
        continue
    dest = os.path.join(out, norm)
    if m.isdir():
        os.makedirs(dest, exist_ok=True)
    elif m.isfile():
        os.makedirs(os.path.dirname(dest), exist_ok=True)
        with open(dest, "wb") as f:
            f.write(tf.extractfile(m).read())
        os.chmod(dest, 0o755)
PY
fi
if [ ! -x "$APK_STATIC" ]; then
  echo "apk.static 不可用：$APK_STATIC" >&2
  exit 1
fi

rm -rf "$ROOT" && mkdir -p "$ROOT"
tar xzf "$MINI" -C "$ROOT"

"$APK_STATIC" --root "$ROOT" --arch aarch64 \
  --keys-dir "$ROOT/etc/apk/keys" \
  --repositories-file "$ROOT/etc/apk/repositories" \
  --no-cache --no-scripts --no-chown -U add \
  openrc e2fsprogs e2fsprogs-extra bash ca-certificates-bundle curl tzdata

GO_BIN="${GO_BIN:-$(command -v go || true)}"
[ -n "$GO_BIN" ] || GO_BIN=/opt/go/bin/go
(
  cd "$SCRIPT_DIR/guest-agent"
  CGO_ENABLED=0 GOOS=linux GOARCH=arm64 "$GO_BIN" build -trimpath -ldflags='-s -w' -o "$WORK/wmb-agent" main.go
)

# 覆盖 guest 初始化脚本、OpenRC 服务与 agent
cp -a "$SCRIPT_DIR/guest-rootfs/." "$ROOT/"
install -m 0755 "$WORK/wmb-agent" "$ROOT/usr/local/bin/wmb-agent"
chmod 0755 "$ROOT/usr/local/sbin/wmb-guest-setup" \
  "$ROOT/usr/local/sbin/wmb-data-layout" \
  "$ROOT/usr/local/sbin/wmb-fast-boot" \
  "$ROOT/usr/local/sbin/wmb-clean-shutdown" \
  "$ROOT/usr/local/sbin/wmb-wait-openrc" \
  "$ROOT/usr/local/sbin/rc-service" \
  "$ROOT/etc/init.d/wmb-guest" "$ROOT/etc/init.d/wmb-agent"
test -f "$ROOT/etc/inittab" && grep -q wmb-fast-boot "$ROOT/etc/inittab" || {
  echo "system 镜像缺少接入 wmb-fast-boot 的 /etc/inittab" >&2
  exit 1
}
printf 'image=%s\nalpine=%s\nagent=1\ndataFormat=1\n' "$IMAGE_VERSION" "$ALPINE_VERSION" > "$ROOT/etc/wizard-vm-release"

# OpenRC runlevels：保留最小启动链；网络与挂载标记由 wmb-guest 幂等完成。
for level in sysinit boot default shutdown; do
  mkdir -p "$ROOT/etc/runlevels/$level"
done
enable_service() {
  local level="$1" svc="$2"
  if [ ! -x "$ROOT/etc/init.d/$svc" ]; then
    echo "缺少 OpenRC 服务脚本：$svc" >&2
    exit 1
  fi
  ln -sf "/etc/init.d/$svc" "$ROOT/etc/runlevels/$level/$svc"
}
for svc in devfs dmesg procfs sysfs; do enable_service sysinit "$svc"; done
for svc in bootmisc hostname sysctl seedrng; do enable_service boot "$svc"; done
# 快启由 /etc/inittab 的 wmb-fast-boot 同步拉起 agent，并把 OpenRC 放后台补全；
# 不再把 wmb-guest / wmb-agent 放进 default runlevel，避免后台 OpenRC 重复启动。
for old_svc in wmb-guest wmb-agent; do
  rm -f "$ROOT/etc/runlevels/default/$old_svc" "$ROOT/etc/runlevels/boot/$old_svc" "$ROOT/etc/runlevels/sysinit/$old_svc"
done

rm -f "$IMG"
# -d 直接把目录树写入 ext4；未写入块保持稀疏，后续由宿主稀疏复制到 App 私有目录。
# 非 root 构建机上如有 proot + Alpine x86 rootfs，可用 WMB_PROOT_BIN/WMB_PROOT_ROOTFS/WMB_PROOT_LIB
# 以虚拟 root 身份 mke2fs，使镜像内文件 uid/gid 统一为 0:0。
if [ "$(id -u)" != "0" ] && [ -n "${WMB_PROOT_BIN:-}" ] && [ -d "${WMB_PROOT_ROOTFS:-}" ] && [ -x "${WMB_PROOT_ROOTFS}/sbin/mke2fs" ]; then
  LD_LIBRARY_PATH="${WMB_PROOT_LIB:-}" "$WMB_PROOT_BIN" -0 -r "$WMB_PROOT_ROOTFS" \
    -b /proc -b /dev -b /sys -b "$ROOT:/sysroot-src" -b "$(dirname "$IMG"):/out" -w / \
    /sbin/mke2fs -q -t ext4 -F -L wmb-system -d /sysroot-src "/out/$(basename "$IMG")" "${SYSTEM_SIZE_MB}M"
else
  mke2fs -q -t ext4 -F -L wmb-system -d "$ROOT" "$IMG" "${SYSTEM_SIZE_MB}M"
fi
echo "system 镜像产物：$IMG（${SYSTEM_SIZE_MB}MB 逻辑大小，版本 $IMAGE_VERSION）"
du -h "$IMG"