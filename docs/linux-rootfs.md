# Linux 环境 rootfs 构建与维护

Linux 环境使用单一 QEMU 虚拟机引擎和一份 Alpine rootfs，由项目自己构建、校验并发布，不随 APK 打包；首次使用时从 GitHub Release 下载并校验。rootfs 预置完整的开发运行时与常用命令行工具（427 个固定版本包，含 OpenRC / e2fsprogs / QEMU guest 运行时与运维诊断工具），安装后无需再为 PHP、MariaDB、nginx、PostgreSQL、Python、Node.js 或基础工具联网 `apk add`。

## 预置内容

| 类别 | 组件 |
| --- | --- |
| Web / PHP | PHP 8.5.14（默认 `php`/`php85`，含 `php-fpm` 与 `pdo_mysql`/`pdo_pgsql`/`mbstring`/`gd`/`curl`/`zip`/`intl`/`sodium`/`redis`/`bcmath`/`xml`/`sqlite3` 等扩展）、PHP 8.3.38（`php83`/`php-fpm83` 兼容栈）、Composer 2.11.4、nginx 1.30.9 |
| 数据库 | MariaDB 11.8.10 服务端与客户端（`mariadbd`/`mariadb`/`mariadb-admin`/`mariadb-install-db`）、PostgreSQL 19.0-r1 + pgvector 0.8.7-r0 |
| 脚本 / JS | Python 3.14.11 + pip 26.2.1 / virtualenv / requests / PyYAML / pytest、Node.js 26.15.1 + npm 12.2.3 |
| 命令行工具 | bash 5.3、coreutils、findutils、grep、sed、gawk、diffutils、patch、file、which、less、tree、jq、procps-ng、psmisc、util-linux、tar/gzip/bzip2/xz/zstd、zip/unzip、rsync、openssl、curl、wget、git、openssh-client、gnupg、sqlite、tmux、iproute2、bind-tools、netcat-openbsd、lsof、strace、ca-certificates、tzdata |
| Android 设备控制 | `android-tools-adb` 37.0.0_p1-r0（`adb`，QEMU 内通过宿主回环中继连接本机无线调试；密钥持久化在 `/root/.adb`） |
| 运维 / 编辑 / 诊断 | vim 9.2（含 `vim-common`、`xxd`）、htop 3.5.3、ncdu 1.22、nmap 7.992（含 `nmap-scripts`/`nmap-nselibs`）、tcpdump 4.99.7、ripgrep 16.0.0（`rg`）、fd 10.5.1、yq 4.54.1（`yq-go`）、xmlstarlet 1.7.0、libarchive-tools 3.8.11（`bsdtar`，RAR/7z 等格式解压）、7zip 26.06（`7z`/`7zz`） |
| 基础层 | Alpine 3.25.1 aarch64（busybox、apk-tools 3.0.15、musl、alpine-baselayout/keys 等） |
| QEMU guest 运行时 | OpenRC 0.64.3-r1（含各服务 openrc 钩子）、e2fsprogs 1.47.4-r0（`mke2fs`/`resize2fs`）、ifupdown-ng 0.13.0-r0、`wmb-agent`、`wmb-guest-setup`、`wmb-data-layout` 与 `/etc/init.d/wmb-guest`、`/etc/init.d/wmb-agent` |

不包含 systemd；QEMU 虚拟机内由 OpenRC 托管 `wmb-guest`、`wmb-agent` 等系统服务。`unrar` 与 `p7zip` 不在 Alpine v3.25 仓库中（或已有替代），统一使用 `libarchive-tools` 的 `bsdtar` 与 `7zip` 的 `7z`/`7zz` 处理 RAR/7z 等归档。安装包清单见 `scripts/rootfs/packages.txt`，每一项都固定到精确版本，依赖闭包从 Alpine v3.25 main/community aarch64 APKINDEX 实际解析后导出。

## 目录与产物

| 路径 | 作用 |
| --- | --- |
| `scripts/rootfs/packages.txt` | 固定全部 Alpine 软件包与精确版本（427 个），注释行以 `#` 开头 |
| `scripts/rootfs/Dockerfile` | 固定基础镜像摘要，安装全部包并校验 PostgreSQL 19/pgvector、PHP 8.5/8.3 及扩展、Composer、MariaDB、nginx、Python、Node/npm 与新增运维工具 |
| `scripts/rootfs/build-rootfs.sh` | 构建/导出 rootfs，归一化压缩包并生成 SHA-256、文件清单、清单 JSON 以及 QEMU 系统盘/数据盘镜像 |
| `.github/workflows/rootfs.yml` | 云端构建 arm64 rootfs，发布 `rootfs-v<version>` Release |
| `app/src/main/assets/linux-env.json` | App 内置清单：rootfs 版本、地址、SHA-256、体积、代理线路与 VM 内核/initramfs/数据盘摘要 |

