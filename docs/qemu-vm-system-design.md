# Wizard MagicBox QEMU 虚拟机系统层设计

- 状态：设计草案 v0.1（2026-12-28）
- 范围：QEMU 虚拟机运行时的系统层设计；GPU、MediaCodec、看屏调度、热感知调度不在本阶段实现，只预留接口。
- 关联文档：[QEMU 虚拟机系统层接口定义](qemu-vm-interfaces.md)、[Linux 环境 rootfs 构建与维护](linux-rootfs.md)

## 1. 目标与非目标

### 1.1 目标

在 Android 非 root 应用内提供一套可长期维护的 QEMU 虚拟机运行时：

1. 面向 ARM64 Android 8+（minSdk 26），不依赖 pKVM、AVF、SoC 白名单或额外虚拟化权限；
2. 运行完整 Linux 内核与用户态（Alpine 3.25.1 + OpenRC），支持真实 `/proc`、cgroups、挂载命名空间、overlayfs 和后续容器能力；
3. 与现有 proot 运行时共享同一套工具层、工作区和业务数据模型，上层工具不感知引擎差异；
4. 系统盘可升级、可回滚，业务数据盘与宿主共享工作区不被升级/重置误删；
5. 网络、端口转发、日志、状态机、崩溃恢复、诊断可观测；
6. 为后续 GPU 调度、看屏管线、宿主 ADB 桥和 AVF 加速预留清晰接口，但不把未来能力耦合进系统层。

### 1.2 本阶段明确不做

- 不做 GPU 能力识别与 GPU 调度；
- 不做 `MediaCodec` 看屏、`PhoneAdbBridge`、无线调试 UI；
- 不做 QEMU `virtio-gpu` / virgl / Vulkan；
- 不做 AVF/pKVM 后端；
- 不默认提供图形桌面、音频、USB 透传、GPU 直通；
- 不把 QEMU 链接进 App 主进程，也不在 guest 内执行手机 ADB 控制逻辑。

### 1.3 引擎定位

- **QEMU VM 模式**：全功能 Linux 引擎，下一阶段的建设重点；
- **proot-rs 模式**：保留为极速轻量模式，处理短命令、快速探测和 QEMU 未启动时的兜底；
- 两个引擎实现同一套 `LinuxRuntime` 接口，由设置页显式选择；是否默认切到 QEMU 由 Phase 2 验收后决定，不在系统层写死。

## 2. 总体架构

```text
UI / Agent Tools / Terminal / Jobs
              │
         LinuxRuntime API
              │
   ┌──────────┴──────────┐
   │                     │
QemuVmRuntime       ProotRsRuntime（极速模式）
   │
   ├─ QemuLauncher       组装参数、启动独立 QEMU 进程、收集退出状态
   ├─ QmpClient          QMP socket：状态、balloon、端口转发、退出
   ├─ GuestAgentClient   virtio-serial 帧协议：exec/PTY/Job/服务/文件/探测
   ├─ VmImageManager     镜像组件下载、校验、系统盘/数据盘、升级回滚
   ├─ WorkspaceShare     宿主共享目录 ↔ guest /root、/mnt/host
   ├─ PortForwardManager SLIRP hostfwd 规则、localhost 端口
   ├─ VmDiagnostics      日志、启动阶段耗时、崩溃恢复、诊断包
   └─ PerformancePolicy  资源策略接口（当前固定配置，后续接 GPU/热调度）
              │
   ┌──────────┴──────────────────────────────┐
   │        QEMU 子进程（App UID）           │
   │  virtio-blk: system.ext4 / data.ext4    │
   │  virtio-net + SLIRP                     │
   │  virtio-serial: guest agent             │
   │  9p: 宿主共享目录                        │
   │  virtio-rng / virtio-balloon            │
   └─────────────────────────────────────────┘
              │ virtio-serial
      Guest: wmb-agent（VM 内 root）
              │
      OpenRC 服务 / PTY / Job / apk / 文件系统
```

宿主侧 `PhoneAdbBridge`、GPU 调度、看屏管线以后作为独立宿主模块接入，只通过 `HostBridge` 接口约定与 guest 通信；系统层不包含它们。

## 3. 进程模型与生命周期

### 3.1 进程隔离

