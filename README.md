# Wizard MagicBox

Android 多功能工具箱，包名 `com.wizard.wmb`。界面用 Kotlin + Jetpack Compose，聚合了代理隧道、AI 对话助手、本地 Linux 环境与终端等多组能力；代理内核为 mihomo（mihomo 本体不随源码分发）。

## 功能

### 连接与隧道

- 账号登录与游客模式：不登录也能进入应用，账号相关功能按需登录
- 节点列表、节点测速与收藏；隧道连接、连接期热切换节点，断线状态如实回落
- 分应用代理（全局 / 仅选定 / 排除选定），名单变更后重建隧道生效
- 套餐余量、流量明细、签到
- 内核与应用自身的在线更新：下载中可暂停、继续或取消，暂停保留已下载部分，继续后接着下；大文件分块并行取回再拼装，下好没装的安装包下次进来还能直接安装，装完自动清理

### AI 对话与工具

- 对话列表：本机保存的对话可新建、重命名、置顶、删除、搜索与长按拖动排序；左滑时卡片不动，操作画布从右侧展开（整块不透明）
- 对话聊天：进入对话可接入已启用的 AI 供应商模型流式对话，思考过程单独成块并可折叠，回复支持 Markdown、代码块与数学公式；列表首位有只读的内置「对话流演示」
- AI 供应商设置：支持 OpenAI、Anthropic 与 Gemini 三种上游格式，可配名称、API Key、Base URL、自定义请求头、并发上限与新版接口开关，密钥加密存本机；编辑页底栏可切到「模型」一键拉取模型列表并选默认模型
- 工具调用：模型通过 Code Mode 元工具检索并编写同步 JavaScript 脚本，在沙箱中编排运行命令、读写文件、搜索网页等全部工具，脚本内每次调用都回到宿主执行；写入、运行命令、删除等高风险操作在调用时逐次确认，只读操作直接执行；长时间无进展或纯本地计算过久会挂起等待决策，多步骤脚本可按阶段续跑；脚本、调用的参数、输出与耗时都留在时间线里
- 附件与多模态：图片、长截图切片、视频元数据/抽帧等随工具结果进入多模态上下文；文档正文、压缩包清单、结构化数据均可被解析读取；模型不支持看图时直接返回失败说明，不做降级兜底
- 记忆库：本地 PostgreSQL 19 + pgvector 提供三级作用域记忆，对话结束后提炼会话记忆，全局级提升进入待审批队列

### 本地 Linux 环境与终端

- 本地 Linux 环境：应用内置一套真正的 Linux 用户态（Alpine），模型可以在里面执行命令、读写文件；环境按需下载安装，模型发起的命令只跑在独立私有进程的服务里，服务不可用时直接拒绝，不会退回应用主进程执行
- 终端：完整可用的终端页，交互 shell 直接跑在本地 Linux 环境里，和模型共用工作目录；服务不可用时终端页会标明已切换到兼容模式

### 外观与辅助

- 主题：深浅模式、多套国风配色、字体资源包、四档字号
- 顶栏问号帮助：各页面的说明文字集中在右上角问号里，页面保持清爽
- 运行日志：按级别筛选、关键词搜索、展开堆栈、清空与分享导出

## 技术栈

| 项 | 版本 |
| --- | --- |
| 语言 | Kotlin 2.4 |
| 界面 | Jetpack Compose 1.12 |
| 构建 | AGP 9.5 / Gradle 9.9 |
| SDK | compileSdk 37 / targetSdk 35 / minSdk 24 |
| 目标架构 | arm64-v8a |

## 环境要求

- JDK 17
- Android SDK（compileSdk 37、build-tools 36.0.0）
- 运行设备：Android 7.0（API 24）及以上（QEMU 虚拟机在 Android 7/7.1 上通过随包兼容层运行）；Apple 实验环境需要 Android 11（API 30）及以上
- 本地调试需在 `local.properties` 指定 `sdk.dir`

## 构建

```bash
export JAVA_HOME=/path/to/jdk-17
./gradlew :app:assembleRelease
```

