# Wizard MagicBox QEMU 虚拟机系统层设计（当前实现）

> 状态：QEMU-only 已落地（2026-12-28）。应用只保留 QEMU 虚拟机一种 Linux 引擎，已移除 proot-rs 极速模式；
> 本文档与 `docs/qemu-vm-interfaces.md` 描述当前代码的真实结构与接口。

## 1. 目标与范围

### 1.1 目标
- 在 Android App 进程内以独立子进程运行一台 ARM64 Alpine Linux QEMU 虚拟机，作为应用唯一的 Linux 执行环境。
- shell、文件工具、apk_tool、job、端口转发、终端、内置 PostgreSQL/pgvector 记忆库与 Skill 脚本统一通过 Guest Agent 进入同一台虚拟机执行。
- 系统镜像从 GitHub Release 下载并校验为持久 `system.ext4`；用户数据保存在独立的 `data.ext4` 数据盘，升级系统镜像不覆盖记忆、数据库、站点与工作区。
- 应用启动时自动拉起虚拟机并初始化记忆库；未安装系统镜像时只展示下载/安装入口。
- 运行期稳定性：Guest Agent 断线可恢复（重连 + `job.attach`）、QEMU 异常退出有限自动重启、后台前台服务 + WakeLock 保活、运行指标与诊断包导出。

### 1.2 明确不做
- 不提供 proot-rs / 轻量模式 / 双引擎切换；`engine` 参数仅为兼容旧调用保留，一律落到 `QEMU_VM`。
- 不迁移旧 proot 框架的用户项目数据；不缓存或保留旧 rootfs 目录（安装时清理）。
- 不提供 UEFI/BIOS、GPU、音频、USB、VNC/SPICE；不做虚拟机快照/热迁移。

## 2. 总体架构

```text
UI / Tools / Terminal / MemoryDbRuntime
                 │
        LinuxRuntimeHost（唯一宿主门面）
          ├─ RootfsStore           系统镜像下载/校验/安装为 system.ext4
          ├─ WorkspaceStore        应用私有工作区 + 共享目录映射
          ├─ RootfsVmImageManager  VmPaths / manifest / 数据盘 ensureDataDisk / 系统盘原子切换
          ├─ QemuVmRuntime         状态机、启动/停止、heartbeat、自动重启、会话表、指标/诊断
          │    ├─ QemuLauncher     libqemu-system-aarch64.so 子进程与启动参数
          │    ├─ QmpClient        QMP 建连、query-status、hostfwd_add/del、quit
          │    ├─ GuestAgentClient virtio-serial UNIX socket 上的 WAG 协议客户端
          │    ├─ QemuExecSession  单次 exec/job 会话（流式输出、stdin、信号、断线重连）
          │    ├─ VmRestartPolicy  3 次/10 分钟滑窗 + 指数退避
          │    └─ VmDiagnostics    日志尾部、crashes.jsonl、诊断 zip 导出
          ├─ AndroidWorkspaceShareManager  9p 共享目录准备与权限检查
          ├─ PersistentPortForwardManager  port-rules.json + QMP hostfwd
          ├─ VmKeepAliveService + PARTIAL_WAKE_LOCK 后台保活
          └─ VmCommandRunner / RuntimeManager / DefaultRuntimeRouter 上层统一调度
                 │
        QEMU guest（virtio-serial: org.wizard.agent）
          └─ wmb-agent (Go)：exec.start / exec.run / job.* / fs.* / service.* / package.* / proc.* / net.* / share.*
```

包结构（`app/src/main/java/com/wizard/wmb/linux/`）：
- `qemu/`：QEMU 运行时、启动器、QMP、Guest Agent 客户端与协议、会话续传、重启策略、指标、诊断、镜像管理、数据盘布局、端口转发、9p 共享、稀疏文件拷贝。
- `runtime/`：`LinuxRuntimeHost`（宿主门面）、`LinuxRuntime`（统一接口）、`RuntimeManager` / `DefaultRuntimeRouter`（引擎路由，仅 QEMU）、`VmCommandRunner`（流式命令执行）、`VmKeepAliveService`（前台保活服务）、运行时模型与策略。
- `LinuxSession` / `SessionTransport`：终端 PTY 的宿主抽象；`RootfsStore`、`WorkspaceStore`、`MemoryDbProvision`、`MemoryDbRuntime`、`SkillProvisioning`：镜像、工作区、记忆库与技能。

