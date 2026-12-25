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

4. 构建 Android 绑定库（输出包含 `libgojni.so` 的 AAR，应用内 `app/libs/mihomo.aar` 即此产物）：

   ```bash
   gomobile bind -target=android/arm64 -androidapi 26 -tags "with_gvisor" \
     -ldflags "-X github.com/metacubex/mihomo/constant.Version=<版本号>" \
     -o mihomo.aar ./mobile
   ```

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