只编译校验可跑 `./gradlew :app:compileDebugKotlin`；跑单元测试用 `./gradlew :app:testDebugUnitTest`。

签名凭据从工程根目录的 `keystore.properties` 读取，该文件与 `keystore/` 均不入库：

```properties
storeFile=keystore/<你的 release 密钥库>.jks
storePassword=...
keyAlias=...
keyPassword=...
```

## 项目结构

| 路径 | 内容 |
| --- | --- |
| `app/src/main/java/com/wizard/wmb/ui/` | 界面：页面、组件、图标、主题 |
| `app/src/main/java/com/wizard/wmb/vpn/` | 隧道服务、内核生命周期与配置 |
| `app/src/main/java/com/wizard/wmb/net/` | 门户接口、线路探测、凭证存储 |
| `app/src/main/java/com/wizard/wmb/data/` | 数据仓库与状态流 |
| `app/src/main/java/com/wizard/wmb/linux/` | Linux 用户态环境、隔离会话与组件 |
| `app/src/main/java/com/wizard/wmb/core/agent/` | Agent 工具定义、纯逻辑解析、提示词与记忆 |
| `app/src/main/java/com/wizard/wmb/log/` | 日志门面、落盘存储、崩溃捕获与日志行解析 |
| `fonts/` | 字体资源包与清单 `fonts.json` |
| `scripts/fonts-manifest.py` | 按 `fonts/` 内容重算清单 |
| `scripts/rootfs/` | Linux 环境 rootfs 的固定包清单、Dockerfile 与构建打包脚本 |
| `docs/terminal.md` | 终端页多标签、常驻快捷键栏与输入条设计说明 |
| `kernel.json` | 内核版本清单 |
| `.github/workflows/release.yml` | 打 tag 自动构建并发布 |
| `.github/workflows/rootfs.yml` | 云端构建 arm64 rootfs 并发布 `rootfs-v*` Release |

## 资源下发与 URL 策略

内核、字体与 Linux 用户态都不进安装包，按清单在运行时下载。