## 3. 进程模型与生命周期

### 3.1 进程隔离
- `libqemu-system-aarch64.so` 在独立子进程中运行，工作目录为应用私有 `files/linux-vm` 相关目录；宿主仅通过 QMP UNIX socket 与 Guest Agent virtio-serial socket 与它通信。
- 宿主死亡或进程被杀后，VM 磁盘与 `data.ext4` 保留；下次启动由 `RootfsVmImageManager` 校验 marker/manifest 后重新拉起。
- 前台服务 `VmKeepAliveService`（`foregroundServiceType="specialUse"`，subtype `linux_vm_keepalive`）在 QEMU 处于 `Preparing/Booting/Ready/Degraded` 时由 `LinuxRuntimeHost.syncBackgroundKeepAlive()` 启动，并同时持有 `PARTIAL_WAKE_LOCK`（tag `wmb:qemu-vm`）；进入 `Stopping/Stopped/Error/NotInstalled` 立即释放并停止服务。

### 3.2 状态机（`RuntimeState`）

```text
NotInstalled ──安装镜像──> Stopped ──start()──> Preparing(phase/detail)
                                               └─> Booting(startedAt)
                                                    ├─> Ready(startedAt, imageVersion, workspaceMode)
                                                    │     ├─ 心跳连续 3 次超时 ─> Degraded(reason) ──重连成功──> Ready
                                                    │     ├─ 非预期退出 ─> Preparing("自动重启…", 退避) ──> Booting
                                                    │     └─ stop() ─> Stopping(graceful) ─> Stopped
                                                    └─ 启动失败/超限 ─> Error(code, message, recoverable, detail)
```

- `Preparing.phase`：`LOCKING` → `VERIFYING_IMAGES` → `CHECKING_DISKS` → `PREPARING_WORKSPACE` → `STARTING_QEMU`。
- `Error.code`：`IMAGE_MISSING / IMAGE_CORRUPT / DISK_FULL / DISK_ALLOC_FAILED / QEMU_LAUNCH_FAILED / QEMU_CRASHED / BOOT_TIMEOUT / AGENT_TIMEOUT / AGENT_DISCONNECTED / WORKSPACE_UNAVAILABLE / WORKSPACE_MOUNT_FAILED / STOPPED_BY_USER / HOST_KILLED`。
- 同一时刻只有一个 VM：`QemuVmRuntime` 用 `opMutex` 串行化 start/stop/自动重启。

### 3.3 启动流程
1. `LOCKING`：检查进程/状态占用，准备由 `RootfsVmImageManager.prepare()` 若未安装则下载校验并写入 `system.ext4` 与 marker。
2. `VERIFYING_IMAGES` → `CHECKING_DISKS`：`ensureDataDisk()` 准备/校验 `data.ext4`（默认 8GB 稀疏文件，支持在线扩容）。
3. `PREPARING_WORKSPACE`：`AndroidWorkspaceShareManager` 校验 9p 共享模式并准备共享根。
4. `PerformancePolicy.beforeStart` + `CoexistencePolicy` 计算有效 `RuntimeConfig`（默认 2 vCPU / 2048MB）。
5. `STARTING_QEMU`：`QemuLauncher` 组装并拉起 QEMU（kernel/initrd/system.ext4/data.ext4/net user/9p hostshare/virtio-serial agent/QMP/serial log）。
6. `Booting`：启动退出监听，等待内核就绪（串口标记 + 超时 `BOOT_TIMEOUT_MS=90s`）。
7. QMP `connect` + `query-status` 确认 `running`；Guest Agent `connect()` + `agent.hello` 握手（校验 workspace/data 挂载）。
8. `prepareGuestDataDisk()` 校验/初始化数据盘目录布局；`system.syncClock` 对齐 guest 时钟。
9. `PersistentPortForwardManager.restoreAll()` 恢复端口规则（QMP `hostfwd_add`）。
10. 记录 `VmBootTimings`（镜像准备、数据盘、工作区、QEMU 启动、内核启动、QMP、Agent 握手、数据布局、端口恢复、总耗时）→ `Ready` → 启动心跳。

