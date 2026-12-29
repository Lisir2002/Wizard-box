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
    /**
     * 快启在 OpenRC 的 boot/default 服务之前就把虚拟机标记为就绪，而 rootfs 1.3.3
     * 的 /tmp、/var/tmp 缺省是 0755（root:root），hostname 也还没由 OpenRC 的
     * hostname 服务写入内核。必须在所有工具命令前补齐：
     * - /tmp、/var/tmp 为 1777，否则 mariadb-install-db 以 mysql 用户创建
     *   /var/tmp/ibXXXXXX 时会报 Errno 13 permission denied；
     * - hostname 从 /etc/hostname 写入内核，避免 hostname 命令失败或返回 (none)。
     * 全部使用 shell 内建（仅 chmod 一次外部 applet），幂等且不依赖 OpenRC。
     */
    val ENV_FIX_SCRIPT: String = """
IFS= read -r WMB_HOST < /etc/hostname 2>/dev/null || true
[ -n "${'$'}{WMB_HOST:-}" ] || WMB_HOST=wizard-vm
echo "${'$'}WMB_HOST" > /proc/sys/kernel/hostname 2>/dev/null || true
/bin/chmod 1777 /tmp /var/tmp 2>/dev/null || true
""".trimIndent()

    val SCRIPT: String = ENV_FIX_SCRIPT + "\n" + """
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
bind_dir /data/private/adb /root/.adb 0
chmod 700 /root/.adb /data/private/adb 2>/dev/null || true
bind_dir /data/db/mysql /var/lib/mysql 1 || exit 47
bind_dir /data/db/postgresql /var/lib/postgresql 1 || exit 48
bind_dir /data/sites /var/www 1 || exit 49
bind_dir /data/etc/nginx /etc/nginx 1 || exit 50
bind_dir /data/etc/php83 /etc/php83 1 || exit 51
bind_dir /data/etc/php85 /etc/php85 1 || exit 52
if [ -d /etc/mysql ]; then bind_dir /data/etc/mysql /etc/mysql 1 || exit 53; fi
if [ -d /var/cache/apk ]; then bind_dir /data/caches/apk /var/cache/apk 1 || exit 54; fi
if [ -d /etc/apk ]; then
  # 旧布局把 world 单文件绑定挂载，apk add/del 需要 rename 同目录文件会 EBUSY；
  # 先解除旧单文件挂载露出当前系统盘的 rootfs world，再整体绑定 /etc/apk 目录。
  if grep -q ' /etc/apk/world ' /proc/mounts 2>/dev/null; then
    umount /etc/apk/world 2>/dev/null || true
  fi
  if ! grep -q ' /etc/apk ' /proc/mounts 2>/dev/null; then
    apk_data=/data/system/apk
    mkdir -p "${'$'}apk_data" || exit 55
    rootfs_world=/tmp/wmb-rootfs-world
    if [ -f /etc/apk/world ]; then
      cp -a /etc/apk/world "${'$'}rootfs_world" || exit 55
    else
      : > "${'$'}rootfs_world" || exit 55
    fi
    if [ ! -f "${'$'}apk_data/world" ]; then
      if [ -f /data/system/apk-world ]; then
        cp -a /data/system/apk-world "${'$'}apk_data/world" || exit 55
      elif [ -f "${'$'}rootfs_world" ]; then
        cp -a "${'$'}rootfs_world" "${'$'}apk_data/world" || exit 55
      fi
    fi
    # rootfs 升级会更新系统盘 installed 数据库中的包版本，而旧数据盘 world 仍钉死旧版本，
    # 会让 apk 求解器尝试替换 /bin/sh 提供者等包并产生冲突。这里用当前 rootfs 的基础包
    # 清单覆盖同名条目，同时保留旧 world 中仍然安装着的用户额外包。
    if [ -f "${'$'}apk_data/world" ] && [ -s "${'$'}rootfs_world" ]; then
      rootfs_names=/tmp/wmb-rootfs-world-names
      installed_names=/tmp/wmb-installed-names
      merged_world=/tmp/wmb-apk-world.merged
      awk -F= '{print ${'$'}1}' "${'$'}rootfs_world" | sed '/^$/d' | sort -u > "${'$'}rootfs_names" || exit 55
      if [ -f /lib/apk/db/installed ]; then
        sed -n 's/^P://p' /lib/apk/db/installed | sort -u > "${'$'}installed_names" || exit 55
      else
        : > "${'$'}installed_names" || exit 55
      fi
      cp -a "${'$'}rootfs_world" "${'$'}merged_world" || exit 55
      while IFS= read -r line || [ -n "${'$'}line" ]; do
        [ -n "${'$'}line" ] || continue
        case "${'$'}line" in \#*) continue;; esac
        pkg_name=${'$'}{line%%=*}
        if grep -Fqx "${'$'}pkg_name" "${'$'}rootfs_names"; then continue; fi
        if [ -s "${'$'}installed_names" ] && ! grep -Fqx "${'$'}pkg_name" "${'$'}installed_names"; then continue; fi
        printf '%s\n' "${'$'}line" >> "${'$'}merged_world" || exit 55
      done < "${'$'}apk_data/world"
      mv "${'$'}merged_world" "${'$'}apk_data/world" || exit 55
      rm -f "${'$'}rootfs_world" "${'$'}rootfs_names" "${'$'}installed_names"
    fi
    # arch/keys/protected_paths.d 随 rootfs 刷新；repositories 记录用户已选镜像源，
    # 数据盘已有非空文件时保留，仅在首次播种（文件缺失/为空）时才用 rootfs 官方源写入，
    # 避免每次启动把已选镜像源覆盖回官方源。
    for name in arch keys protected_paths.d; do
      if [ -e "/etc/apk/${'$'}name" ]; then
        rm -rf "${'$'}apk_data/${'$'}name" 2>/dev/null || true
        cp -a "/etc/apk/${'$'}name" "${'$'}apk_data/${'$'}name" || exit 55
      fi
    done
    if [ -e /etc/apk/repositories ] && [ ! -s "${'$'}apk_data/repositories" ]; then
      cp -a /etc/apk/repositories "${'$'}apk_data/repositories" || exit 55
    fi
    mount -o bind "${'$'}apk_data" /etc/apk 2>/dev/null || { echo "bind failed: /etc/apk"; exit 55; }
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
    val VERIFY_SCRIPT: String = ENV_FIX_SCRIPT + "\n" + """
seen=" "
while read -r _dev mp _rest; do
  seen="${'$'}seen${'$'}mp "
done < /proc/mounts
missing=""
for mp in /var/lib/wizard /root/.adb /var/lib/mysql /var/lib/postgresql /var/www /etc/nginx /etc/php83 /etc/php85; do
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
if [ -d /etc/apk ]; then
  case "${'$'}seen" in
    *" /etc/apk "*) ;;
    *) missing="${'$'}missing /etc/apk" ;;
  esac
fi
if [ -n "${'$'}missing" ]; then
  echo "missing data bind mounts:${'$'}missing"
  exit 1
fi
echo data-layout-verified
""".trimIndent()
}