- **应用更新**：更新检查读取 `Lisir2002/Wizard-box` 的订阅流与对应版本 `version.json`，安装包、版本清单与签名都挂在新仓库 Release；清单原文与旁路双签信封（`<清单>.envelope.json`）同线路下载，内置 Ed25519 与 ML-DSA-44 公钥必须同时验签通过才解析；自 versionCode 1 起强制双签，信封缺失或无效均直接失败；旧版 `.sig` 仅继续发布给旧客户端兼容。
- **归档锚点**：仓库根目录 `archive-anchor.json` 与 `archive-anchor.json.envelope.json` 构成长期信任锚点，信封由 Ed25519 + ML-DSA-44 + SLH-DSA-SHA2-192s 三签；客户端启动后后台每 24 小时刷新，验签通过后缓存到应用私有目录，读取时重新验签并拒绝篡改、回滚与同 epoch 替换；网络失败才回退已验证缓存，安全校验失败绝不回退。当前仅完成锚点分发与缓存闭环，尚未门控日常清单验签。
- **字体（新仓库）**：字体清单 `fonts/fonts.json` 与字体包均从新仓库 `main` 分支 raw 地址下载；新增字体只需把压缩包放进 `fonts/`、跑一次 `python3 scripts/fonts-manifest.py`、补上中文名与说明后提交，无需改代码或发版。
- **内核组件**：`kernel.json` 清单与组件压缩包都位于 `Lisir2002/Wizard-box`（清单在 `main`，资产在 Release）；组件包同时包含 VPN 核心库（`libclash.so`、`libbridge.so`）与 Geo 规则数据（`geoip.metadb`、`GeoSite.dat`、`ASN.mmdb`），不在安装包内，首次使用时按需下载。下载把直连与公共代理线路放在一起抢答式探测，哪条先应答先用哪条并缓存几分钟，支持分段线路分块并行取回再拼装，断线换线续传，压缩包整体与包内每个文件都核对大小与 SHA-256 后才部署。
- **Linux 用户态**：rootfs 不随包分发，首次使用时从 `Lisir2002/Wizard-box` Release 下载项目自建的 Alpine 3.25.1 arm64 环境包（`rootfs-v*`，内置 PHP 8.5/8.3、MariaDB 11.8、nginx、PostgreSQL 19 + pgvector、Python 3.14、Node.js 26、Composer 与常用命令行工具（335 个固定版本包））；清单 `app/src/main/assets/linux-env.json` 配置版本、地址、SHA-256、体积与代理线路，支持断点续传，校验通过后解包到暂存目录再替换正式目录。
- **公共下载镜像**：内核、应用更新与 Linux 用户态默认会尝试第三方公共代理下载，代理站可以看到请求地址与访问来源；可在「设置 → 组件管理 → 公共下载镜像」关闭，关闭后只直连 GitHub 与 Alpine 官方源。
- **环境包预置**：rootfs 已带齐数据库组件时先补齐运行时用户条目与记忆库目录权限，再做本机 initdb、配置、启动、建库建表与 schema 迁移，不再默认执行 `apk add`；旧环境包缺少组件时保留镜像与官方源兜底安装，并把退出码、当前 uid、用户条目状态、缺失组件与日志尾部写入错误详情。
- **数据保护**：升级环境包时先校验 PGDATA 主版本，把记忆库数据复制到新环境包目录并逐文件核对路径、体积与 SHA-256，再切换目录；初始化或迁移失败会自动回滚旧环境与原数据。
- **环境包构建**：`scripts/rootfs/packages.txt` 固定全部包版本，`scripts/rootfs/Dockerfile` 校验 PostgreSQL 19/pgvector、PHP 8.5/8.3 与扩展、MariaDB、nginx、Python、Node/npm 与常用命令，`scripts/rootfs/build-rootfs.sh` 支持本地 `--from-dir` 验证，也可由 `.github/workflows/rootfs.yml` 在云端构建并发布；详见 `docs/linux-rootfs.md`。
- Linux 运行环境只保留 QEMU 虚拟机：系统盘、数据盘、内核与 initramfs 由 `rootfs-v*` GitHub Release 统一发布，随包 `assets/linux-env.json` 指向当前版本。

## 发版

> 应用版本、内核（`v*-kernel`）与 rootfs（`rootfs-v*`）的 Release 资产统一发布到 `Lisir2002/Wizard-box`。

1. 修改 `app/build.gradle.kts` 的 `versionCode` 与 `versionName`
2. 在 `CHANGELOG.md` 中把「未发布」一节的改动整理到新的 `## vX.Y.Z` 段落；版本标题行保持纯版本号，否则版本清单解析会多出异常条目
3. 提交后打 tag 并推送

版本号 tag 支持 `vX.Y.Z`、`-rcN`、`-betaN`、`-alphaN` 形式；`v*-kernel` 与 `v*-fonts` 标签不触发应用构建。

发布密钥存放在 GitHub Environment `release` 的 Environment secrets 中（该环境配置 Required reviewers，且仅允许 `v*` 标签部署）。发布工作流拆分为「构建安装包」与「生成清单并发布」两个 job，均引用该环境：

| 名称 | 内容 |
| --- | --- |
| `KEYSTORE_BASE64` | release 密钥库的 base64 |
| `KEYSTORE_PASSWORD` | 密钥库口令 |
| `KEY_ALIAS` | 密钥别名 |
| `KEY_PASSWORD` | 密钥口令 |
| `MANIFEST_SIGNING_KEY` | 清单 Ed25519 私钥 PEM 的 base64 |
| `MANIFEST_MLDSA44_KEY` | 清单 ML-DSA-44 私钥 PEM 的 base64（与 Ed25519 组成双签信封） |

## 网络与安全