- QEMU 作为独立子进程运行。可执行文件按 Android W^X 规范打包为 `libqemu-system-aarch64.so`，放在 `nativeLibraryDir`，由 App 直接启动；
- App 前台服务持有 VM 生命周期与通知栏状态；QEMU 崩溃不会直接带崩 UI、网络工具或后续 ADB 桥；
- guest agent 作为 VM 内 OpenRC 服务运行；宿主通过 QEMU virtio-serial chardev socket 连接；
- 单实例锁保证同一数据盘不会被两个 QEMU 进程同时挂载。

### 3.2 状态机

```text
NOT_INSTALLED
     │ 安装/校验镜像
     ▼
  STOPPED ──启动──> PREPARING ──> BOOTING ──> READY
     ▲                  │             │         │
     │                  │             ├──> DEGRADED（QEMU 存活，agent 断连）
     │                  ▼             ▼
     └──────────────  ERROR  <──── STOPPING
```

`ERROR` 至少包含以下原因码：

| 原因码 | 含义 |
| --- | --- |
| `IMAGE_MISSING` | 镜像组件未安装 |
| `IMAGE_CORRUPT` | 校验失败或文件缺失 |
| `DISK_FULL` | 可用空间不足/扩容失败 |
| `DISK_ALLOC_FAILED` | 创建或格式化数据盘失败 |
| `QEMU_LAUNCH_FAILED` | QEMU 进程启动失败 |
| `QEMU_CRASHED` | QEMU 异常退出 |
| `BOOT_TIMEOUT` | 内核/系统启动超时 |
| `AGENT_TIMEOUT` | guest agent 未就绪或握手失败 |
| `AGENT_DISCONNECTED` | 运行中 agent 失联（可恢复时进入 DEGRADED） |
| `WORKSPACE_UNAVAILABLE` | 共享目录无权限或不存在 |
| `WORKSPACE_MOUNT_FAILED` | 9p 挂载失败 |
| `STOPPED_BY_USER` | 用户主动停止 |
| `HOST_KILLED` | App 或系统终止了 QEMU/宿主进程 |

### 3.3 启动流程

1. `PREPARING`
   - 获取单实例锁；
   - 校验系统盘、内核、initramfs；
   - 检查数据盘，不存在时创建稀疏文件（默认大小见配置）；
   - 检查共享工作区权限与目录（共享模式）；
   - 生成 QEMU 参数快照，清理遗留 pid/socket。
2. 启动 QEMU 子进程，记录 PID、参数摘要、stdout/stderr/serial 日志；
3. 连接 QMP，执行 `qmp_capabilities` 和 `query-status`；
4. `BOOTING`：等待 guest agent `hello` 握手，超时时间由 Phase 0 实测后写入配置（初始占位 60s）；
5. agent 确认根文件系统、数据盘挂载、网络、共享挂载状态；
6. 恢复持久化的端口转发规则，检查关键服务；
7. 进入 `READY`，记录各阶段耗时；
8. 若运行中共享挂载掉线，由 agent 上报事件并在恢复后重新挂载；`SHARED` 模式在启动前缺少公共目录权限时仍按设计明确阻止启动。

### 3.4 停止流程

1. 通知 guest agent 停止接受新会话，尽力优雅关闭它托管的会话和 OpenRC 服务；
2. 请求 guest 内 `poweroff`，等待 QEMU 进程退出；
3. 超时依次使用 QMP `quit`、`SIGTERM`、`SIGKILL`；
4. 记录退出方式（graceful / timeout / killed）；
5. 下次启动由 ext4 journal 自动恢复；若连续异常退出，进入错误诊断而不是无限重启。

### 3.5 崩溃恢复

- `QemuLauncher` 监听子进程退出、信号和 stderr；
- QEMU 非预期退出时写入诊断记录（时间、原因、最后日志尾、磁盘剩余空间、最近操作）；
- 用户期望运行时允许有限自动重启（默认上限 3 次/10 分钟，指数退避）；
- 镜像损坏、磁盘满、连续启动失败时停止自动重启，展示 `ERROR` 原因和处理建议；
- 系统触发 LMK 或 App 被杀后，重启恢复只依赖磁盘与元数据，不依赖内存状态。

## 4. QEMU 基线配置

Phase 0 先按以下基线验证，再根据实测调整：

