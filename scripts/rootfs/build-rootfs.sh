#!/usr/bin/env bash
#
# 构建可由应用直接下载的 Linux 环境 rootfs。
#
# 正式产物由 GitHub Actions 在 arm64 容器里完成：基础镜像与包版本都固定，
# Dockerfile 里会实际执行 postgres/initdb 的版本检查；导出文件系统后统一
# 归一化时间戳、属主与压缩头，生成稳定的 tar.gz、SHA-256、文件清单和清单 JSON。
#
# 本地验证可以直接传入 --from-dir 复用一份已经准备好的 rootfs 目录，走同样的
# 清单与打包流程；这样不需要本地具备 arm64 运行环境。
#
# 用法：
#   scripts/rootfs/build-rootfs.sh --version 1.0.0 --out dist
#   scripts/rootfs/build-rootfs.sh --version 1.0.0 --from-dir /path/rootfs --arch x86_64 --out dist
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ALPINE_VERSION="3.25.1"
ARCH="aarch64"
VERSION=""
OUT_DIR="dist"
FROM_DIR=""
SOURCE_DATE_EPOCH="${SOURCE_DATE_EPOCH:-1704067200}"
IMAGE_TAG=""
CONTAINER_ID=""

usage() {
  sed -n '2,18p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
}

while [ "$#" -gt 0 ]; do
  case "$1" in
    --version)
      VERSION="${2:-}"
      shift 2
      ;;
    --out)
      OUT_DIR="${2:-}"
      shift 2
      ;;
    --arch)
      ARCH="${2:-}"
      shift 2
      ;;
    --from-dir)
      FROM_DIR="${2:-}"
      shift 2
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "未知参数：$1" >&2
      usage >&2
      exit 2
      ;;
  esac
done

if [ -z "$VERSION" ]; then
  echo "必须通过 --version 指定 rootfs 版本号，例如 1.0.0" >&2
  exit 2
fi
if ! printf '%s' "$VERSION" | grep -Eq '^[0-9]+\.[0-9]+\.[0-9]+$'; then
  echo "rootfs 版本格式应为 x.y.z：$VERSION" >&2
  exit 2
fi
case "$ARCH" in
  aarch64) PLATFORM="linux/arm64"; FILE_ARCH_PATTERN='ARM aarch64' ;;
  x86_64) PLATFORM="linux/amd64"; FILE_ARCH_PATTERN='x86-64' ;;
  *)
    echo "不支持的架构：$ARCH" >&2
    exit 2
    ;;
esac

mkdir -p "$OUT_DIR"
OUT_DIR="$(cd "$OUT_DIR" && pwd)"

WORK="$(mktemp -d "${TMPDIR:-/tmp}/wizard-rootfs-build.XXXXXX")"

# 统一 rootfs 构建上下文：guest-rootfs 脚本与 ARM64 wmb-agent 一并打进同一个 rootfs 包
GO_BIN="${GO_BIN:-$(command -v go || true)}"
[ -n "$GO_BIN" ] || GO_BIN=/opt/go/bin/go
if [ ! -x "$GO_BIN" ]; then
  echo "未找到 go，无法编译 wmb-agent（可用 GO_BIN 指定）" >&2
  exit 1
fi
BUILD_CTX="$WORK/build-context"
mkdir -p "$BUILD_CTX/vm-guest/usr/local/bin"
cp "$SCRIPT_DIR/Dockerfile" "$SCRIPT_DIR/packages.txt" "$BUILD_CTX/"
cp -a "$SCRIPT_DIR/../qemu/phase0/guest-rootfs/." "$BUILD_CTX/vm-guest/"
(
  cd "$SCRIPT_DIR/../qemu/phase0/guest-agent"
  CGO_ENABLED=0 GOOS=linux GOARCH=arm64 "$GO_BIN" build \
    -trimpath -ldflags='-s -w' -o "$BUILD_CTX/vm-guest/usr/local/bin/wmb-agent" main.go
)
chmod 0755 "$BUILD_CTX/vm-guest/usr/local/bin/wmb-agent"
chmod 0755 "$BUILD_CTX/vm-guest/usr/local/sbin/wmb-guest-setup" "$BUILD_CTX/vm-guest/usr/local/sbin/wmb-data-layout" \
    "$BUILD_CTX/vm-guest/usr/local/sbin/wmb-fast-boot" "$BUILD_CTX/vm-guest/usr/local/sbin/wmb-clean-shutdown" \
    "$BUILD_CTX/vm-guest/usr/local/sbin/wmb-wait-openrc" "$BUILD_CTX/vm-guest/usr/local/sbin/rc-service"