### 3.4 停止流程
- 用户 `stop(graceful=true)`：取消待执行的自动重启、清空重启计数与 `autoRestartEnabled` → `Stopping` → 停止心跳 → 通过 Agent `system.shutdown` 等优雅关机（`GRACEFUL_SHUTDOWN_MS=8s`）→ 超时则 QMP `quit` + 进程终止 → 关闭 agent/qmp、释放端口租约、终结所有活跃会话 → `Stopped`。
- `graceful=false` 直接终止进程并完成同样清理。

### 3.5 崩溃恢复与自动重启
- `startExitWatcher` 监听 QEMU 进程退出；若退出发生在 `Stopping/Stopped/Error` 属于预期停止，直接忽略。
- 否则视为非预期退出：置空进程、关闭心跳/agent/qmp、释放端口租约、失败所有活跃会话，记录 `VmCrashInfo`（时间、退出码、退出前状态、运行时长、是否重启、退避延迟、日志尾部）到 `diagnostics/crashes.jsonl`。
- 自动重启由 `VmRestartPolicy` 决定：默认 `maxRestarts=3`、`windowMs=10min`、`baseDelayMs=2s`、`maxDelayMs=30s`，每次退避翻倍（2s→4s→8s），窗口内用滑动时间戳计数，超过上限后进入 `Error(QEMU_CRASHED, recoverable=false)` 并停止重启。
- 若自动重启的 `doStart()` 在启动阶段失败：累计下一次尝试计数；遇到不可恢复错误（`IMAGE_MISSING/IMAGE_CORRUPT/DISK_ALLOC_FAILED/WORKSPACE_UNAVAILABLE/WORKSPACE_MOUNT_FAILED`）立即停止重试并进入 `Error`；其余失败按下一档退避继续，直到窗口上限。
- 用户手动 `start()` 或 `stop()` 都会重置策略与取消待执行的重启任务；仅当 `autoRestartEnabled=true`（成功启动后）才允许自动重启。

### 3.6 Guest Agent 心跳、断线与 `job.attach` 恢复
- 心跳每 `HEARTBEAT_INTERVAL_MS=5s` ping 一次，记录 `lastHeartbeatRttMs` 作为指标；连续 3 次失败进入 `Degraded`，随后每轮尝试 `agent.connect()` 重连，成功后回到 `Ready`。
- `GuestAgentClient` 断线会调用 `failAll("AGENT_DISCONNECTED")`：所有流 inbox 收到 Error、所有 pending 请求失败；重连时 `connect()` 新建 reader/writer 并递增 generation。
- `QemuExecSession` 在 `job.wait` 收到 `AGENT_DISCONNECTED` 时不终结会话，仅标记 `detached=true` 并保留输出字节位置 `stdoutConsumed/stderrConsumed`。运行时在心跳重连成功后（或每次心跳发现 detached 会话时）调用 `reattachSessions()`：
  - 向 guest 发 `job.attach(jobId, lastStdoutSeq, lastStderrSeq)`；
  - guest 返回 `stdoutTailBase64/stderrTailBase64`、`*StartSeq`、`*Gap`、流 id 与 job 状态；
  - `JobAttachPlanner` 根据已消费位置计算补发数据：缓冲可覆盖则只补缺失尾部（不重复、不丢失），不足则上报 `ExecEvent.OutputGap(stream, lostBytes)` 并补发整个缓冲；实时流帧按 seq 去重/裁剪（`gateChunk`）；
  - 重新订阅流并等待 `job.wait`；`JOB_NOT_FOUND`（任务已随旧会话丢失）时以错误终结会话。
- 外部也可直接调用 `QemuVmRuntime.attachJob(jobId)` 附着已存在的 job（已存在活跃会话则复用并在 detached 时先 reattach）。

## 4. QEMU 基线配置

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
  -drive if=none,id=sys,file=<disks>/system.ext4,format=raw,cache=writeback,discard=unmap,aio=threads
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

约束：默认 2 vCPU / 2048MB；不使用 UEFI/BIOS、GPU、音频、USB、VNC/SPICE；内核命令行固定静态 IP，guest `/etc/resolv.conf` 指向 `10.0.2.3`；共享目录使用 QEMU 内置 9p（无需 virtiofsd）；QEMU 版本固定，构建产物满足 Android 16KB 页对齐，GPLv2 源码/声明写入 `THIRD_PARTY_NOTICES.md` 与发布说明。