```text
libqemu-system-aarch64.so
  -machine virt
  -accel tcg,thread=multi
  -cpu max
  -smp 2
  -m 2048
  -kernel <images>/<version>/vmlinuz
  -initrd <images>/<version>/initramfs
  -append "console=ttyAMA0 root=/dev/vda rw rootwait net.ifnames=0 ip=10.0.2.15:10.0.2.2:255.255.255.0::eth0:off"
  -drive if=none,id=sys,file=<disks>/system-<version>.ext4,format=raw,cache=writeback,discard=unmap,aio=threads
  -device virtio-blk-device,drive=sys
  -drive if=none,id=data,file=<disks>/data.ext4,format=raw,cache=writeback,discard=unmap,aio=threads
  -device virtio-blk-device,drive=data
  -netdev user,id=net0,net=10.0.2.0/24,host=10.0.2.2,dhcpstart=10.0.2.15
  -device virtio-net-device,netdev=net0
  -virtfs local,path=<sharedRoot>,mount_tag=hostshare,security_model=none,id=hostshare
  -chardev socket,id=agent,path=<run>/agent.sock,server=on,wait=off
  -device virtio-serial-device
  -device virtserialport,chardev=agent,name=org.wizard.agent
  -device virtio-rng-device
  -device virtio-balloon-device
  -display none
  -serial file:<logs>/serial.log
  -qmp unix:<run>/qmp.sock,server=on,wait=off
```

约束：

- vCPU 默认 2，内存默认 2048MB；低内存设备配置可降到 1 vCPU / 1024MB；
- `tb-size`、CPU 型号、`aio` 模式、`cache` 模式作为 Phase 0 调参项，不改上层接口；
- 不使用 UEFI/BIOS、GPU、音频、USB、VNC/SPICE；
- 内核命令行固定静态 IP 与 DNS，不依赖 DHCP 超时；guest 内 `/etc/resolv.conf` 指向 `10.0.2.3`；
- 共享目录第一阶段使用 QEMU 内置 9p（不需要额外 virtiofsd/vhost-user 进程），后续再评估 virtiofs；
- QEMU 版本固定并记录来源，构建产物按 Android 16KB 页对齐要求打包；GPLv2 源码/声明义务写入 `THIRD_PARTY_NOTICES.md` 与发布说明。

## 5. 镜像、磁盘与共享工作区

### 5.1 宿主目录布局

```text
files/linux-vm/
  manifest.json              当前启用的系统镜像版本、校验摘要、数据盘版本
  images/
    <version>/
      vmlinuz
      initramfs
      system.ext4
  disks/
    data.ext4                持久数据盘（默认 8GB 稀疏文件，可在设置扩容）
  backups/
    system-<old>.ext4        上一版系统盘，用于回滚
  run/
    qmp.sock
    agent.sock
    vm.pid
  logs/
    serial.log
    qemu.log
    agent.log
  diagnostics/
```

系统盘与数据盘都是整盘 raw ext4（无分区表），直接作为 virtio-blk 设备挂载：

| 盘 | 设备 | 标签 | 内容 | 生命周期 |
| --- | --- | --- | --- | --- |
| 系统盘 | `/dev/vda` | `wmb-system` | Alpine 3.25.1、OpenRC、固定包集、内核模块、wmb-agent、迁移脚本 | 随版本替换，保留旧版可回滚 |
| 数据盘 | `/dev/vdb` | `wmb-data` | 数据库、站点、记忆数据、缓存、包世界记录 | 永久保留，系统升级不删除 |

数据盘默认容量 8GB 稀疏文件，用户可在设置里扩大，宿主增加文件长度后由 guest 内 `resize2fs` 扩展；不支持缩容。

### 5.2 系统镜像构建

- 以现有 `scripts/rootfs/packages.txt` 固定包清单为基础，增加 VM 专用包（至少 `openrc`、`e2fsprogs`）形成 VM 包清单，保持固定版本；
- CI 额外产出 ARM64 Linux 内核 `vmlinuz`、最小 `initramfs`、`system.ext4` 与校验清单；
- 当前 proot rootfs 不包含 OpenRC，VM 镜像单独引入 OpenRC，不反向污染 proot rootfs；
- 所有产物在 `rootfs` 类 Release 之外使用独立 `qemu-vm-v<version>` Release 资产，由 GitHub Actions 构建；
- 应用清单 `app/src/main/assets/qemu-vm.json` 记录版本、URL、镜像源、各文件 SHA-256 与体积，沿用 rootfs 的断点续传、镜像回退和校验流程。

建议的组件清单结构：

```json
{
  "version": "1.0.0",
  "alpine": "3.25.1",
  "qemu": "x.y.z",
  "kernel": {"url": "...", "sha256": "..."},
  "initramfs": {"url": "...", "sha256": "..."},
  "system": {"url": "...", "sha256": "...", "size": 0},
  "dataTemplateSize": 8589934592
}
```