cleanup() {
  if [ -n "$CONTAINER_ID" ]; then
    docker rm -f "$CONTAINER_ID" >/dev/null 2>&1 || true
  fi
  if [ -n "$IMAGE_TAG" ]; then
    docker image rm "$IMAGE_TAG" >/dev/null 2>&1 || true
  fi
  if [ -n "$WORK" ] && [ -d "$WORK" ]; then
    if ! rm -rf "$WORK" 2>/dev/null; then
      if command -v sudo >/dev/null 2>&1; then
        sudo -n rm -rf "$WORK" 2>/dev/null || true
      fi
    fi
  fi
}
trap cleanup EXIT

ROOTFS="$WORK/rootfs"
mkdir -p "$ROOTFS"

if [ -n "$FROM_DIR" ]; then
  [ -d "$FROM_DIR" ] || { echo "rootfs 目录不存在：$FROM_DIR" >&2; exit 1; }
  cp -a "$FROM_DIR/." "$ROOTFS/"
  cp -a "$BUILD_CTX/vm-guest/." "$ROOTFS/"
else
  if ! command -v docker >/dev/null 2>&1; then
    echo "未找到 docker，无法构建 arm64 rootfs" >&2
    exit 1
  fi
  if ! docker buildx version >/dev/null 2>&1; then
    echo "当前 docker 不支持 buildx，请升级 Docker 或使用 --from-dir 做本地验证" >&2
    exit 1
  fi
  IMAGE_TAG="wizard-rootfs-build:${VERSION}-${ARCH}"
  echo "构建 rootfs 镜像（$PLATFORM）：$IMAGE_TAG"
  docker buildx build \
    --platform "$PLATFORM" \
    --build-arg "ROOTFS_VERSION=$VERSION" \
    -f "$BUILD_CTX/Dockerfile" \
    -t "$IMAGE_TAG" \
    --load \
    "$BUILD_CTX"
  # 镜像内已经执行过 postgres/initdb 版本检查；这里再取出完整文件系统。
  CONTAINER_ID="$(docker create --platform "$PLATFORM" "$IMAGE_TAG")"
  docker export "$CONTAINER_ID" -o "$WORK/rootfs.tar"
  tar -xf "$WORK/rootfs.tar" -C "$ROOTFS"
fi

# 容器运行时生成的本地配置不属于 rootfs，交给应用运行时按当前网络重新写入。
rm -rf "$ROOTFS/.dockerenv" "$ROOTFS/etc/hosts" "$ROOTFS/etc/resolv.conf"

# 必要运行组件做一次硬校验，任何一项缺失都直接终止构建。
for required in \
  bin/busybox \
  bin/bash \
  bin/ls \
  bin/ps \
  usr/bin/curl \
  usr/bin/python3 \
  usr/bin/pip3 \
  usr/bin/php \
  usr/bin/php83 \
  usr/bin/php85 \
  usr/sbin/php-fpm85 \
  usr/sbin/php-fpm83 \
  usr/bin/composer \
  usr/bin/mariadbd \
  usr/bin/mariadb \
  usr/bin/mariadb-admin \
  usr/bin/mariadb-install-db \
  usr/sbin/nginx \
  usr/bin/node \
  usr/bin/npm \
  usr/bin/git \
  usr/bin/adb \
  usr/bin/jq \
  usr/bin/zip \
  usr/bin/unzip \
  usr/bin/vim \
  usr/bin/htop \
  usr/bin/ncdu \
  usr/bin/nmap \
  usr/bin/tcpdump \
  usr/bin/rg \
  usr/bin/fd \
  usr/bin/yq \
  usr/bin/bsdtar \
  usr/bin/xmlstarlet \
  usr/libexec/postgresql/postgres \
  usr/libexec/postgresql/initdb \
  usr/libexec/postgresql/pg_ctl \
  usr/libexec/postgresql/psql \
  usr/share/postgresql19/extension/vector.control \
  usr/lib/postgresql19/vector.so \
  sbin/openrc-run \
  sbin/mke2fs \
  usr/local/bin/wmb-agent \
  usr/local/sbin/wmb-guest-setup \
  usr/local/sbin/wmb-data-layout \
  usr/local/sbin/wmb-fast-boot \
  usr/local/sbin/wmb-clean-shutdown \
  usr/local/sbin/wmb-wait-openrc \
  usr/local/sbin/rc-service \
  etc/inittab; do
  if [ ! -e "$ROOTFS/$required" ]; then
    echo "rootfs 缺少必要组件：/$required" >&2
    exit 1
  fi