- 模型发起的网络请求只允许访问公网 http/https 地址，回环、私网、链路本地与保留地址一律拒绝，重定向逐跳重新校验。
- 应用内 HTTP 客户端关闭了 https 到明文的跨协议重定向；门户请求的重定向每一跳都要求 https 且主机在门户白名单内。
- 退出登录会删除本地订阅配置与运行配置，换账号登录后强制用新账号订阅覆盖；节点收藏与对话记录保留在本机。
- 内核组件、字体与 Linux 用户态资源下载均核对清单中的 SHA-256 后才使用；内核核心库从组件目录动态加载并保持只读，本地 Linux 运行时的原生库直接使用安装包内的原生库目录，由 APK 签名保护，不再复制到应用数据目录。

## 权限说明

权限统一经 `system/AppPermissions.kt` 分级并暴露申请接口（`snapshot` / `state` / `actionFor` / `settingsIntent`），界面与业务入口不各自散落申请逻辑：

- **必须权限**：VPN 隧道授权（系统弹窗）、网络访问与网络状态、前台服务；
- **可选权限**：状态通知（首次启动提示一次，之后可在权限管理开启）、安装应用更新（仅在应用内更新安装时申请）；
- **其他权限**：应用列表可见性（分应用代理）、VPN 服务绑定（服务级保护）。

| 权限 | 分级 | 用途 |
| --- | --- | --- |
| `INTERNET` / `ACCESS_NETWORK_STATE` | 必须 | 访问门户、订阅与发布页，读取网络状态 |
| `BIND_VPN_SERVICE` | 其他（服务绑定） | 系统绑定隧道服务 |
| `FOREGROUND_SERVICE` / `_SPECIAL_USE` | 必须 | 隧道期间前台驻留 |
| `POST_NOTIFICATIONS` | 可选 | 显示隧道状态通知；未授予时不更新状态通知 |
| `REQUEST_INSTALL_PACKAGES` | 可选 | 应用内更新下载完成后交给系统安装器 |
| `QUERY_ALL_PACKAGES` | 其他 | 分应用代理列出可代理的应用，不做其它用途 |

不申请存储、定位、相机、通讯录等敏感权限：日志写入应用专属目录，附件由系统选择器临时授权。

## 清单签名密钥

`ManifestVerifier` 内置 L1 清单信任表：Ed25519 旧公钥 `2026-12-15` 已退出新信封签发、仅用于历史 `.sig` 兼容验签，新发布使用 Ed25519 `2026-12-25` 与 ML-DSA-44 后量子公钥（`wmb-mldsa44-2026-12-25`，1312 字节裸公钥）。当前清单使用域分离双签信封 `wmb-signature-v2`：Ed25519 与 ML-DSA-44 必须同时验签通过；当前版本起强制双签，旧 `.sig` 仅继续发布给旧客户端兼容。L0 长期信任锚点 `archive-anchor.json` 另由 Ed25519 + ML-DSA-44 + SLH-DSA-SHA2-192s 三签保护，客户端内置 SLH-DSA-SHA2-192s 公钥（`wmb-slhdsa192s-2026-12-25`，48 字节裸公钥）并后台刷新缓存，当前尚未门控日常清单验签。

私钥只保存在发布机 `keys/`（`manifest_ed25519.pem`、`manifest_mldsa44.pem`、`archive_slhdsa192s.pem`，不入库、不上云、不随构建分发）；CI 发布前需把清单两把私钥分别写入 `release` 环境的 `MANIFEST_SIGNING_KEY` 与 `MANIFEST_MLDSA44_KEY` secret，锚点由本地离线工具签署，不依赖 CI 私钥。协议、轮换与锚点签名命令见 `scripts/README-signing.md` 与 `docs/post-quantum-signing.md`；SLH-DSA 评估见 `docs/slh-dsa-evaluation.md`。

## 设计约定

