# Apple 实验环境（内置 iDroid）

`实验室 → Apple 实验环境` 是 MagicBox 内置的独立实验环境入口。它基于开源项目
[tiann/iDroid](https://github.com/tiann/iDroid) `v0.14.0`（commit `80bc3041164a58d7b3b6eb9b5d65a943c41d2015`，GPL-3.0-or-later），
Android 壳、资源、预编译原生库与运行时资产全部编入同一个 APK，**不依赖外部安装 iDroid App**。

## 入口与使用

1. 打开 MagicBox 底部「实验室」Tab，点击「Apple 实验环境」进入管理页。
2. 首次使用点击「开始配置并下载系统」，进入内置 `SetupActivity`（运行在 `:idroid` 进程）：
   设备/GPU 检查、解除子进程限制、从 Apple 服务器按需下载固件（约 11 GB）。
3. 固件准备好后，管理页会显示「已准备好」，点击即可启动 `MainActivity` 进入 iOS 界面；运行中可「返回 Apple 环境」。
4. 管理页可进入内置设置页、停止环境（结束 `:idroid` 进程树）或删除已安装系统（仅清理 `files/apple`，带二次确认）。

## 进程与数据隔离

MagicBox 与内置 iDroid 位于同一个 APK、同一个 Android UID，无法做到独立 UID 沙盒；隔离边界是进程级 + 存储级：

- **独立进程**：iDroid 的 `MainActivity`、`SettingsActivity`、`SetupActivity`、`BackgroundService`、
  `DownloadService`、`IdroidControlService`、ContentProvider 全部固定 `android:process=":idroid"`；
  手表侧 `WatchActivity` 及 `KeepAlive` 固定在 `:idroid_watch`。
- **主进程短路**：`WizardApp.attachBaseContext` 通过 `/proc/self/cmdline` 识别进程；主进程完全不直接引用 iDroid 类，
  `IDroidBridge` 只做文件状态查询与显式组件 Intent。`:idroid` / `:idroid_watch` 进程通过反射调用
  `IdroidProcess.onCreate` / `wrapResources` 后直接 return，不创建 `AppContainer`、不启动 QEMU/Linux、VPN、ADB、对话数据库或后台协程。
- **独立数据目录**：iDroid 代码中的 `getFilesDir()` / `getCacheDir()` 已统一迁移到 `IdroidProcess.filesDir` /
  `cacheDir`，即 `files/apple/` 与 `cache/apple/`；固件、日志、GPU 缓存都收拢在此，不读写 `files/linux`、`files/linux-vm`。
- **独立原生库路径**：iDroid 的 `libikernel.so`、`libfwprep.so`、`libidroidpanel.so`、GPU/Metal 组件等全部放在
  `idroid/src/main/jniLibs/arm64-v8a/`，由 `:idroid` 进程的 `nativeLibraryDir` 拉起；主进程只读状态，不加载其原生库。
- **进程内控制**：管理页通过 `IdroidControlService`（`:idroid` 进程）调用 iDroid 自身的 `Kernel.shutdownAll()`
  与 `Kernel.deleteSystem()`；`IdroidProcess.isGuestRunning` 通过扫描 `/proc/*/exe` 判断 `libikernel.so` 是否存活。
- 单个 APK 内无法使用独立 UID/独立 SELinux 域；这是与 QEMU 虚拟机进程树、文件、参数完全分离的方案，不等同于系统级沙盒。

## 代码结构

| 路径 | 作用 |
| --- | --- |
| `idroid/` | 独立 Gradle library 模块：iDroid `v0.14.0` Java 源码（包名改为 `com.wizard.wmb.idroid`）、资源、assets、15 个 arm64 原生库、运行时 jars |
| `idroid/src/main/java/com/wizard/wmb/idroid/IdroidProcess.java` | `:idroid` 进程入口、`apple` 数据目录、语言包装、固件/运行状态、内部 Activity 启动与停止/删除指令 |
| `idroid/src/main/java/com/wizard/wmb/idroid/IdroidControlService.java` | `:idroid` 进程内停止/删除系统控制服务 |
| `idroid/src/main/AndroidManifest.xml` | iDroid 组件清单：进程归属、authority 改名、移除 LAUNCHER/外部分享入口 |
| `app/src/main/java/com/wizard/wmb/apple/IDroidBridge.kt` | 主进程唯一桥接面：状态查询、启动、停止、删除、打开链接 |
| `app/src/main/java/com/wizard/wmb/apple/IDroidEnvironment.kt` | 版本/进程/数据目录常量与设备条件评估 |
| `app/src/main/java/com/wizard/wmb/ui/screens/IDroidScreen.kt` | 内置环境管理页 |
| `app/src/main/java/com/wizard/wmb/WizardApp.kt` | 多进程识别、`attachBaseContext` 早期日志/崩溃捕获、`:idroid` 反射入口与资源语言包装 |
| `idroid/src/main/java/com/wizard/wmb/idroid/IdroidLog.java` | iDroid 模块统一日志入口，经宿主 `Host` 桥接写入 `WizardLogger`，无宿主时回退 logcat |

构建要点：

- `idroid/build.gradle.kts`：`compileSdk 37`、`minSdk 24`、`abiFilters arm64-v8a`、`useLegacyPackaging = true`；
  `hidden-api.jar` / `androidx-annotation` 为 `compileOnly`，Shizuku、hiddenapibypass 为 `implementation`。
- 主清单 `android:extractNativeLibs="true"`：iDroid 需要直接 `exec` 已解压到 `nativeLibraryDir` 的 `libikernel.so` 等可执行 `.so`。
- `app/proguard-rules.pro` 保留 `com.wizard.wmb.idroid.**`、`moe.shizuku.**`、`rikka.shizuku.**`、`rikka.sui.**`、
  `org.lsposed.hiddenapibypass.**`，避免 R8 裁剪 JNI/反射/Provider 所需类。
- 已停用上游 `UpdateCheck` 的联网与外部 APK 引导；构建中若上游发布新版本不会跳出安装外部应用提示。

## 预编译组件说明

当前构建环境没有 macOS/Xcode，无法从源码完整重建 ikernel、reims-vgpu、Metal bundle、daemons 等 Apple 平台工具链产物，
因此 `idroid/src/main/jniLibs/arm64-v8a/*.so`、`idroid/src/main/assets/*` 与 `idroid/libs/*.jar` 直接取自 iDroid
`v0.14.0` 官方 Release APK 中对应的预编译产物；Android 端 194 个 Java 源文件已使用上游源码重新编译。
后续在 macOS 环境可按上游 `CMakeLists.txt` / `docker/` 重建原生库并替换同名文件，Java 侧无需改动。

## 开源合规

- `idroid/` 整体按 GPL-3.0-or-later 分发；许可证全文 `licenses/iDroid-LICENSE.txt`，修改说明与预编译来源 `licenses/iDroid-NOTICE.md`。
- 按上游 `TRADEMARKS.md` 要求：包名改为 `com.wizard.wmb.idroid`，移除独立桌面入口，保留图案（Android 机器人抱苹果）
  的启动画面 `BootAnimation` 已替换为中性三点脉冲圆环，欢迎/关于文案改为 MagicBox 内置环境说明。
- `licenses/iDroid-TRADEMARKS.md`、`licenses/iDroid-runtime-jars-LICENSES.txt` 与上游 `assets/NOTICES.txt` 随 APK 一并分发；
  `THIRD_PARTY_NOTICES.md` 增加了 Apple 实验环境条目。
- Apple 固件不随 APK 分发，由用户在首次配置时从 Apple 服务器下载；MagicBox 与 Apple、iDroid、Google 均无关联。

## 已知限制与验证

- 仅支持 `arm64-v8a`；主应用支持 Android 7.0+（API 24+），但 Apple 实验环境需要 Android 11+（API 30+），且内核/子进程限制、GPU 与内存条件由内置向导进一步检查。
- 设备需要约 50 GB 可用空间完成下载与解包，固件下载与首次启动耗时较长；后台/电池优化设置在白名单外可能导致中断。
- 当前交付环境没有可用的 ADB 真机，仅完成 Debug/Release 编译、R8 产物类保留检查、签名校验与全量 JVM 单测；
  首次真机下载固件与启动 iOS 需要在目标设备上实际验证。


## 性能协调与显示修复（2026-12-30）

- **原生运行库升级**：`libreims_vgpu.so`、`libikernel.so`、`libgpuhost.so`、`libvulkan_panfrost.so`、`libvulkan_freedreno.so`、
  `libfwprep.so`、`libhook_impl.so`、`libreims_vgpu_compile.so` 更新到上游官方预发布包 `beta 0.14.0-33-g62705f51`：
  - 合入 #5842：修复 `metal2vulkan` 在无 `nullDescriptor` GPU 上 `samples_beside()` 的 fetch-tail occupancy 采样黑块，
    解决 Mali 系统驱动下 iOS 设置页、App 资源库、控制中心 Liquid Glass/背景模糊被渲染成黑色的问题（无需切 PanVK 牺牲性能）。
  - 合入 FramePace CPU/GPU deadline 分离、固定优先级线程保留 QoS（#5850）、Mali r44p1 compute pipelines、
    PanVK 内存池与延迟 `tess_heap`、最多两个 swap 等待显示等性能/内存优化。
- **高刷新率上限**：`Gpu.allowedRate` 同步上游 #5644 修复，厂商把本应用限制在 120 Hz 时不再被 144/165 Hz 面板
  模式带高，降低 GPU 填充率与发热；`AUTO` 驱动与显示质量继续走 iDroid 按设备档位的自动策略。
- **MagicBox 与 Apple 环境互斥让出资源**：`IDroidScreen` 在启动/进入 Apple Activity 前调用
  `LinuxRuntimeHost.onAppleEnvironmentForeground()`：QEMU 已就绪且没有活跃会话时通过 QMP 暂停 2 vCPU、把 balloon 收到 768 MiB
  并释放虚拟机 WakeLock/保活前台服务；虚拟机仍在启动时最多等待 20 秒，就绪后立即暂停。返回 MagicBox（`ON_RESUME`）
  调用 `onAppleEnvironmentLeft()` 恢复 vCPU 与内存，避免 QEMU 后台启动/常驻抢走 `:idroid` 的 CPU/GPU 与内存带宽。
  息屏暂停逻辑与 Apple 暂停互不覆盖：Apple 让出期间不因屏幕点亮而误恢复虚拟机。

## 性能、显示与交互配置（2026-12-30）

- **共享配置**：MagicBox 的 Apple 实验环境页写入 `files/apple/wizard-config.properties`，`:idroid` 进程按文件修改时间读取，避免跨进程 SharedPreferences 缓存不一致；多数配置在下次启动 Apple 环境时生效。
  - `perf_mode`：`auto` / `performance` / `battery`。`performance` 强制 2× 渲染并保留设备刷新率，`battery` 强制 2× 渲染且把刷新率上限收到 60 Hz，`auto` 沿用内存/GPU 档位的自动策略。
  - `glass_compat`（默认关）：默认保留 GPU 模式下 iOS 原生 Liquid Glass 高级材质；开启后写入 iOS「降低透明度」，改用纯色/低透明材质以降低合成开销（处理极端兼容场景）。
  - `bottom_nav`（默认开）：iPhone/iPad 底部显示 35dp 四键导航栏（返回上一级 / 主屏 / 多任务 / 关机），独立占据底部安全区。
  - `neutral_color`（默认开）：标准色温，忽略原彩显示/夜览与暖色环境光传感器带来的整体偏黄，关闭后恢复 iDroid 原生色温行为。
  - `back_previous`（默认开）：Android 返回键、返回手势与左右边缘返回转发为 iOS 上一级返回；`enableOnBackInvokedCallback=true` 让 Android 14+ 真正走现代返回回调。
  - `gesture_shield`（默认开）：iPhone/iPad 自动请求 Android 固定屏幕，屏蔽系统主屏/多任务/通知栏手势；首次进入需在系统确认框点「固定」。
  - `double_swipe_status`（默认开）：单次顶部下滑交给 iOS；连续两次顶部下滑临时解除固定并显示 Android 状态栏约 6 秒，结束后恢复固定屏幕。
  - `pacga_fast`（默认开）：缺少 `paca/pacg` 时默认移除 `--pacga-trap`，走 `fwprep` 离线地址认证改写与 `ikernel` PACGA SipHash 缓存桩；关闭后恢复逐条 SIGILL 调试路径。该方案只是软件指令级模拟，不等同硬件 PAC 性能。
- **关机/停止回实验室**：`:idroid` 的关机、关闭所有实例、停止服务统一通过 `WizardHost.returnToAppleLab` 发送 `com.wizard.wmb.action.OPEN_APPLE_LAB`，宿主 `MainActivity` 接收后直接打开 Apple 实验环境页并关闭其他覆盖页。快捷操作新增「MagicBox 实验室」入口。
- **底部导航栏材质与布局**：`AppleNavBar` 为 35dp 独立底栏，宿主用 `Device.navigationRoom` 计算底栏占位。guest 规格不得低于 `ikernel` 原生 stock 下限（`844/390` 偶数点，否则 `configure_display()` 会打印 usage 并以状态 2 退出）；底栏造成的窄缝由 `PanelView` 在底栏上方小幅横向铺满，iOS 画面完整结束在底栏上方，不裁切、不遮挡设置搜索栏、Dock 或键盘。底栏不再用 `PixelCopy` 采样 GPU 画面判主题：`AppleNavBar` 在后台单线程每 200ms 调 `GuestAppearance` 直接读取 guest 偏好（`.GlobalPreferences.plist` 的 `AppleInterfaceStyle` 与 `com.apple.uikitservices.userInterfaceStyleMode.plist` 的 `UserInterfaceStyleMode`/`MostRecentAutomaticMode`，每次按内容重新读取，不做 mtime/size 缓存），变化后切回主线程立即重绘；浅色为 `#F2F2F7` 浅色玻璃，深色为 `#1C1C1E` 深色玻璃。中央保留 Liquid Glass 胶囊（18dp 水平留白、3dp 垂直留白、20dp 图标）与细高光/描边。关机键确认后立即 `unpinIfPinned()` / `WizardHost.releaseScreenPin` 解除屏幕固定，再 `Kernel.shutdownAll` 并返回 Apple 实验室。实验室内页使用「运行 / 性能 / 显示交互 / 维护」四段 Tab + 弹窗收纳长内容。
- **向导状态栏**：`ImmersiveMode` 改为保留状态栏、只隐藏导航栏；legacy 分支不再设置 `SYSTEM_UI_FLAG_FULLSCREEN`。
- **原生运行库**：继续同步上游 beta 最新原生库（`libikernel.so` 更新到 14:10 构建，含 Mali r44p1 compute pipeline 修复 #5753、fetch-tail occupancy 黑块修复 #5842、Turnip 图标/滑块黑块修复 #5785 与内核 IPC 修复）；设置页部分图标（如蓝牙）不显示属于上游已修复的 Mali/Turnip 渲染问题，新包内置修复后的运行库。

## 日志与崩溃诊断

- **全进程接入**：`WizardApp.attachBaseContext` 在 `Application.onCreate` 与任何 Provider / Activity 之前初始化 `WizardLogger`
  与 `CrashHandler`，主进程、`:idroid`、`:idroid_watch` 全部生效；崩溃快照额外带进程名与崩溃前最近 120 条日志。
- **按进程分文件**：主进程写 `files/logs/app-YYYY-MM-DD.log`，Apple 主环境写 `apple-YYYY-MM-DD.log`，手表侧写
  `apple-watch-YYYY-MM-DD.log`；崩溃快照为 `crash-<进程前缀>-<时间戳>.log`。各进程独立文件避免并发写冲突，
  日志页 `tailLines` 合并读取全部 `.log`（含 `crash-*`）。
- **iDroid 日志桥**：模块内 55 个 Java 文件的 `android.util.Log` 调用统一改为 `IdroidLog`；`:idroid` 进程启动时
  `WizardApp` 以动态代理安装 `IdroidLog.Host`，把 `IdroidLog.d/i/w/e/wtf` 转发进 `WizardLogger` 的环形缓冲、滚动文件与
  logcat 策略。未安装宿主（脱离 MagicBox 调试模块）时回退原生 logcat。
- **关键锚点**：进程附加/`Application.onCreate`、`IdroidProcess.onCreate`（数据目录、固件与运行状态）、
  `SetupActivity` / `MainActivity` / `SettingsActivity` 创建销毁、`Kernel.boot` / `shutdownAll`、
  `IdroidControlService` 停止/删除动作、`IdroidProcess` 启动与失败均记录 INFO/WARN/ERROR。
- **启动加固**：移除主进程对 `IdroidProcess` 的编译期直接引用（改为纯文件状态查询 + 显式类名 Intent / 反射），
  避免主进程在启动期加载 iDroid 类触发隐藏 API / 类校验问题；`:idroid` 初始化异常会被 `CrashHandler` 落盘为
  `crash-apple-*.log` 并保留完整异常栈，供安装后直接从运行日志页导出。
- **启动诊断快照**：`files/apple/startup-report.txt` 由 `StartupReport` 写入，记录每次启动开始与
  `gpu-required` / `launch-failed` / `guest-ended` / `guest-failed` / `gpu-exited` 阶段、退出码、运行时长、
  `ikernel.reboot` 标记，以及 `ikernel.log`、`gpu-host.log` 尾部；Apple 管理页在环境未运行时显示并支持一键复制，
  运行日志页也会合并展示这三份原生输出（以 `apple/<文件名>` 标签、标准日志行格式）。
- **宿主任务保护**：内置环境中 `MainActivity` / `SetupActivity` / `SettingsActivity` / `WatchActivity` 的内部跳转
  不再使用 `finishAndRemoveTask()` 与 `FLAG_ACTIVITY_CLEAR_TASK`（改用 `finish()` / `FLAG_ACTIVITY_CLEAR_TOP`），
  避免 iDroid 关闭面板、切换设备或启动向导时把 MagicBox 主任务一起移除而直接回到桌面。
- **启动阶段静默退出处理**：若 `ikernel` 在尚未进入 iOS 主屏前以 halt 状态结束，`MainActivity` 不再关闭任务，
  而是在面板内显示失败原因，同时主进程 Apple 页面读取 `startup-report.txt` 给出完整诊断。

## 启动阶段原生 JNI 绑定与兜底诊断

- `libidroidpanel.so` 导出固定 JNI 符号 `Java_dev_idroid_panel_DisplayLink_*`、`Java_dev_idroid_panel_AvcProtocol_packNative`、`Java_dev_idroid_panel_CameraYuv_sameBytes`、`Java_dev_idroid_panel_VideoFrames_*`，类名和包名不能随源码迁移到 `com.wizard.wmb.idroid` 后直接改名。
- 业务实现保留在 `com.wizard.wmb.idroid`，由 `dev.idroid.panel` 下的 `DisplayLink`、`AvcProtocol`、`CameraYuv`、`VideoFrames` 作为 JNI 符号锚点；DisplayLink 的原生回调（`onFrameSize`、`onLayerShown`、`onColorApplied`、`applyWithColor`）由锚点类转发回业务类，R8 必须保留 `dev.idroid.panel.**`。
- 启动链路追踪写入 `files/apple/startup-trace.txt`：主进程记录 `launch-request` / `launch-issued`，`:idroid` 记录 `idroid-attach`、`idroid-onCreate-*`、`main-onCreate`、`main-onResume`、`boot-thread-requested`。Apple 页“最近启动诊断”按崩溃快照 → 启动链路 → 启动报告 → Apple 进程日志尾部合并展示，因此即便崩溃发生在 `Kernel.boot` 之前也会留下可复制现场。