## 5. 镜像、磁盘与共享工作区

### 5.1 宿主目录布局（`files/linux-vm/`）

```text
files/linux-vm/
  manifest.json              当前系统镜像版本、校验摘要、数据盘格式
  port-rules.json            持久化的端口转发规则
  images/<version>/          内核、initramfs、system.ext4 等下载/校验产物
  disks/
    system.ext4              持久系统盘（原子替换，旧版可回滚）
    system.marker.json       系统盘安装标记
    data.ext4                持久数据盘（默认 8GB 稀疏，可扩容）
  backups/                   旧版系统盘与备份
  run/  qmp.sock agent.sock vm.pid
  logs/ launch.txt qemu.log serial.log agent.log
  diagnostics/  crashes.jsonl  wmb-vm-diagnostics-<ts>.zip
```

系统盘与数据盘都是整盘 raw ext4（无分区表），直接作为 virtio-blk 设备：

| 盘 | 设备 | 标签 | 内容 | 生命周期 |
| --- | --- | --- | --- | --- |
| 系统盘 | `/dev/vda` | `wmb-system` | Alpine 3.25.1、OpenRC、基础包集、wmb-agent、guest 初始化脚本 | 可写持久化，随版本替换并保留旧版可回滚 |
| 数据盘 | `/dev/vdb` | `wmb-data` | 数据库、站点、记忆数据（`/var/lib/wizard`）、缓存、包世界记录 | 永久保留，系统升级不删除 |

数据盘扩容：宿主持有进程锁分配目标大小，guest 内检测到块设备变大后 `resize2fs` 在线扩容；不支持缩容。

### 5.2 系统镜像构建
- 由 `scripts/rootfs/build-rootfs.sh` 与 `scripts/qemu/phase0/`（build-kernel / build-initramfs / build-system-image / guest-agent / guest-rootfs）产出内核、initramfs、`system.ext4` 与校验清单。
- 产物使用独立 `qemu-vm-v<version>` Release 资产，由 GitHub Actions 构建；应用清单 `app/src/main/assets/qemu-vm.json` 记录版本、URL、镜像源、各文件 SHA-256 与体积。
- 应用侧复用断点续传、镜像回退与 SHA-256 校验；安装时清理旧 rootfs 目录，不保留 proot 数据。

### 5.3 Guest 目录与数据保留
- 系统盘根文件系统为 Alpine rootfs；数据盘挂载在 `/data`（`VmPathConstants.DATA_MOUNT`），首次启动由 guest init 检查 `wmb-data` 文件系统，必要时 `mkfs.ext4` 并创建目录，通过 bind mount 映射：

| Guest 路径 | 数据盘路径 | 说明 |
| --- | --- | --- |
| `/var/lib/mysql` | `/data/mysql` | 用户项目 MariaDB 数据 |
| `/var/lib/postgresql` | `/data/postgres` | 用户项目 PostgreSQL 数据 |
| `/var/lib/wizard` | `/data/wizard` | 内置记忆库（PostgreSQL 19 + pgvector）、运行目录与技能 |
| `/var/www` | `/data/www` | 网站目录 |
| `/etc/nginx`、`/etc/php85`、`/etc/php83`、`/etc/mysql` | `/data/etc/<name>` | 业务配置 |
| `/root/.cache`、`/root/.npm`、`/root/.composer`、`/root/.pip`、`/root/.local/share` | `/data/caches/<name>` | VM 本地缓存 |
| `/root/.ssh`、`/root/.adb`、`/root/.wizard` | `/data/private/<name>` | 私有密钥和内部状态，不进入共享盘 |

### 5.4 共享工作区规范
- 共享根：`/sdcard/Documents/WizardMagicBox/`（`SHARED` 模式需用户显式授予公共目录权限，缺失时启动前明确阻止并提示，不静默切换）；`LOCAL` 模式使用应用私有目录 `WorkspaceStore`，不依赖公共目录（当前默认）。
- `WizardMagicBox` 目录以 9p `mount_tag=hostshare` 挂到 guest `/mnt/host`（`VmPathConstants.HOSTSHARE_GUEST`）；guest 内工作区 `/root`（`DEFAULT_WORKSPACE_GUEST`）bind 到对应宿主工作区，其他工作区通过 `/mnt/host/workspaces/<id>` 访问。
- 共享根与 `workspaceId` 映射由 `AndroidWorkspaceShareManager` 统一管理；数据库文件、socket、锁文件、缓存、密钥不进入共享区；禁止符号链接逃逸；guest 侧写文件使用临时文件 + 原子 rename。
- 9p 元数据性能有限，环境页提示不要在 `/root` 内直接放 `node_modules`、`vendor` 等大量小文件，缓存路径由环境变量指向 `/data/caches`。
- 重置 VM 或升级系统盘不删除共享目录；卸载 App 也不主动删除公共目录。

