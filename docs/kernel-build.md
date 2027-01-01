# 内核构建说明

应用内的代理内核来自上游 [MetaCubeX/mihomo](https://github.com/MetaCubeX/mihomo)（GNU GPL v3.0）。
本仓库不分发内核源码，发布页 `v*-kernel` 下的内核组件压缩包（如 `kernel-arm64-v8a-1.0.0.zip`）
由上游源码构建；如需对应源码，请取发布该内核时所使用的上游提交或标签（见上游仓库 https://github.com/MetaCubeX/mihomo/tags ），
如未能确认具体提交可在本仓库 Issues 索取。

## 构建步骤

1. 安装 Go（上游当前要求 Go 1.22 或更高版本）与 Android NDK，并准备 `ANDROID_HOME` / `ANDROID_NDK_HOME`。
2. 安装 gomobile：

   ```bash
   go install golang.org/x/mobile/cmd/gomobile@latest
   go install golang.org/x/mobile/cmd/gobind@latest
   gomobile init
   ```

3. 取 mihomo 源码并切换到发布所用的上游标签：

   ```bash
   git clone https://github.com/MetaCubeX/mihomo.git
   cd mihomo
   git checkout <发布所用的上游标签或提交>
   ```

4. 按 CMFA 的内核桥接约定构建 Android 动态库：`libclash.so`（mihomo 核心）与 `libbridge.so`（JNI 桥接，依赖 `libclash.so`），目标 `android/arm64`，最低支持 Android 5.0（API 21），与应用 minSdk 24 兼容。应用不再内置 gomobile AAR 绑定层。

5. 内核组件压缩包包含以下文件，应用下载后先校验整包，再逐个文件核对大小与 SHA-256，最后解压到私有目录：
   - `libclash.so`：mihomo 核心动态库（无 SONAME 的构建需补上 `SONAME=libclash.so`，供 `libbridge.so` 依赖解析）；
   - `libbridge.so`：CMFA 约定的 JNI 桥接库，`DT_NEEDED` 依赖 `libclash.so`；
   - `geoip.metadb`、`GeoSite.dat`、`ASN.mmdb`：GeoIP / GeoSite / ASN 规则数据。

## 更新内核清单

1. 把新的内核组件压缩包（例如 `kernel-arm64-v8a-<版本>.zip`）上传到 `v*-kernel` Release，计算 `bundleSize`、`bundleSha256` 以及包内每个文件的 `name`、`size`、`sha256`。
2. 更新 `kernel.json` 的 `tag`、`url`、`bundleSize`、`bundleSha256` 与 `files` 列表，用仓库的清单签名脚本重新签名生成 `kernel.json.sig`。
3. 同步更新 `app/src/main/java/com/wizard/wmb/vpn/KernelManifest.kt` 里的内置版本信息后发版。

## 许可说明

mihomo 内核未做修改，遵循 GNU GPL v3.0；应用自有代码采用 MIT License，应用整体分发适用 GNU GPL v3.0 或更高版本，
详见仓库根目录 `LICENSE` 与 `THIRD_PARTY_NOTICES.md`。

## 本地 Linux 虚拟机（QEMU）与 Android 7 兼容

`app/src/main/jniLibs/arm64-v8a/libqemu-system-aarch64.so` 与 `libslirp.so` 仍由 NDK API 26 工具链预编译，
它们引用了少量 Android 8.0 才提供给应用的 libc 符号：`hasmntopt`、`nl_langinfo`、`pthread_getname_np`、
`sync_file_range`、`strtod_l`，以及弱符号 `memfd_create`。

为了在 Android 7.0/7.1（API 24/25）上直接运行而不重新构建 QEMU：

- `app/src/main/cpp/android7shim.c` 提供上述符号的兼容实现，随 CMake 一起编译为 API 24 的 `libwmb_android7shim.so`；
- `AndroidQemuLauncher` 仅在 API 24/25 启动 QEMU 时把 `libwmb_android7shim.so` 注入 `LD_PRELOAD`，Android 8.0+ 不加载该兼容层；
- 新增或升级 QEMU/slirp 原生库后，需要用 NDK API 24 的 stub 库重新核对强未定义符号是否都被 `libc`、`libm`、`libdl`、`libz`、`libslirp` 与兼容层覆盖。
