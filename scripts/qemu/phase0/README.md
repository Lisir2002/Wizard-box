# QEMU Phase 0：真机可行性验证

Phase 0 只验证 `QemuVmRuntime` 依赖的最短系统链路：**QEMU TCG 启动 → 直接内核 + initramfs → 9p 共享 → 按卷标挂载 ext4 数据盘 → QMP 动态端口转发 → Guest HTTP → virtio-serial WAG1 Guest Agent 握手与 exec.run → 优雅退出**。不包含 GPU/热调度、MediaCodec 看屏、ADB 桥和正式镜像管理。

## 已验证结果（宿主 x86_64 QEMU 11.1.2 TCG，4 vCPU）

执行脚本：`run-host-verify.py`，报告：`phase0-host-report.json`。

| 验证项 | 结果 |
| --- | --- |
| 内核启动到 `WMB_PHASE0_READY` | 5.08 s（Linux 7.3.0 aarch64，2 vCPU / 2 GB） |
| 9p 共享 / ext4 数据盘 | `host_mount=ok`、`share_mark=ok`、`data_mount=ok` |
| QMP `query-status` / 动态 `hostfwd_add` / `hostfwd_remove` | 通过；移除后端口立即不可达 |
| Guest HTTP `:8080/phase0` 经宿主转发访问 | 通过；`workspaceMounted=true`、`dataMounted=true` |
| Guest Agent HELLO / PING / `exec.run` | HELLO 374 ms；`uname -a` 38 ms |
| virtio-balloon | 通过（无报错） |
| 总耗时（含退出清理） | 5.69 s |

> 宿主验证里数据盘曾固定写 `/dev/vdb` 失败：virtio-blk 枚举顺序与 `-device` 添加顺序相反，`vdb` 实际是空系统盘。已改为按 ext4 卷标 `wmb-data` 识别（`init`），不再依赖 `vda/vdb` 顺序。

## 组成与构建

工作目录约定为 `/tmp/wmb-phase0`（可覆盖 `BUILD_ROOT`）。

1. **内核**：Linux 7.3，NDK clang `LLVM=1 ARCH=arm64 defconfig` + `qemu_kernel.config`，产物 `out/vmlinuz`（gzip 后 15 MB）。本阶段 defconfig 全量编了约 47 分钟、Image 41 MB，只适合 Phase 0；Phase 1 必须换成最小化 `tinyconfig`/精简配置内核。
   - `build-kernel.sh`
2. **最小 initramfs + Guest Agent**：Alpine 3.25.1 minirootfs + 静态 Go Agent（WAG1 协议），产物 `out/initramfs.cpio.gz`（9.8 MB，APK 内改名为 `initramfs.cpio` 以避开 aapt 对 `.gz` 的解压缩改名的特殊处理；内容仍是 gzip，由内核 `CONFIG_RD_GZIP` 解压）。
   - `build-initramfs.sh`
3. **Android ARM64 QEMU**：QEMU 11.1.2，交叉依赖 pcre2 10.44 / libffi 3.4.6 / glib 2.82.5 / pixman 0.44.2 / attr 2.5.2 / libucontext / iconv+shm+jmp shim；补丁：`rt` 非必需、9p-marshal 去 `st_*_nsec`、禁用 ivshmem、协程改用无 PAC 的 `_qemu_setjmp/_qemu_longjmp`。
   - 产物 `qemu-android-out/libqemu-system-aarch64.so`（38 MB，strip 后）、`libslirp.so`（1.1 MB，soname 改为 `libslirp.so`）
   - 校验：`LOAD` 对齐 `0x4000`（16 KB 页），PIE 可执行，NEEDED 仅 `libslirp.so/libz.so/libm.so/libdl.so/libc.so`。
   - `build-android-qemu.sh`（约 15–25 分钟，需 NDK 27、meson、ninja、patchelf）
4. **装入 APK**：`prepare-apk-assets.sh` 把 `out/vmlinuz`、`out/initramfs.cpio.gz`（APK 内为 `initramfs.cpio`）、`qemu-android-out/*.so` 与最小 ext4 磁盘（`wmb-system` 16 MB、`wmb-data` 32 MB，含 `.wmb-data`）放入 `app/src/main/assets/qemu/phase0/` 与 `app/src/main/jniLibs/arm64-v8a/`。这些生成物不入库（见根 `.gitignore`）。

