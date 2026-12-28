#!/usr/bin/env bash
# 构建 Phase 1 initramfs（Alpine minirootfs + 静态 Go Guest Agent 正式版）。
# 依赖：go、tar、gzip、cpio、curl。
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ALPINE_VERSION="${ALPINE_VERSION:-3.25.1}"
OUT_DIR="${OUT_DIR:-$SCRIPT_DIR/build/phase1}"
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

# e2fsprogs 运行库与 resize2fs：用于首次启动时把数据盘 ext4 扩展到宿主稀疏文件大小
APK_CACHE="$WORK/apk"
mkdir -p "$APK_CACHE"
fetch_alpine_apk() {
  local name="$1" ver="$2"
  local file="$APK_CACHE/$name-$ver.apk"
  if [ ! -s "$file" ]; then
    curl -fsSL "https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/$name-$ver.apk" -o "$file"
  fi
  python3 - "$file" "$ROOT" <<'PY'
import gzip, io, os, sys, tarfile
apk, root = sys.argv[1], sys.argv[2]
data = gzip.decompress(open(apk, "rb").read())
tf = tarfile.open(fileobj=io.BytesIO(data))
for m in tf.getmembers():
    if m.name.startswith(".") or m.name in ("dev", "proc", "sys", "tmp", "var"):
        continue
    norm = os.path.normpath(m.name)
    if norm.startswith("..") or os.path.isabs(norm):
        continue
    dest = os.path.join(root, norm)
    if m.isdir():
        os.makedirs(dest, exist_ok=True)
    elif m.issym():
        os.makedirs(os.path.dirname(dest), exist_ok=True)
        if os.path.lexists(dest):
            os.unlink(dest)
        os.symlink(m.linkname, dest)
    elif m.isfile():
        os.makedirs(os.path.dirname(dest), exist_ok=True)
        if os.path.lexists(dest):
            os.unlink(dest)
        with open(dest, "wb") as out:
            out.write(tf.extractfile(m).read())
        os.chmod(dest, m.mode & 0o7777)
PY
}
fetch_alpine_apk e2fsprogs-extra 1.47.4-r0
fetch_alpine_apk e2fsprogs-libs 1.47.4-r0
fetch_alpine_apk libcom_err 1.47.4-r0
fetch_alpine_apk libblkid 2.42.4-r3
fetch_alpine_apk libuuid 2.42.4-r3
fetch_alpine_apk libeconf 0.8.8-r0

install -m 0755 "$WORK/wmb-agent" "$ROOT/usr/local/bin/wmb-agent"
install -m 0755 "$SCRIPT_DIR/init" "$ROOT/init"
printf 'image=phase1-0\n' > "$ROOT/etc/wizard-vm-release"

if command -v cpio >/dev/null 2>&1; then
  (
    cd "$ROOT"
    find . -print0 | sort -z | cpio --null -o -H newc 2>/dev/null | gzip -9 > "$OUT_DIR/initramfs.cpio.gz"
  )
else
  python3 "$SCRIPT_DIR/pack_initramfs.py" "$ROOT" "$OUT_DIR/initramfs.cpio.gz"
fi
echo "initramfs 产物：$OUT_DIR/initramfs.cpio.gz"