（字段以 `qemu-vm-interfaces.md` 中的模型为准；实际下载地址和哈希在 Release 构建后回填。）

### 5.3 Guest 目录与数据保留

系统盘根文件系统按现有 rootfs 目录组织；数据盘挂载在 `/data`，首次启动创建以下目录并通过 bind mount 映射：

| Guest 路径 | 数据盘路径 | 说明 |
| --- | --- | --- |
| `/var/lib/wizard` | `/data/wizard` | PostgreSQL/pgvector、技能、记忆等业务数据 |
| `/var/lib/mysql` | `/data/mysql` | MariaDB 数据 |
| `/var/www` | `/data/www` | 网站目录 |
| `/etc/nginx`、`/etc/php85`、`/etc/php83`、`/etc/mysql` | `/data/etc/<name>` | 业务配置 |
| `/root/.cache`、`/root/.npm`、`/root/.composer`、`/root/.pip`、`/root/.local/share` | `/data/caches/<name>` | 本地缓存，避免共享盘小文件 I/O |
| `/root/.ssh`、`/root/.adb`、`/root/.wizard` | `/data/private/<name>` | 密钥和内部状态，不放进共享盘 |

首次创建数据盘时，guest init 检查 `/dev/vdb` 是否已有 `wmb-data` ext4 文件系统；没有则由系统盘内 `mkfs.ext4` 格式化并写标签，再创建目录结构。

### 5.4 共享工作区规范

- 宿主共享根：`/sdcard/Documents/WizardMagicBox/`
  - `workspace/`：默认工作区，映射到 guest `/root`；
  - `workspaces/<workspaceId>/`：其他项目工作区；
  - 整个 `WizardMagicBox` 目录以 9p `mount_tag=hostshare` 挂到 guest `/mnt/host`，guest 内 `/root` bind 到 `/mnt/host/workspace`，多工作区通过 `/mnt/host/workspaces/<id>` 访问；
- 共享模式是显式设置：
  - `SHARED`：需要用户显式授予公共目录访问权限；权限缺失时启动前明确阻止并提示，不静默切换；
  - `LOCAL`：`/root` 落在数据盘，不依赖公共目录；用于不希望开放公共目录或权限被拒绝的场景；
- 共享目录只用于源码、配置、文档和输出文件；数据库文件、socket、锁文件、缓存、密钥不进入共享区；
- 主持人文件与 guest root 都是 App UID 映射；禁止通过符号链接逃逸共享根；guest 侧写文件使用临时文件 + 原子 rename；
- 9p 元数据性能有限，UI 在共享模式提示不要在 `/root` 内直接放 `node_modules`、`vendor` 等大量小文件，默认缓存路径由环境变量指向 `/data/caches`；
- 重置 VM 或升级系统盘不删除宿主共享目录；卸载 App 也不主动删除公共目录。

### 5.5 升级、回滚与迁移

升级系统盘：

1. 下载新镜像组件并校验；
2. 通过 agent 停止业务服务、优雅关机；
3. 备份当前 `manifest.json` 与关键业务导出（至少数据盘元数据与 `/etc/apk/world`）；
4. 将旧系统盘移入 `backups/`，原子替换新系统盘；
5. 启动新系统，等待 agent 执行幂等的数据目录/权限/版本迁移；
6. 健康检查通过后提交 `manifest.json`；失败则恢复旧系统盘并重启，记录回滚原因。

proot → QEMU 一次性迁移：

- 将当前 proot 工作区（`LinuxEnvStore.workspaceRoot(workspaceId)`）复制到共享工作区对应目录；
- 从 proot rootfs 导出 `/var/lib/wizard`、`/var/www`、数据库 dump 和站点配置，先在数据盘暂存，再由 guest agent 导入并校验；
- 迁移前保留 proot 环境与备份；迁移失败可继续使用 proot，不清空原数据。

## 6. Guest 系统与 Guest Agent

### 6.1 Guest 启动与服务