### 5.5 升级与回滚
1. 停止虚拟机（`qemu.stop(graceful=true)`，45s 超时保护）；
2. `RootfsStore` 下载新镜像并校验，`RootfsVmImageManager` 原子替换 `disks/system.ext4` 与 marker；
3. 保留旧系统盘到 `backups/` 可回滚；
4. 启动新系统，等待 Guest Agent 执行幂等首次启动初始化与数据盘挂载检查；
5. 失败则恢复旧系统盘并重启，记录回滚原因。数据盘 `data.ext4` 全程不动。

## 6. Guest 系统与 Guest Agent

### 6.1 Guest 启动与服务
- 内核 + initramfs 启动后由 init 脚本挂载 `wmb-system`（`/`）与 `wmb-data`（`/data`），完成数据盘首次格式化/目录映射，按 `/etc/init.d` 启动 OpenRC 服务并拉起 `wmb-agent`。
- `wmb-agent` 打开 `/dev/virtio-ports/org.wizard.agent`，直接读写 WAG 帧；宿主重连 socket 后 agent 继续用新连接发送帧。

### 6.2 Guest Agent 职责与协议
- 帧格式：`WagProtocol` 帧头（type/flags/seq/streamId/length/payload），大端序；支持 `HELLO/HELLO_ACK/REQUEST/RESPONSE/STREAM_DATA/STREAM_END/EVENT/PING/PONG`。
- 请求按自增 id 关联响应；流数据帧带流内字节 `seq`（用于断线续传去重/缺口判断）；job 输出环形缓冲 256KB。
- RPC 方法：`agent.hello/ping`、`system.info/syncClock/shutdown`、`exec.run/start/write/resize/signal`、`job.list/status/attach/wait`、`fs.stat/list/read/write/rename/delete/mkdir`、`service.list/status/action/logs`、`package.index/query`、`proc.list`、`net.listen`、`share.status/remount`。
- `job.attach` 返回 job 描述、流 id、`stdoutTailBase64/stdoutStartSeq/stdoutGap`、`stderrTailBase64/stderrStartSeq/stderrGap`；对已退出 job 同样可附着并返回退出码。

### 6.3 服务与探测统一
- 工具层的服务管理优先走 `apk_tool(action="service")`/`job`（QEMU 内 OpenRC/MariaDB 初始化、启动、ping 验证），文件与进程探测统一走 Guest Agent 的 `fs.*`/`service.*`/`proc.*`/`net.*`，避免在宿主重复实现。

## 7. 网络、端口转发与安全边界

### 7.1 SLIRP 网络
- QEMU user-mode 网络固定 `10.0.2.0/24`，guest `10.0.2.15`，网关/宿主别名 `10.0.2.2`，DNS `10.0.2.3`；guest 对外访问经由 QEMU SLIRP。
- 端口转发：`PersistentPortForwardManager` 持久化规则到 `port-rules.json`，启动时通过 QMP `hostfwd_add` 恢复；运行时增删规则先登记宿主端口租约（`DefaultPortRegistry`）再下发 QMP，转发仅绑定 `127.0.0.1`。UI 提供本地预览链接。
- 工具侧端口接口：`port` 工具（`list/add/remove`）与 `qemu.*` 共用同一持久化管理器。

### 7.2 安全边界
- 端口转发仅监听本机回环，不暴露局域网；工作区共享根禁止符号链接逃逸；Guest 内以 root 运行，但宿主侧工具的文件读写仍做路径/大小/类型校验。
- 诊断导出不包含工作区文件内容，仅包含摘要、崩溃记录与日志尾部；引导/输出日志中不写入用户密钥。

## 8. 可观测性与诊断

