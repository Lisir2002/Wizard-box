# Apple 实验环境（MagicBox 内置 iDroid 修改版）

本目录是 Wizard MagicBox 内置 Apple 实验环境的源码与预编译组件，基于 tiann/iDroid v0.14.0
（commit `80bc3041164a58d7b3b6eb9b5d65a943c41d2015`，GPL-3.0-or-later）。

## 修改说明（与上游 v0.14.0 的差异）

- Android Java 包名由 `dev.idroid.panel` 改为 `com.wizard.wmb.idroid`；Manifest 合并进 MagicBox，
  移除独立 LAUNCHER 入口与外部分享入口，所有组件固定在 `:idroid` / `:idroid_watch` 进程。
- 新增 `IdroidProcess`：由 MagicBox 的 `WizardApp` 在 `:idroid` 进程中调用初始化，跳过 MagicBox 的
  QEMU/Linux 容器、VPN、ADB、数据库初始化；iDroid 数据目录由 `files/` 迁移到 `files/apple/`，
  缓存迁移到 `cache/apple/`，并修正 Authority、进程名与手表进程路径判定。
- 新增 `IdroidControlService`：为 MagicBox 主进程页面提供停止环境与删除已安装系统的进程内指令入口。
- 停用 `UpdateCheck` 的上游 APK 检查/安装提示，避免引导安装外部 iDroid 应用。
- 按上游 `TRADEMARKS.md` 要求更换包名，替换了保留的启动画面图案（`BootAnimation`），并调整欢迎/关于文案为
  MagicBox 内置环境的说明。

## 预编译组件来源

`src/main/jniLibs/arm64-v8a/*.so`、`src/main/assets/*` 与 `libs/*.jar` 取自 tiann/iDroid 官方
Release APK / 源码树中对应的预编译产物与运行库（Android 端壳、ikernel、fwprep、GPU host、Metal bundle、
daemon、音频/相机/手柄插件等）。其中 `libfwprep.so`、`libgpuhost.so`、`libhook_impl.so`、`libikernel.so`、
`libreims_vgpu_compile.so`、`libreims_vgpu.so`、`libvulkan_freedreno.so`、`libvulkan_panfrost.so`
更新自官方预发布包 `iDroid beta 0.14.0-33-g62705f51`（commit `62705f51829114c9cfebbfad99109f5650e58e4e`），
包含 Liquid Glass/背景模糊黑块修复（#5842 fetch-tail occupancy）、FramePace CPU/GPU deadline 分离、
固定优先级线程保留 QoS（#5850）、Mali r44p1 compute pipeline 与 PanVK 内存池等上游性能修复；其余预编译组件
与 Java 端 194 个源文件仍基于 v0.14.0（commit `80bc3041164a58d7b3b6eb9b5d65a943c41d2015`）。当前构建环境
没有 macOS/Xcode，因此复用这些 GPL 兼容的上游预编译组件；其对应源码见上述上游提交，后续可在 macOS 环境
从源码完整重建。

## 许可证

- 本目录源自 iDroid，遵循 GNU GPL v3 或更高版本；全文见 `LICENSE`（并打包进 APK `assets/licenses/iDroid-LICENSE.txt`）。
- 上游名称/图案限制见 `TRADEMARKS.md`（并打包进 `assets/licenses/iDroid-TRADEMARKS.md`）。
- 运行库 jar 的许可汇总见 `LICENSES-runtime-jars.txt`，APK 内 `assets/NOTICES.txt` 同时保留上游完整第三方声明。
