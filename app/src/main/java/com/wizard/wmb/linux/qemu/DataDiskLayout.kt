package com.wizard.wmb.linux.qemu

/**
 * 数据盘持久化布局：把 MySQL/PostgreSQL 数据、网站、常见服务配置和内置记忆库
 * 绑定到独立数据盘的 /data 下，系统盘升级时不再影响这些数据。
 *
 * 该脚本在每次 QEMU 启动、Guest Agent 握手后执行；绑定挂载不会跨重启保留，
 * 但数据本身在 /data 中，因此每次启动只需幂等重建挂载点。首次挂载时会把
 * 系统盘里已有数据复制到数据盘，完成旧数据到数据盘的迁移。
 */
object DataDiskLayout {
    val SCRIPT: String = """
set -u
if ! grep -q ' /data ' /proc/mounts 2>/dev/null; then echo "data disk not mounted"; exit 42; fi
mkdir -p /data/system /data/private /data/db/mysql /data/db/postgresql /data/sites \
  /data/etc/nginx /data/etc/php83 /data/etc/php85 /data/etc/mysql \
  /data/caches/apk /data/backups /data/logs || exit 43
[ -f /data/.wmb-data ] || printf 'phase1\n' > /data/.wmb-data || exit 44
[ -f /data/.wmb-vm-data.json ] || printf '{"format":1,"createdBy":"wmb-data-layout"}\n' > /data/.wmb-vm-data.json || exit 45

seed_dir() {
  src="${'$'}1"
  dst="${'$'}2"
  [ -d "${'$'}src" ] || return 0
  if [ -d "${'$'}dst" ] && [ -z "${'$'}(ls -A "${'$'}dst" 2>/dev/null)" ]; then
    cp -a "${'$'}src/." "${'$'}dst/" 2>/dev/null || true
  fi
  return 0
}

bind_dir() {
  src="${'$'}1"
  dst="${'$'}2"
  required="${'$'}3"
  mkdir -p "${'$'}src" "${'$'}dst" || { [ "${'$'}required" = "1" ] && return 1 || return 0; }
  if grep -q " ${'$'}dst " /proc/mounts 2>/dev/null; then return 0; fi
  seed_dir "${'$'}dst" "${'$'}src"
  if mount -o bind "${'$'}src" "${'$'}dst" 2>/dev/null; then return 0; fi
  echo "bind failed: ${'$'}dst"
  [ "${'$'}required" = "1" ] && return 1
  return 0
}

bind_dir /data/private/wizard /var/lib/wizard 1 || exit 46
bind_dir /data/db/mysql /var/lib/mysql 1 || exit 47
bind_dir /data/db/postgresql /var/lib/postgresql 1 || exit 48
bind_dir /data/sites /var/www 1 || exit 49
bind_dir /data/etc/nginx /etc/nginx 1 || exit 50
bind_dir /data/etc/php83 /etc/php83 1 || exit 51
bind_dir /data/etc/php85 /etc/php85 1 || exit 52
if [ -d /etc/mysql ]; then bind_dir /data/etc/mysql /etc/mysql 1 || exit 53; fi
if [ -d /var/cache/apk ]; then bind_dir /data/caches/apk /var/cache/apk 1 || exit 54; fi
if [ -f /etc/apk/world ]; then
  [ -f /data/system/apk-world ] || cp -a /etc/apk/world /data/system/apk-world || exit 55
  if ! grep -q ' /etc/apk/world ' /proc/mounts 2>/dev/null; then
    mount -o bind /data/system/apk-world /etc/apk/world 2>/dev/null || { echo "bind failed: /etc/apk/world"; exit 55; }
  fi
fi
printf 'layout=1\n' > /data/.wmb-layout || exit 56
echo data-layout-ok
""".trimIndent()

    /**
     * 校验数据盘持久化目录是否已经全部 bind 挂载到系统盘。
     * 快启输出 WMB_PHASE1_READY 不等于本次布局成功，因此以当前 /proc/mounts
     * 的真实挂载状态为准，避免旧 /data/.wmb-layout 或日志误差造成假阳性。
     */
    val VERIFY_SCRIPT: String = """
seen=" "
while read -r _dev mp _rest; do
  seen="${'$'}seen${'$'}mp "
done < /proc/mounts
missing=""
for mp in /var/lib/wizard /var/lib/mysql /var/lib/postgresql /var/www /etc/nginx /etc/php83 /etc/php85; do
  if [ ! -d "${'$'}mp" ]; then
    missing="${'$'}missing ${'$'}mp"
  else
    case "${'$'}seen" in
      *" ${'$'}mp "*) ;;
      *) missing="${'$'}missing ${'$'}mp" ;;
    esac
  fi
done
for mp in /etc/mysql /var/cache/apk; do
  if [ -d "${'$'}mp" ]; then
    case "${'$'}seen" in
      *" ${'$'}mp "*) ;;
      *) missing="${'$'}missing ${'$'}mp" ;;
    esac
  fi
done
if [ -f /etc/apk/world ]; then
  case "${'$'}seen" in
    *" /etc/apk/world "*) ;;
    *) missing="${'$'}missing /etc/apk/world" ;;
  esac
fi
if [ -n "${'$'}missing" ]; then
  echo "missing data bind mounts:${'$'}missing"
  exit 1
fi
echo data-layout-verified
""".trimIndent()
}