- **运行指标**（`QemuVmRuntime.metrics(): VmRuntimeMetrics`）：
  - 状态标签、PID、活跃会话数；
  - 宿主 QEMU 进程 RSS 与瞬时 CPU（`HostProcMetrics` 解析 `/proc/<pid>/statm`、`/proc/<pid>/stat`，`HostProcessSampler` 按两次采样计算 CPU%）；
  - guest 内存总量/可用、数据盘已用/总量、uptime（`system.info`）；
  - 端口规则数、Agent 心跳延迟（`lastHeartbeatRttMs`）、10 分钟窗口内自动重启次数；
  - `VmBootTimings` 最近一次启动各阶段耗时、`VmCrashInfo` 最近一次崩溃。
- **诊断导出**（`VmDiagnostics.exportDiagnostics(summaryExtra)`）：生成 `diagnostics/wmb-vm-diagnostics-<ts>.zip`，包含 `summary.json`（状态、指标、启动耗时、崩溃摘要、autoRestart 状态、端口规则数等）、`manifest.json`、`port-rules.json`、`crashes.jsonl` 与 `logs/{qemu,serial,agent,launch}.log` 尾部（单文件 256KB 上限）。
- **崩溃记录**：`diagnostics/crashes.jsonl` 逐行 JSON（`VmCrashInfo`），最多保留 50 条，供自动重启决策留痕与诊断导出。
- **UI**：Linux 环境页「运行指标与诊断」卡片每 5 秒刷新指标，展示状态、PID、RSS/CPU、guest 内存、数据盘、端口/会话数、心跳延迟、10 分钟重启次数、最近启动耗时与最近崩溃；提供「刷新指标」「导出诊断包」「分享诊断包」（FileProvider + ACTION_SEND，`file_paths.xml` 暴露 `linux-vm/diagnostics/`）。
- **后台保活**：`LinuxRuntimeHost.syncBackgroundKeepAlive()` 在状态变化时同步 WakeLock 与 `VmKeepAliveService` 前台服务，避免后台冻结/回收导致 VM 掉线。

## 9. 性能策略
- `DefaultPerformancePolicy` 根据宿主 `ActivityManager.MemoryInfo` 调整 vCPU/内存/并发；`DefaultCoexistencePolicy` 在宿主内存紧张时降低配置（只限制重任务并发，不拒绝启动）。
- 所有启动阶段记录耗时到 `VmBootTimings`，便于回归对比；QEMU 参数 `tb-size`、CPU 型号、`aio/cache` 可在 `QemuLauncher.buildSpec` 中调整，不影响上层接口。

## 10. 分阶段落地与验收
- Phase 0（已完成）：内核/initramfs/system.ext4 构建脚本、Guest Agent 原型、宿主侧 QMP/Agent 连通验证。
- Phase 1（已完成）：`QemuVmRuntime` 状态机、`LinuxRuntimeHost` 接入全部工具、记忆库 VM 内初始化、端口转发、9p 共享。
- Phase 2（本次补齐）：
  - Guest Agent 断线后 `job.attach` 续传（`JobAttachPlanner` + detached 会话表 + 心跳重连触发）；
  - QEMU 异常退出有限自动重启（`VmRestartPolicy`，3 次/10 分钟、指数退避）；
  - 后台保活（WakeLock + `VmKeepAliveService` 前台服务）；
  - 运行指标与诊断导出（`VmMetrics`、`VmDiagnostics`、Linux 环境页诊断卡片）；
  - 清理 AgentToolHost 中旧 proot 死代码（`runShellInProot`、`apkToolInProot`、旧后台任务启动与 apk 修复链）；
  - 单测覆盖 attach 计划/缺口/去重、重启策略、proc 解析与采样、崩溃记录与诊断导出。
- 验收入口：`:app:testDebugUnitTest` 与 `:app:assembleRelease` 通过；真机自检 `runSelfCheck()` 输出内核版本、启动耗时、exec 耗时、内存/数据盘与文件往返结果。

## 11. 已确认约定
- 2026-12-28：仅保留 QEMU 引擎，不迁移旧 proot 用户数据，proot 旧 rootfs/数据不保留兼容包袱。
- 后台保活与自动重启默认开启（自动重启上限 3 次/10 分钟），用户主动 stop 立即取消重启并释放保活资源。
- 诊断包仅包含运行指标与日志尾部，不包含工作区文件内容；不创建 git tag / GitHub Release（由主代理按用户指令发布）。