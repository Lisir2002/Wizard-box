# Linux 环境 rootfs 构建与维护

Linux 环境使用的 Alpine rootfs 由项目自己构建、校验和发布，不随 APK 打包，首次使用时从 GitHub Release 下载并校验。rootfs 预置进阶阶段所需的完整运行时（341 个固定版本包，含 OpenRC / e2fsprogs / QEMU guest 运行时），安装后无需再为 PHP、MariaDB、nginx、Python、Node.js 或常用命令行工具联网 `apk add`。

## 预置内容

| 类别 | 组件 |
| --- | --- |
| Web / PHP | PHP 8.5.14（默认 `php`/`php85`，含 `php-fpm` 与 `pdo_mysql`/`pdo_pgsql`/`mbstring`/`gd`/`curl`/`zip`/`intl`/`sodium`/`redis`/`bcmath`/`xml`/`sqlite3` 等扩展）、PHP 8.3.38（`php83`/`php-fpm83` 兼容栈）、Composer 2.11.4、nginx 1.30.9 |
| 数据库 | MariaDB 11.8.10 服务端与客户端（`mariadbd`/`mariadb`/`mariadb-admin`/`mariadb-install-db`）、PostgreSQL 19.0-r1 + pgvector 0.8.7-r0 |
| 脚本 / JS | Python 3.14.11 + pip 26.2.1 / virtualenv / requests / PyYAML / pytest、Node.js 26.15.1 + npm 12.2.3 |
| 命令行工具 | bash 5.3、coreutils、findutils、grep、sed、gawk、diffutils、patch、file、which、less、tree、jq、procps-ng、psmisc、util-linux、tar/gzip/bzip2/xz/zstd、zip/unzip、rsync、openssl、curl、wget、git、openssh-client、gnupg、sqlite、tmux、iproute2、bind-tools、netcat-openbsd、lsof、strace、ca-certificates、tzdata |
| 基础层 | Alpine 3.25.1 aarch64（busybox、apk-tools、musl、alpine-baselayout/keys 等） |
| 双引擎运行时 | OpenRC 0.64.3-r1、e2fsprogs 1.47.4-r0（`mke2fs`/`resize2fs`）、ifupdown-ng 0.13.0-r0、`wmb-agent` 与 `/etc/init.d/wmb-guest`、`wmb-agent`；同一 rootfs 既供 proot-rs 极速模式使用，也作为 QEMU 虚拟机持久系统盘来源 |

不包含 systemd；极速模式下的 `mariadbd` 等长期进程仍由应用的 job 托管或 `apk_tool(action:"service", packages:"mariadb")` 直接拉起，QEMU 虚拟机内由 OpenRC 托管 `wmb-guest`、`wmb-agent` 等系统服务。安装包清单见 `scripts/rootfs/packages.txt`，每一项都固定到精确版本，依赖闭包从 Alpine v3.25 main/community aarch64 APKINDEX 实际解析后导出。

## 目录与产物

| 路径 | 作用 |
| --- | --- |
| `scripts/rootfs/packages.txt` | 固定全部 Alpine 软件包与精确版本（350 个），注释行以 `#` 开头 |
| `scripts/rootfs/Dockerfile` | 固定基础镜像摘要，安装全部包并校验 PostgreSQL 19/pgvector、PHP 8.5/8.3 及扩展、Composer、MariaDB、nginx、Python、Node/npm 与常用命令 |
| `scripts/rootfs/build-rootfs.sh` | 构建/导出 rootfs，归一化压缩包并生成 SHA-256、文件清单与清单 JSON |
| `.github/workflows/rootfs.yml` | 云端构建 arm64 rootfs，发布 `rootfs-v<version>` Release |
| `app/src/main/assets/linux-env.json` | App 内置清单：rootfs 版本、地址、SHA-256、体积、代理线路与运行时库摘要 |

每个 `rootfs-v<version>` Release 包含：

- `wizard-rootfs-<version>-aarch64.tar.gz`：规范化后的 rootfs 压缩包
- `wizard-rootfs-<version>-aarch64.tar.gz.sha256`：压缩包 SHA-256
- `wizard-rootfs-<version>-aarch64.files.txt`：按路径排序的文件清单（路径、类型、权限、体积）
- `wizard-rootfs-manifest.json`：版本、Alpine 版本、架构、SHA-256、体积、文件数、各运行时版本、全部包版本映射
- `vmlinuz`、`initramfs.cpio`：QEMU 虚拟机内核与 initramfs，由同一 `rootfs-v<version>` Release 提供，App 首次启动虚拟机时下载并 SHA-256 校验

rootfs 内同时写入 `/etc/wizard-rootfs-release`，记录版本、Alpine、架构、PostgreSQL/pgvector、Python、PHP、Composer、MariaDB、nginx、Node.js 与 npm 版本。