每个 `rootfs-v<version>` Release 包含：

- `wizard-system-<version>-aarch64.ext4.gz`：QEMU 持久系统盘镜像（App 实际下载的 rootfs 资源）
- `wizard-system-<version>-aarch64.ext4.gz.sha256`：系统盘镜像 SHA-256
- `wizard-data-<version>-aarch64.ext4.gz`：64MB 数据盘模板（首次启动 QEMU 时展开）
- `wizard-data-<version>-aarch64.ext4.gz.sha256`：数据盘模板 SHA-256
- `wizard-rootfs-<version>-aarch64.tar.gz`：规范化后的 rootfs 压缩包
- `wizard-rootfs-<version>-aarch64.tar.gz.sha256`：压缩包 SHA-256
- `wizard-rootfs-<version>-aarch64.files.txt`：按路径排序的文件清单（路径、类型、权限、体积）
- `wizard-rootfs-manifest.json`：版本、Alpine 版本、架构、SHA-256、体积、文件数、系统/数据盘摘要、各运行时版本、全部包版本映射
- `vmlinuz`、`initramfs.cpio`：QEMU 虚拟机内核与 initramfs，与 rootfs 同页发布，App 首次启动虚拟机时下载并 SHA-256 校验

rootfs 内同时写入 `/etc/wizard-rootfs-release`，记录版本、Alpine、架构、PostgreSQL/pgvector、Python、PHP、Composer、MariaDB、nginx、Node.js 与 npm 版本。

> 已发布的 `rootfs-v1.0.0` 资产仍沿用历史文件名 `riolu-rootfs-*`；新构建统一使用 `wizard-rootfs-*` / `wizard-system-*` / `wizard-data-*`。从 `rootfs-v1.3.0` 起项目已移除 proot-rs 极速模式，rootfs 只服务 QEMU 虚拟机单一引擎；持久数据由独立 `/data` 盘保存，系统盘可随 rootfs 升级替换而不丢业务数据。

## 构建与发布

云端构建（推荐）：

```bash
gh workflow run rootfs.yml -R Lisir2002/Wizard-box --ref main -f version=1.3.1
```

也可以推送 `rootfs-v1.3.1` 标签触发构建。工作流会启用 arm64 仿真，用固定镜像摘要安装全部固定版本包，执行版本、扩展与文件存在性检查，导出的压缩包经过时间戳、属主和 gzip 头归一化，重复构建结果稳定。

本地导出（复用一份已经安装好 `packages.txt` 的 rootfs 目录，走同样的校验与打包流程）：

```bash
bash scripts/rootfs/build-rootfs.sh --version 1.3.1 --arch aarch64 --from-dir /path/to/rootfs --out dist
```

本地 `--from-dir` 要求目标目录已包含 `packages.txt` 的全部包，并具备 aarch64 ELF 文件；用于验证打包脚本、清单与确定性输出。正式产物仍由云端工作流基于固定镜像摘要构建。

## App 接入

`app/src/main/assets/linux-env.json` 的 `rootfs` 字段包含：

- `version`：rootfs 版本，预置成功后会写入 rootfs 的 `/var/lib/wizard/.runtime`
- `alpine`、`postgres`、`pgvector`：界面展示与兼容性说明
- `url`、`sha256`、`size`：GitHub 直连的系统盘镜像地址与校验信息
- `mirrors`：GitHub 前缀代理线路；设置里关闭公共下载镜像时只使用直连地址
- `vm`：`version`、`kernel`（URL/SHA-256/体积）、`initramfs`（URL/SHA-256/体积）、`data`（数据盘模板 URL/SHA-256/体积），指向同一个 GitHub Release 的 VM 资源

产物更新后把真实的 SHA-256、体积与 URL 回填到清单；应用更新逻辑会忽略 `rootfs-*` 标签，避免环境包发布被误判为应用新版本。

## 预置、升级与数据保护

- 首次安装：下载 `wizard-system-*.ext4.gz` 校验 SHA-256 并解压为持久系统盘；首次启动时展开 `wizard-data-*.ext4.gz` 数据盘模板并扩容到目标大小（默认 8GB）。
- 数据布局：guest 启动后由 `wmb-data-layout` 在 `/data` 盘建立 `/data/private/wizard`、`/data/db/mysql`、`/data/db/postgresql`、`/data/sites`、`/data/etc/*` 等目录，并 bind mount 到 `/var/lib/wizard`、`/var/lib/mysql`、`/var/lib/postgresql`、`/var/www`、`/etc/nginx`、`/etc/php85`、`/etc/php83`、`/etc/mysql` 与 apk 缓存等路径；升级系统镜像时保留数据盘与全局技能。
- 进程沙箱：QEMU 虚拟机内为完整 Linux 用户态，不再依赖 proot 进程沙箱及其 `statx` 兼容逻辑。