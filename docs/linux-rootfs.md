# Linux 环境 rootfs 构建与维护

Linux 环境使用的 Alpine rootfs 由项目自己构建、校验和发布，内置 PostgreSQL 19、pgvector、curl、Python 3 与 busybox 等运行时组件，安装后不再依赖首次 `apk add` 联网装包。

## 目录与产物

| 路径 | 作用 |
| --- | --- |
| `scripts/rootfs/packages.txt` | 固定全部 Alpine 软件包与精确版本（54 个），注释行以 `#` 开头 |
| `scripts/rootfs/Dockerfile` | 固定基础镜像摘要，安装包并校验 PostgreSQL 19、pgvector、curl、Python 3.14、busybox 与初始化目录 |
| `scripts/rootfs/build-rootfs.sh` | 构建/导出 rootfs，归一化压缩包并生成 SHA-256、文件清单与清单 JSON |
| `.github/workflows/rootfs.yml` | 云端构建 arm64 rootfs，发布 `rootfs-v<version>` Release |
| `app/src/main/assets/linux-env.json` | App 内置清单：rootfs 版本、地址、SHA-256、体积、代理线路与运行时库摘要 |

每个 `rootfs-v<version>` Release 包含：

- `wizard-rootfs-<version>-aarch64.tar.gz`：规范化后的 rootfs 压缩包
- `wizard-rootfs-<version>-aarch64.tar.gz.sha256`：压缩包 SHA-256
- `wizard-rootfs-<version>-aarch64.files.txt`：按路径排序的文件清单（路径、类型、权限、体积）
- `wizard-rootfs-manifest.json`：版本、Alpine 版本、架构、SHA-256、体积、文件数、PostgreSQL/pgvector 版本与全部包版本映射

rootfs 内同时写入 `/etc/wizard-rootfs-release`，记录版本、Alpine、架构、PostgreSQL/pgvector 与 Python 3 版本（`python3=3.14.11-r0`）。

> 已发布的 `rootfs-v1.0.0` 资产仍沿用历史文件名 `riolu-rootfs-*`；新构建统一使用 `wizard-rootfs-*`。App 侧会兼容旧 rootfs 中的 `/var/lib/riolu` 数据目录并迁移到 `/var/lib/wizard`。

## 构建与发布

云端构建（推荐）：

```bash
gh workflow run rootfs.yml -R Lisir2002/Wizard-box --ref main -f version=1.0.0
```

也可以推送 `rootfs-v1.0.0` 标签触发构建。工作流会启用 arm64 仿真，用固定镜像摘要构建 54 个固定版本包，执行版本与文件存在性检查，导出的压缩包经过时间戳、属主和 gzip 头归一化，重复构建结果稳定。

本地验证（不需要 Docker 或 arm64 机器）：

```bash
# 先在本地 x86_64 Alpine rootfs 中安装 packages.txt 里的包，再复用同一套打包逻辑
bash scripts/rootfs/build-rootfs.sh --version 1.0.0 --arch x86_64 --from-dir /path/to/rootfs --out dist
```

本地验证用于检查打包脚本、清单与确定性输出；正式 arm64 产物由云端工作流构建并校验 ELF 架构。

## Python 3 与容器原生工具

自本版构建脚本起 rootfs 额外内置 Python 3，供容器原生工具运行时 `wmb-tool` 使用：

- 版本：Alpine v3.25.1 main aarch64 的 `python3=3.14.11-r0`，完整依赖闭包按 APKINDEX 解析并固定：
  `libbz2=1.0.8-r6`、`libexpat=2.11.0-r0`、`libffi=3.8.3-r0`、`libpanelw=6.6_p20261114-r0`、
  `mpdecimal=4.0.1-r0`、`sqlite-libs=3.54.1-r1`（`libssl3`/`libcrypto3`/`libncursesw`/`readline`/
  `xz-libs`/`zlib`/`libgcc`/`libstdc++`/`musl`/`ncurses-terminfo-base` 已在原有固定清单中）。