done

for exec_file in \
  usr/local/sbin/wmb-guest-setup \
  usr/local/sbin/wmb-data-layout \
  usr/local/sbin/wmb-fast-boot \
  usr/local/sbin/wmb-clean-shutdown \
  usr/local/sbin/wmb-wait-openrc \
  usr/local/sbin/rc-service; do
  if [ ! -x "$ROOTFS/$exec_file" ]; then
    echo "guest 脚本缺少可执行权限：/$exec_file" >&2
    exit 1
  fi
done
if ! grep -q 'wmb-fast-boot' "$ROOTFS/etc/inittab"; then
  echo "rootfs /etc/inittab 未接入 wmb-fast-boot" >&2
  exit 1
fi

if command -v file >/dev/null 2>&1; then
  for binary in bin/busybox usr/bin/adb usr/bin/curl usr/bin/python3 usr/bin/php85 usr/bin/php83 usr/bin/mariadbd usr/bin/node usr/sbin/nginx usr/libexec/postgresql/postgres usr/lib/postgresql19/vector.so usr/bin/vim usr/bin/htop usr/bin/nmap usr/bin/tcpdump usr/bin/rg usr/bin/fd usr/bin/bsdtar usr/bin/xmlstarlet usr/local/bin/wmb-agent; do
    if ! file -L -b "$ROOTFS/$binary" | grep -q "$FILE_ARCH_PATTERN"; then
      echo "组件架构不符合 $ARCH：/$binary（$(file -L -b "$ROOTFS/$binary")）" >&2
      exit 1
    fi
  done
fi

mkdir -p "$ROOTFS/var/lib/wizard" "$ROOTFS/etc"
chmod 0755 "$ROOTFS/var/lib/wizard"
# Alpine 的 PHP 包只提供版本化 fpm 二进制；补一个 php-fpm -> php-fpm85 的通用入口，
# 与 Dockerfile 保持一致（Dockerfile 构建出的 rootfs 已自带同名链接）。
ln -sfn php-fpm85 "$ROOTFS/usr/sbin/php-fpm"
cat > "$ROOTFS/etc/wizard-rootfs-release" <<EOF
version=$VERSION
alpine=$ALPINE_VERSION
arch=$ARCH
postgresql=19.0-r1
pgvector=0.8.7-r0
python3=3.14.11-r0
php=8.5.14-r0
php83=8.3.38-r0
composer=2.11.4-r0
mariadb=11.8.10-r0
nginx=1.30.9-r0
node=26.15.1-r0
npm=12.2.3-r0
EOF
cat > "$ROOTFS/etc/wizard-vm-release" <<EOF
image=$VERSION
alpine=$ALPINE_VERSION
agent=1
dataFormat=1
EOF

TAR_NAME="wizard-rootfs-${VERSION}-${ARCH}.tar.gz"
FILES_NAME="wizard-rootfs-${VERSION}-${ARCH}.files.txt"
MANIFEST_NAME="wizard-rootfs-manifest.json"

# 文件清单按路径排序，记录类型、权限与体积，用于排查包内差异。
(
  cd "$ROOTFS"
  find . -mindepth 1 -printf '%P\t%y\t%m\t%s\n' | LC_ALL=C sort
) > "$OUT_DIR/$FILES_NAME"
FILE_COUNT="$(wc -l < "$OUT_DIR/$FILES_NAME" | tr -d ' ')"
FILES_SHA256="$(sha256sum "$OUT_DIR/$FILES_NAME" | awk '{print $1}')"