- 顶栏统一使用 `ui/components/WizardTopBar.kt`，状态栏留白由组件负责，页面不再叠加 `statusBarsPadding`
- 顶栏标题只放文字，不放图标前缀；左右图标按钮统一 48dp 触控区 + 24dp 图标，图标边缘与 20dp 内容边距对齐
- 图标一律使用 `WizardIcons` 自绘线性图标，不使用 emoji 或字符符号（如 `↑`/`↓`、`›`）充当图标；节点名里的国旗 emoji 只作解析匹配键，不在界面显示
- 页面说明统一走顶栏的 `help` 参数（`HelpContent` / `HelpIconButton`），页面正文不再堆长段解释
- 搜索挂在顶栏：页面持有 `rememberSearchState()`，交给自己与顶栏共用
- 登录态共四种：检查中、未登录、游客与已登录；游客模式只开放本地功能，账号与订阅相关入口会引导登录
- 日志统一经 `log/WizardLogger` 写入：发布版保留 INFO 及以上到内存与文件，logcat 只保留 WARN 及以上；日志行格式变化时同步更新 `LogEntryParser`
- 对话列表与节点缓存由 `SecretStore` 加密后落盘，不写普通 SharedPreferences；旧版本明文数据首次启动时自动迁移并清理。对话 JSON 编解码集中在 `ConversationCodec` 并配单元测试；置顶在前、其余按更新时间倒序
- 对话消息由同一个仓储加密落盘，编解码集中在 `ChatCodec`；内置演示对话的消息硬编码在 `DemoConversation`，不落盘也不可修改
- 应用自身被排除在隧道之外：门户、订阅、内核与应用更新、AI 对话等请求由应用直接发出，不经过隧道；本地 Linux 环境里由模型执行的命令同样不经过隧道，只有被代理的应用流量走隧道
- 聊天请求在 `net/AiChatClient` 里按协议解析 SSE 流（OpenAI Chat/Responses、Anthropic、Gemini），流式事件交给 `ui/vm/ChatViewModel` 组装时间线
- 回复渲染自写轻量 Markdown 解析（`core/model/MarkdownParser`）+ 原生 Compose 组件，公式用 jlatexmath-android 画成位图并缓存
- AI 供应商配置模型在 `core/model/AiProvider.kt`，默认请求地址与鉴权头由 `AiEndpoints` 统一推导（OpenAI 走 /chat/completions 或 /responses，Anthropic 走 /v1/messages 并要求 anthropic-version，Gemini 走 generateContent 或 /v1beta/interactions），界面只展示预览不再自己拼路径
- AI 供应商整份配置（含 API Key 与自定义请求头、模型列表与默认模型）由 `AiProviderRepository` 写入 `SecretStore` 加密存储，不进普通偏好文件，日志不打印密钥
- 模型列表由 `data/AiModelCatalog` 拉取：地址复用 `AiEndpoints.modelsEndpoint`，按协议带分页参数（Anthropic 的 limit/after_id、Gemini 的 pageSize/pageToken）并合并去重；Gemini 按 `supportedGenerationMethods` 过滤不能生成内容的模型；编辑页底部切换用与主界面同一颗 `GlassBottomBar` 胶囊
- 卡片不描边，靠 `cardFill(tokens)` 的轻微竖向渐变与背景区分层次，仅在选中态加描边
- 底部导航与子页操作条共用 `GlassCapsule`，材质参数集中在 `GlassBarTokens`；胶囊外缘的柔和垫层画在 `GlassCapsule` 里，每个底部胶囊自动带上，胶囊本体不改
- 代码注释描述功能与原因，版本与阶段信息只写在 `CHANGELOG.md` 与提交信息里

## 许可

本项目自有代码采用 MIT License，见 `LICENSE`。

由于应用分发包含以 GNU GPL v3.0 许可的 mihomo 组件，应用整体的分发适用 GNU GPL v3.0 或更高版本；第三方组件与字体授权见 `THIRD_PARTY_NOTICES.md` 与 `licenses/`（含 GPL-2.0、GPL-3.0 与 OFL-1.1 全文），字体资源包遵循各自授权，逐项记录在 `fonts/LICENSES.md`。安装包内 `assets/licenses/` 同步内置上述许可全文与声明。

mihomo 内核未随本仓库源码分发，对应的上游源码与构建方式见 `docs/kernel-build.md` 与 `THIRD_PARTY_NOTICES.md`。