- **尚未构建并发布新的 rootfs 包**：`app/src/main/assets/linux-env.json` 的版本、地址、体积与 SHA-256 暂不变；
  待云端工作流构建 `wizard-rootfs-*` 并通过校验后再回填。
- 兼容当前已发布的 rootfs：App 每次环境就绪时检查容器 `/usr/bin/python3`，缺失时通过现有 apk 镜像逻辑
  一次性安装 `python3`（失败时记录退出码、`apk-python.log` 尾部与软件源诊断，`LinuxEnv.pythonDiagnostic()`）；
  安装期间 `wmb-tool` 不可用会被工具目录识别为明确的「容器工具运行时尚未就绪」错误，不会静默丢失或被当作空目录。
- 每次环境就绪时把 APK 内 `assets/tools/wmb-tool` 投放到 `/usr/local/bin/wmb-tool`（可执行），
  并把 `assets/tools/preload/<name>/` 的预置工具包首次投放到全局 `/var/lib/wizard/tools/<name>/`；
  `.seeded` 记录已投放工具名（用户删除或修改后不复活，后续新增预置工具继续投放），
  `.preload.tsv` 记录播种时的内容哈希，用于识别「App 预置且未改动」的受信任工具。
  工作区工具位于 `/root/.wizard/tools/<name>/`，同名覆盖全局；暂存目录 `/root/.wizard/tools/.staging/<name>/`。

## App 接入

`app/src/main/assets/linux-env.json` 的 `rootfs` 字段包含：

- `version`：rootfs 版本，预置成功后会写入 rootfs 的 `/var/lib/wizard/.runtime`
- `alpine`、`postgres`、`pgvector`：界面展示与兼容性说明
- `url`、`sha256`、`size`：GitHub 直连地址与校验信息
- `mirrors`：GitHub 前缀代理线路；设置里关闭公共下载镜像时只使用直连地址

产物更新后把真实的 SHA-256、体积与 URL 回填到清单；应用更新逻辑会忽略 `rootfs-*` 标签，避免环境包发布被误判为应用新版本。

## 预置、升级与数据保护

- 首次安装：下载校验后解包到暂存目录，检查内置 PostgreSQL 与 pgvector 文件；预置前先在 rootfs 的 `passwd`/`group` 补齐运行 uid，准备 `/var/lib/wizard` 与 PGDATA 目录权限；组件齐全时只在本机执行 `initdb`、配置、启动、建库建表与 schema 迁移，不默认调用 `apk add`。
- 旧环境包：缺少内置组件时保留镜像与官方源安装兜底；仍失败时把退出码、超时标记、缺失组件、软件源与 `apk.log` / `initdb.log` / `postgres.log` 尾部写入错误详情，不会出现空白报错。
- 升级 rootfs：替换前校验旧 PGDATA 主版本，把 `/var/lib/wizard`（含 `pgdata` 与记忆数据）复制进新 rootfs 暂存目录并逐文件校验路径、类型、体积与 SHA-256；旧环境目录暂存用于回滚。
- 技能与工具：每次环境就绪时把 APK 内的 `wmb-skill` 投放到 `/usr/local/bin/wmb-skill`，`wmb-tool` 投放到 `/usr/local/bin/wmb-tool`；随包技能只在首次投放时复制到 `/var/lib/wizard/skills`，随包预置工具包只在首次投放到 `/var/lib/wizard/tools`（已有同名不覆盖，删除后不复活，内容哈希记录在 `.preload.tsv` 供受信任判定）。全局技能与全局工具随 `/var/lib/wizard` 在 rootfs 升级时保留。
- 旧品牌迁移：旧环境的 `/var/lib/riolu` 在首次运行或 rootfs 升级时迁移到 `/var/lib/wizard`；记忆数据库/表在 schema 5 迁移为 `wizard_*` 名称，旧数据保留。
- 幂等与回滚：初始化或迁移失败时删除新环境并恢复旧环境与旧预置标记；成功后才清理备份。数据库已运行时跳过启动，升级后 `.runtime` 与清单版本不一致会重新执行幂等迁移。