> 已发布的 `rootfs-v1.0.0` 资产仍沿用历史文件名 `riolu-rootfs-*`；新构建统一使用 `wizard-rootfs-*`。`rootfs-v1.2.0` 起统一为一个 rootfs 包：安装一次即可同时启用 proot-rs 极速模式与 QEMU 虚拟机；VM 的持久系统盘由该 rootfs 通过 `mke2fs -d` 生成，两引擎共享应用私有统一工作区。

## 构建与发布

云端构建（推荐）：

```bash
gh workflow run rootfs.yml -R Lisir2002/Wizard-box --ref main -f version=1.2.0
```

也可以推送 `rootfs-v1.1.0` 标签触发构建。工作流会启用 arm64 仿真，用固定镜像摘要安装全部固定版本包，执行版本、扩展与文件存在性检查，导出的压缩包经过时间戳、属主和 gzip 头归一化，重复构建结果稳定。

本地导出（复用一份已经安装好 `packages.txt` 的 rootfs 目录，走同样的校验与打包流程）：

```bash
bash scripts/rootfs/build-rootfs.sh --version 1.1.0 --arch aarch64 --from-dir /path/to/rootfs --out dist
```

本地 `--from-dir` 要求目标目录已包含 `packages.txt` 的全部包，并具备 aarch64 ELF 文件；用于验证打包脚本、清单与确定性输出。正式产物仍由云端工作流基于固定镜像摘要构建。

## App 接入

`app/src/main/assets/linux-env.json` 的 `rootfs` 字段包含：

- `version`：rootfs 版本，预置成功后会写入 rootfs 的 `/var/lib/wizard/.runtime`
- `alpine`、`postgres`、`pgvector`：界面展示与兼容性说明
- `url`、`sha256`、`size`：GitHub 直连地址与校验信息
- `mirrors`：GitHub 前缀代理线路；设置里关闭公共下载镜像时只使用直连地址
- `vm`：`version`、`kernel`（URL/SHA-256/体积）、`initramfs`（URL/SHA-256/体积），指向同一个 GitHub Release 的 VM 资源

产物更新后把真实的 SHA-256、体积与 URL 回填到清单；应用更新逻辑会忽略 `rootfs-*` 标签，避免环境包发布被误判为应用新版本。

## 预置、升级与数据保护

- 首次安装：下载校验后解包到暂存目录，检查内置 PostgreSQL 与 pgvector 文件；预置前先在 rootfs 的 `passwd`/`group` 补齐运行 uid，准备 `/var/lib/wizard` 与 PGDATA 目录权限；组件齐全时只在本机执行 `initdb`、配置、启动、建库建表与 schema 迁移，不默认调用 `apk add`。
- 旧环境包：缺少内置组件时保留镜像与官方源安装兜底；仍失败时把退出码、超时标记、缺失组件、软件源与 `apk.log` / `initdb.log` / `postgres.log` 尾部写入错误详情，不会出现空白报错。
- 升级 rootfs：替换前先停止容器内 PostgreSQL/MariaDB，校验旧 PGDATA 主版本，再把 `/var/lib/wizard`（含 `pgdata` 与记忆数据）以及 `/var/lib/mysql`、`/etc/mysql`、`/etc/nginx`、`/etc/php85`、`/etc/php83`、`/var/www` 等业务与配置数据复制进新 rootfs 暂存目录并逐文件校验路径、类型、体积与 SHA-256；备份时跳过 `run` 运行时目录及 socket/FIFO 等非常规文件；旧环境目录暂存用于回滚。
- 技能与工具：每次环境就绪时把 APK 内的 `wmb-skill` 投放到 `/usr/local/bin/wmb-skill`；随包技能只在首次投放时复制到 `/var/lib/wizard/skills`。全局技能随 `/var/lib/wizard` 在 rootfs 升级时保留。
- 旧品牌迁移：旧环境的 `/var/lib/riolu` 在首次运行或 rootfs 升级时迁移到 `/var/lib/wizard`；记忆数据库/表在 schema 5 迁移为 `wizard_*` 名称，旧数据保留。
- 幂等与回滚：初始化或迁移失败时删除新环境并恢复旧环境与旧预置标记；成功后才清理备份。数据库已运行时跳过启动，升级后 `.runtime` 与清单版本不一致会重新执行幂等迁移。
- 进程沙箱：沙箱对 `statx` 返回 `ENOSYS`，避免 proot 5.1.107 不翻译 `statx` 路径时 Node/npm 等绕过 rootfs 路径；libuv/musl 会自动回退到经 proot 翻译的 `stat`/`newfstatat`。