- Alpine 3.25.1 + OpenRC；`/sbin/init` 为 OpenRC；
- `wmb-agent` 作为 OpenRC 服务随系统启动；网络静态配置；只默认启用网络与 agent，MariaDB、PostgreSQL、nginx、PHP-FPM 等按用户设置或 agent 请求启动；
- 内核启用：ext4、virtio-blk/net/rng/serial/balloon、9p/9pnet_virtio、overlayfs、cgroup v2、netfilter/nftables、bridge/veth、tun、binfmt_misc；
- 系统盘内写入 `/etc/wizard-vm-release`，记录镜像版本、Alpine、内核、agent 协议版本；数据盘写入 `/data/.wmb-vm-data.json` 记录数据布局版本。

### 6.2 Guest Agent 职责

`wmb-agent` 运行在 VM 内 root 身份，只监听 virtio-serial 字符设备 `/dev/virtio-ports/org.wizard.agent`：

- 执行命令、PTY、后台 Job、信号、退出码与输出流；
- 文件系统操作；
- OpenRC 服务查询、启停与日志；
- 系统信息、磁盘/内存、网络地址、共享挂载状态；
- 包数据库查询缓存（供 `apk_tool` 快检）；
- 时钟同步与优雅关机。

RPC 与帧格式详见 [qemu-vm-interfaces.md](qemu-vm-interfaces.md)。

关键语义：

- **会话持久化**：agent 内保存 PTY 与 job 元数据；宿主断连后重连可列出会话、补发环形缓冲区内的增量输出（环形缓冲区至少 256KB/会话，带序号）；
- **背压**：输出作为带流 ID 的二进制帧发送；宿主读取慢时 agent 限流并丢弃旧流数据或暂停子进程输出，不无限占内存；
- **版本协商**：握手返回 agent 版本、协议版本、能力列表；不兼容时宿主拒绝执行并报明确错误；
- **超时**：握手、心跳、RPC 均有超时；失联进入 `DEGRADED` 并尝试重连，不直接杀 QEMU；
- **安全**：virtio-serial 端口只在虚拟机内部可见，不走网络；宿主校验所有 RPC 响应长度和字段。

### 6.3 服务与探测统一

现有 proot 侧依赖宿主 `/proc` 的服务探针不再适用于 guest。新 `LinuxRuntime` 必须提供：

- `probePackage(name)`：QEMU 走 agent 的包索引缓存；
- `probeProcess(pattern)`：在 guest 内查询 `/proc`；
- `probeListening(port)`：在 guest 内检查监听 socket 或通过端口转发探测；
- `serviceStatus(name)`：走 OpenRC/agent；
- `LocalServiceClaimGuard`、`apk_tool`、Job 全部改用上述探针，不假设宿主能看到 guest 进程。

## 7. 网络、端口转发与安全边界

### 7.1 SLIRP 网络

- QEMU `-netdev user` 提供完整用户态 NAT，guest 固定 `10.0.2.15/24`，网关和宿主映射 `10.0.2.2`，DNS `10.0.2.3`；
- guest 出站互联网和访问宿主桥走 SLIRP，不需要 root，不创建 TAP/虚拟网卡；
- 宿主通过 QEMU QMP/HMP 动态添加 `hostfwd` 映射 guest 端口到 `127.0.0.1:<hostPort>`，默认不监听 `0.0.0.0`，不向局域网暴露；
- `PortForwardManager` 负责端口冲突检测、自动选择可用端口、持久化规则、UI 展示 `http://127.0.0.1:<port>`；
- SLIRP 的 `10.0.2.2` 可访问宿主本机端口，因此宿主桥只监听随机 token 鉴权的专用端点，不能把 App 内其他敏感 localhost 服务裸露给 guest。

### 7.2 安全边界

- QEMU 以 App UID 运行，不获取 root；无 host USB、GPU、音频、块设备直通；
- guest 只能写自己的系统盘/数据盘和显式共享根；`/sdcard` 其他目录不可见；
- 不把 App 私有目录整棵共享给 guest，只共享 `Documents/WizardMagicBox`；
- 共享目录不跟随越界符号链接；数据库文件和 socket 放在数据盘；
- QEMU、内核、Alpine 及 guest agent 版本/哈希记录在诊断信息中；补丁和许可证声明随发布更新。

## 8. 可观测性与诊断

- 日志：`serial.log`（限轮转，例如 2MB×3）、`qemu.log`（stderr/stdout）、`agent.log`、QMP 事件日志；
- 启动时间线事件：`image_verify_ms`、`qemu_spawn_ms`、`kernel_boot_ms`、`agent_ready_ms`、`share_mount_ms`、首次命令 RTT；
- 运行指标：状态、PID、QEMU RSS/CPU、guest 内存使用、磁盘占用与剩余空间、端口规则、agent 心跳延迟；
- 诊断包：最近日志、manifest、QEMU 参数（脱敏）、错误原因码、磁盘检查结果；不包含共享目录内容和密钥；
- UI 的 Linux 环境页显示引擎、镜像版本、状态、启动/停止/重启、端口预览、错误详情和日志入口。