## App 内探针

入口：**Linux 环境页 → QEMU 虚拟机 · Phase 0 → 运行 Phase 0 验证**。

- 纯 Kotlin 参数协议：`app/src/main/java/com/wizard/wmb/linux/qemu/QemuPhase0{Protocol,Args,Probe}.kt`
- 探针释放资产到 `filesDir/linux-vm/phase0/{images,disks,run,logs}`；报告写到 `filesDir/linux-vm/phase0/report.json`，串口与 QEMU 日志在 `logs/`，不上传。
- 探针对 Guest HTTP 使用原始 TCP 发 HTTP/1.0 请求，避免 `targetSdk 35` 默认禁止明文 HTTP 的策略影响 `127.0.0.1` 探针。
- 宿主工作区：`getExternalFilesDir(null)/WizardMagicBox/workspace`，与 Phase 1 的共享目录位置一致。

## 真机注意事项（待装 APK 验证）

- `libqemu-system-aarch64.so` 与 `libslirp.so` 依赖 `useLegacyPackaging = true` 解压到 `nativeLibraryDir` 并具备执行权限；若设备上 QEMU 无法启动，先看卡片上的 `logTail` 与 `qemu.log`。
- 探针需要约 1.5 GB 可用内存与约 200 MB 私有存储（资产 73 MB 复制 + 运行盘）。
- Phase 0 进程在探针结束时会 `quit` 退出；Phase 1 才会引入常驻 `QemuVmRuntime`、`RuntimeRouter` 与 `WorkspaceCoordinator`。

## 真机首轮验证记录

首版探针 APK 在真机上已通过 QEMU TCG 启动、9p 共享、ext4 数据盘、QMP 端口转发、Guest HTTP、Agent HELLO 与 PING；仅在 `exec.run` 报 `argv required`。根因是 Android `org.json.JSONObject.put(String, Object)` 不会自动把 `Collection` 包装成 `JSONArray`，Kotlin `listOf(...)` 被序列化成字符串导致 Guest 反序列化 `[]string` 失败。已改为显式 `JSONArray().put("/bin/uname").put("-a")`，重新打包为 `execfix` 验证包。


## Phase 1 升级（正式运行时 MVP）

Phase 0 探针已验证通过，Phase 1 把同一套系统链路升级为常驻的 `QemuVmRuntime` 并接入 Linux 环境页：

- `guest-agent/main.go` 升级为正式 WAG1 Guest Agent：保留 HELLO/PING/`exec.run`/HTTP `/phase0` 兼容，新增 `exec.start/write/resize/signal`、`job.list/status/wait/attach`、`fs.*`、`service.*`、`package.index/query`、`proc.list`、`net.listen`、`share.*`、`system.info/syncClock/shutdown`；非 TTY 使用独立进程组与 stdin 队列，TTY 使用 `/dev/ptmx` 并支持窗口调整。
- `init` 更新：挂载 9p 后把 `/mnt/host/workspace` bind 到 `/root`；数据盘按 `wmb-data` 卷标挂载后调用 `resize2fs` 在线扩展；先输出 `WMB_PHASE1_READY`，继续输出 `WMB_PHASE0_READY` 兼容 Phase 0 探针。
- `build-initramfs.sh`：新增 Python newc 打包器（无 `cpio` 的构建机可回退），并从 Alpine 3.25 仓库提取 `resize2fs` 及其运行库（e2fsprogs-extra/libs、libblkid/libuuid/libcom_err/libeconf）到 initramfs；产物约 6.6 MB。
- App 侧：`LinuxRuntimeHost` 同时持有 `ProotRsRuntime`（极速模式）与 `QemuVmRuntime`（虚拟机模式），通过 `DefaultRuntimeRouter` 按任务类别路由，状态机彼此独立；Linux 环境页的 QEMU 卡片展示 VM 状态、启停与端到端自检（启动、流式 exec、文件往返、内存/数据盘信息）。
- 资产约定：`BundledVmImageManager` 把 APK 内 `qemu/phase0/{vmlinuz,initramfs.cpio,system.ext4,data.ext4}` 释放到 `files/linux-vm/images/phase1-0` 与 `disks/`，后续 Phase 2 替换为远端 `system-v*`/`initramfs-v*` Release 资产。
