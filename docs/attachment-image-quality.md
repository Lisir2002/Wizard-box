# 附件与图像质量：切片与分级加载策略

更新日期：2026-12-25

本批针对长截图压缩后文字低于可读阈值、附件丢失、退化为引用后 `attachment_list` 查不到三类现象落地。调研结论与来源如下，实现以本文档为准；模型不支持多模态看图时直接返回失败说明，不用占位文本或规则猜测伪造图像识别结果。

## 一、长图切片（tiling）

### 1.1 外部实践

- 长截图先按宽度归一化（≤1200px），再按块高切分并保留纵向重叠；重叠区作为重复证据，按准备画布坐标去重。每个切片同时记录准备空间与原图空间矩形，便于把测量结果映射回原图。来源：Secret MCP 截图证据规范（arXiv:2608.24944），https://arxiv.org/html/2608.24944v1
- 截图工具按视觉模型可读高度切分，默认 50px 重叠，单图最多 8 片，避免边界切断对象。来源：viewcap（npm），https://www.npmjs.com/package/@icjia/viewcap
- 高分辨率通用做法是“全局低分辨率概览 + 局部高分辨率切片”：概览层建立整体结构，切片层读细节；纯非重叠切片会切断跨边界对象与上下文。来源：LLaVA-HR/InternVL 综述，https://mbrenndoerfer.com/writing/vision-encoders-vlms-siglip-resolution-architecture

### 1.2 本批策略

- **原图坐标系（唯一契约）**：所有工具、记录、图注与回执统一使用 EXIF 方向校正后的源图像素坐标。`attachment_inspect` 给出原图尺寸、长宽比与推荐切分参数；`image_slice` 的 `region`、切片记录与 `MediaMapping` 均按源图坐标解释，换回输出坐标的公式 `source_x = x / scale + sourceX, source_y = y / scale + sourceY` 会随切片回执与多模态图注一并给出。
- **长图初始上下文改为可读首屏预览**：长宽比 ≥5 的长截图不再把整图压成 26×768 细条；概览层改为 `MediaTier.COVER` 的顶部可读首屏（1080×32360 场景输出 1080×1536，`mapping.partial=true`），图注明确标注“部分预览，不是完整原图”并指引 `image_slice` 分页续取或先 `attachment_inspect`。普通图片仍输出 768 长边概览。
- **长图按源图宽度规划分页**：目标长边 1536 统一两轴缩放；`block_height` 留空时自动取 `SlicePlan.recommendedBlockHeight`（默认 1536），支持 `block_height`、`overlap`、`cursor`、`limit` 分页，回执给出 `total_blocks`、`next_cursor` 与剩余块数，单图上限 128 块；切片 id 带 `planTag`（切分参数 SHA-256 前 6 位），不同参数不会互相覆盖，同参数命中缓存复用。
- **切片台账与上下文清单**：`image_slice` 每次返回附切片台账（按 `planTag` 汇总的累计已返回块区间、尚未返回块区间）与“本次请求实际附带图像”的块区间；`attachment_inspect` 展示各切分计划的已返回/未返回台账。取消单轮图片张数限制，所有能编码的历史与工具结果图像都随请求发送；若上下文压缩或外部截断导致旧图像滑出，工具仍区分“工具已返回记录”与“当前请求可见/已读”，请求构建时生成切片上下文清单（当前可见、已滑出、尚未返回），按缺口用 `cursor=起始块序号-1` 重取。所有块数、区间与尺寸均按当前原图与切分参数动态计算，不写死分辨率。默认不承诺按文字行边界精确切分，边界可能落在行附近。
- **严格 ROI 校验与可读性自检**：`region {x, y, w, h}` 负坐标、零宽高或越界直接报错并返回原图尺寸与合法范围，不再静默裁剪到边界（`clampRegion` 仅保留兼容单测）；源图按区域解码，仅 ≤12,000,000 像素的小图允许整图解码回退，长图必须 `BitmapRegionDecoder` 解码。编码后按 `ImageEncodingPolicy.readabilityCheck` 校验：输出宽高比偏差 >0.03、宽度 <400，或源宽 ≥400 时 scale <0.5 直接失败并说明原因，源宽 <400 仅提示，避免“成功返回一张读不了的图”。
- 限制：单图最大切片数（128）、单切片尺寸、切片总字节数；超限拒绝并说明。
- 切片产物留在应用私有附件缓存目录，不写公共 Download；记录保留原图、源附件 id、源图坐标与区域宽高、原图尺寸、MIME、切片序号与重叠信息，并新增 `outputWidth/outputHeight/scale/planTag/totalBlocks`（旧记录缺省字段时退回源区域尺寸）。
- 切片图像必须真正进入多模态上下文，不只返回路径文本：`image_slice` 以切片层（长边 1536）编码，把切片放进 `ToolOutcome.media`，经 Code Mode 沙箱汇总到 `AiToolResult.media`，再由四种协议构建器附到下一次请求（不限制单轮图片张数，默认返回全部剩余切片/帧，也可用 `limit` 分段）。
- **视频元数据、抽帧与软字幕**：纯 JDK `VideoProbe` 解析 MP4/MOV 与 MKV/WebM 元数据与文本软字幕，失败时用 Android 媒体探测兜底并标注来源；`video_frames` 按固定间隔均匀抽帧为 JPEG 并复用工具图片多模态通道，返回帧台账（单位为帧数）与内容通道/内容可读性；`attachment_inspect`/`attachment_extract` 输出真实元数据与 `subtitle_text` 产物；未解析、无字幕、图形字幕与音频转写（ASR）未就绪均明确说明，不编造字段或转写。

## 二、分级加载：概览 → 按需原图/切片

### 2.1 外部经验

- 单图视觉 token 预算通常 1500–2000；文档 Q&A 按页/切片串行传入，不塞一张巨型图；4K 截图先降到 2K 以内，关键内容再局部放大。来源：VLM 分辨率与 token 策略综述，https://linhtruong.com/research/Vision-Language_Model(VLM).html
- 两阶段配方：低分辨率概览用于规划与定位，高分辨率裁剪用于读按钮/数字/文字；概览层丢失的细节由切片或原图按需补回。来源：同上，https://linhtruong.com/research/Vision-Language_Model(VLM).html

### 2.2 本批策略

- 预算分四层：长图首屏预览（`COVER`，部分预览）、概览图（低分辨率缩略图 + 元信息与文本摘要）、原图、切片；初始上下文优先概览/首屏层，细读时由模型或用户请求原图、ROI、分页切片。
- 不把 3.5–4.3MB 原图默认全量注入；历史长图不因概览策略变成完全不可读，降级备注必须说明还能用 `image_slice`、`attachment_extract`、`attachment_read` 取局部。
- 数据模型预留跨会话附件库/RAG 扩展位，本批不做跨会话检索；历史 default 目录附件不自动迁移，列表标注“历史引用/记录缺失”，提示重新选择。