## 9. 性能策略接口（GPU/热调度前置钩子）

系统层只定义接口和固定默认实现，不实现 GPU 调度：

- `PerformancePolicy.beforeStart(config): RuntimeConfig`：当前返回 2 vCPU / 2048MB / 默认磁盘参数；
- `PerformancePolicy.onStateChanged(state, metrics)`：当前记录指标，后续热感知/GPU 调度实现动态 balloon、暂停恢复、线程优先级、端口/服务降载；
- `ResourceController`：暴露 `setBalloon(targetBytes)`、`pause()`、`resume()`；
- `HostBridge`：预留 guest → 宿主的 token 鉴权通道；后续 `PhoneAdbBridge` 和看屏管线独立接入，不进入 QEMU 内核/系统层。

后续 GPU 设计可以在不改变本设计状态机、镜像布局和 Guest Agent 协议的情况下，通过 `PerformancePolicy`、宿主渲染/解码模块与可选 `virtio-gpu` 实验开关接入。

## 10. 分阶段实施与验收

### Phase 0：可行性验证（不改业务）

- [ ] 在真机启动最小 QEMU TCG VM（直接内核启动 + virtio-blk + 串口日志）；
- [ ] 验证 targetSdk 35 / W^X 下 TCG 代码缓存可用；验证 16KB 页对齐和 16KB page-size 设备兼容；
- [ ] 验证 9p 挂载 `/sdcard/Documents/WizardMagicBox`（FUSE 公共存储）读写与权限；
- [ ] 验证 virtio-serial chardev 断线重连、guest agent 会话恢复；
- [ ] 验证 QMP 动态 hostfwd 添加/删除与 balloon；
- [ ] 测量冷启动、热命令 RTT、guest 空闲 CPU/RSS、磁盘 I/O；
- [ ] 验证优雅关机、强杀 QEMU 后 ext4 恢复与数据盘一致性；
- [ ] 验证 PHP、MariaDB、nginx、PostgreSQL、Node、Python 在 VM 内可用，8080 端口能通过 hostfwd 访问；
- [ ] 产出实测报告，回填本设计的超时、参数和验收数值。

### Phase 1：系统层 MVP

- `LinuxRuntime` + `QemuVmRuntime` + `QemuLauncher` + `QmpClient` + `GuestAgentClient`；
- guest 镜像/数据盘首次创建、端口转发、共享模式；
- 终端、`code_execute`、Job、`apk_tool` 基础链路；
- 状态机、错误码、日志与 Linux 环境页；
- proot-rs 适配同一接口，两个引擎可切换。

### Phase 2：可靠性与迁移

- 镜像组件下载、校验、升级回滚、备份与扩容；
- 崩溃恢复、DEGRADED 重连、磁盘满/权限丢失处理；
- proot → QEMU 工作区与业务数据迁移；
- 服务探针统一，`LocalServiceClaimGuard` 回归；
- 全量测试和系统层性能基线报告；冻结系统层后进入 GPU 调度设计。

### 总体验收门槛

- 真机连续冷启动 10 次成功率达到预定基线，启动耗时稳定可解释；
- 优雅停止、强杀后重启、系统盘升级/回滚均不丢失数据盘业务数据；
- `code_execute`、`apk_tool`、静态网页、MariaDB/PostgreSQL 服务与端口预览全部通过；
- 共享目录在系统文件管理器和 guest 之间一致可见，权限/越界访问受控；
- 没有依赖宿主 `/proc` 的探测在 QEMU 模式下误判；
- 任何失败都有明确错误码和可导出的诊断信息。

## 11. 待确认项

1. 数据盘默认容量取 8GB 是否合适（稀疏文件，实际占用按写入增长）；
2. 共享模式默认值：首次启用是否默认要求 `Documents/WizardMagicBox` 授权，拒绝时是否只允许用户显式选 `LOCAL`；
3. QEMU 版本固定点与内核版本固定点，Phase 0 选型后写入清单；
4. 默认引擎切换节奏：Phase 2 验收前保持 proot 为默认、QEMU 为可切换模式，验收后再决定是否默认。