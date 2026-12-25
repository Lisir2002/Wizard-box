#!/usr/bin/env bash
# 归档锚点三签离线工具包装脚本：自动定位 BouncyCastle 1.86 jar。
set -euo pipefail
cd "$(dirname "$0")/.."
JAVA_BIN="${JAVA_HOME:-/usr/lib/jvm/default}/bin/java"
if [[ ! -x "$JAVA_BIN" ]]; then
  JAVA_BIN="$(command -v java)"
fi
BC_JAR="${BC_JAR:-}"
if [[ -z "$BC_JAR" ]]; then
  BC_JAR="$(find "${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1/org.bouncycastle/bcprov-jdk18on/1.86" -name 'bcprov-jdk18on-1.86.jar' 2>/dev/null | head -1 || true)"
fi
if [[ -z "$BC_JAR" || ! -f "$BC_JAR" ]]; then
  echo "找不到 bcprov-jdk18on-1.86.jar，请设置 BC_JAR=/path/to/bcprov-jdk18on-1.86.jar" >&2
  exit 1
fi
exec "$JAVA_BIN" -cp "$BC_JAR" scripts/ArchiveAnchorSigner.java "$@"