# 固定时间戳、属主与压缩头，同一版本重复构建得到相同的压缩包。
(
  cd "$ROOTFS"
  tar --sort=name --format=gnu \
    --mtime="@$SOURCE_DATE_EPOCH" \
    --owner=0 --group=0 --numeric-owner \
    -cf - . | gzip -n -9
) > "$OUT_DIR/$TAR_NAME"
SHA256="$(sha256sum "$OUT_DIR/$TAR_NAME" | awk '{print $1}')"
SIZE="$(stat -c '%s' "$OUT_DIR/$TAR_NAME")"
printf '%s  %s\n' "$SHA256" "$TAR_NAME" > "$OUT_DIR/$TAR_NAME.sha256"

# 由同一份 rootfs 目录直接生成 QEMU 持久系统盘与数据盘模板（gzip）。
# 系统盘 ext4 使用 root 属主，保证 guest 内文件 uid/gid 为 0；本地无 root/sudo
# 时仍可构建用于验证，但正式 GitHub Actions 运行环境具备 sudo。
SYSTEM_NAME="wizard-system-${VERSION}-${ARCH}.ext4.gz"
DATA_NAME="wizard-data-${VERSION}-${ARCH}.ext4.gz"
IMAGE_WORK="$WORK/images"
mkdir -p "$IMAGE_WORK"
ROOTFS_BYTES="$(du -sb "$ROOTFS" | awk '{print $1}')"
SYSTEM_MB="$(python3 -c "import math; b=${ROOTFS_BYTES}; mb=max(2048, int((b*1.5)//(1024*1024))+1); print(((mb+255)//256)*256)")"
MKE2FS_BIN="$(command -v mke2fs || true)"
if [ -z "$MKE2FS_BIN" ] && [ -x /usr/sbin/mke2fs ]; then MKE2FS_BIN=/usr/sbin/mke2fs; fi
if [ -z "$MKE2FS_BIN" ] && [ -x /sbin/mke2fs ]; then MKE2FS_BIN=/sbin/mke2fs; fi
if [ -z "$MKE2FS_BIN" ]; then
  echo "未找到 mke2fs，无法生成 QEMU 系统盘（请安装 e2fsprogs）" >&2
  exit 1
fi
run_root=()
if [ "$(id -u)" -eq 0 ]; then
  run_root=()
  chown -R 0:0 "$ROOTFS"
elif command -v sudo >/dev/null 2>&1 && sudo -n true 2>/dev/null; then
  run_root=(sudo)
  sudo chown -R 0:0 "$ROOTFS"
else
  echo "提示：当前用户非 root 且无法 sudo，ext4 内文件属主将沿用当前用户（仅用于本地验证）" >&2
fi
rm -f "$IMAGE_WORK/system.ext4" "$IMAGE_WORK/data.ext4"
DATA_ROOT="$IMAGE_WORK/data-root"
mkdir -p "$DATA_ROOT"
printf 'phase1\n' > "$DATA_ROOT/.wmb-data"
printf '{"format":1,"createdBy":"wmb-rootfs-build"}\n' > "$DATA_ROOT/.wmb-vm-data.json"
"${run_root[@]}" "$MKE2FS_BIN" -q -t ext4 -F -L wmb-system -d "$ROOTFS" "$IMAGE_WORK/system.ext4" "${SYSTEM_MB}M"
"${run_root[@]}" "$MKE2FS_BIN" -q -t ext4 -F -L wmb-data -d "$DATA_ROOT" "$IMAGE_WORK/data.ext4" 64M
gzip -n -9 -c "$IMAGE_WORK/system.ext4" > "$OUT_DIR/$SYSTEM_NAME"
gzip -n -9 -c "$IMAGE_WORK/data.ext4" > "$OUT_DIR/$DATA_NAME"
SYSTEM_SHA256="$(sha256sum "$OUT_DIR/$SYSTEM_NAME" | awk '{print $1}')"
SYSTEM_SIZE="$(stat -c '%s' "$OUT_DIR/$SYSTEM_NAME")"
DATA_SHA256="$(sha256sum "$OUT_DIR/$DATA_NAME" | awk '{print $1}')"
DATA_SIZE="$(stat -c '%s' "$OUT_DIR/$DATA_NAME")"
printf '%s  %s\n' "$SYSTEM_SHA256" "$SYSTEM_NAME" > "$OUT_DIR/$SYSTEM_NAME.sha256"
printf '%s  %s\n' "$DATA_SHA256" "$DATA_NAME" > "$OUT_DIR/$DATA_NAME.sha256"

MANIFEST_PATH="$OUT_DIR/$MANIFEST_NAME" \
TAR_NAME="$TAR_NAME" \
FILES_NAME="$FILES_NAME" \
ARCH="$ARCH" \
ALPINE_VERSION="$ALPINE_VERSION" \
VERSION="$VERSION" \
SHA256="$SHA256" \
SIZE="$SIZE" \
FILE_COUNT="$FILE_COUNT" \
FILES_SHA256="$FILES_SHA256" \
SYSTEM_NAME="$SYSTEM_NAME" \
SYSTEM_SHA256="$SYSTEM_SHA256" \
SYSTEM_SIZE="$SYSTEM_SIZE" \
DATA_NAME="$DATA_NAME" \
DATA_SHA256="$DATA_SHA256" \
DATA_SIZE="$DATA_SIZE" \
ROOTFS="$ROOTFS" \
python3 - <<'PY'
import json, os

rootfs = os.environ["ROOTFS"]
packages = {}
installed = os.path.join(rootfs, "lib/apk/db/installed")
if os.path.exists(installed):
    name = version = None
    for raw in open(installed, encoding="utf-8", errors="replace"):
        line = raw.rstrip("\n")
        if line.startswith("P:"):
            name = line[2:]
        elif line.startswith("V:"):
            version = line[2:]
        elif not line and name and version:
            packages[name] = version
            name = version = None
    if name and version:
        packages[name] = version

manifest = {
    "schema": 1,
    "version": os.environ["VERSION"],
    "alpine": os.environ["ALPINE_VERSION"],
    "arch": os.environ["ARCH"],
    "file": os.environ["TAR_NAME"],
    "sha256": os.environ["SHA256"],
    "size": int(os.environ["SIZE"]),
    "files": int(os.environ["FILE_COUNT"]),
    "fileList": os.environ["FILES_NAME"],
    "fileListSha256": os.environ["FILES_SHA256"],
    "system": {
        "file": os.environ["SYSTEM_NAME"],
        "sha256": os.environ["SYSTEM_SHA256"],
        "size": int(os.environ["SYSTEM_SIZE"]),
    },
    "data": {
        "file": os.environ["DATA_NAME"],
        "sha256": os.environ["DATA_SHA256"],
        "size": int(os.environ["DATA_SIZE"]),
    },
    "postgresql": "19.0-r1",
    "python3": "3.14.11-r0",
    "pgvector": "0.8.7-r0",
    "php": "8.5.14-r0",
    "php83": "8.3.38-r0",
    "composer": "2.11.4-r0",
    "mariadb": "11.8.10-r0",
    "nginx": "1.30.9-r0",
    "node": "26.15.1-r0",
    "npm": "12.2.3-r0",
    "packages": dict(sorted(packages.items())),
}
with open(os.environ["MANIFEST_PATH"], "w", encoding="utf-8") as handle:
    json.dump(manifest, handle, ensure_ascii=False, indent=2, sort_keys=False)
    handle.write("\n")
PY

echo "rootfs 构建完成："
echo "  文件：$OUT_DIR/$TAR_NAME"
echo "  体积：$SIZE 字节"
echo "  SHA-256：$SHA256"
echo "  文件数：$FILE_COUNT"
echo "  系统盘镜像：$OUT_DIR/$SYSTEM_NAME（$SYSTEM_SIZE 字节，SHA-256 $SYSTEM_SHA256）"
echo "  数据盘模板：$OUT_DIR/$DATA_NAME（$DATA_SIZE 字节，SHA-256 $DATA_SHA256）"
echo "  清单：$OUT_DIR/$MANIFEST_NAME"