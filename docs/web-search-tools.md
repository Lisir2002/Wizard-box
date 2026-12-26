# 搜索与网页工具前沿设计调研与本批落地

本批在不引入付费 API Key、不改变容器内公开网页检索通道的前提下，参考 2025–2026 年主流搜索工具与搜索 Agent 的公开设计，对 `web_search`、`web_fetch` 及配套的查询规划、过滤、排序、摘录与提示词链路做一次整体增强。原则是：搜索负责给出候选与证据，阅读负责细读；本地能确定完成的过滤与预算不依赖远端，远端通道受限时如实说明。

## 1. 调研结论

| 方向 | 前沿做法 | 代表来源 |
| --- | --- | --- |
| 查询规划 | 把自然语言目标 `objective` 与 1–5 条短关键词查询分开；支持并行子查询、多角度改写与结果驱动的补搜 | Parallel Search 要求 objective + search_queries；Perplexity 单次支持最多 5 个 query；ManuSearch 等搜索 Agent 工作强调分解、改写与验证 |
| 搜索与阅读拆分但可联动 | 搜索返回候选；抓取工具负责正文。Firecrawl `/search`、Jina `s.jina.ai`、Exa `contents` 也可一次带回摘录/高亮 | OpenAI / Anthropic 的独立 search 与 fetch 工具；Firecrawl、Exa、Jina Reader |
| 上下文预算 | 用总 token / 单页 token / 片段数 / 高亮字符数控制进入模型的内容；低/中/高或 fast/basic/advanced 档位切换召回深度 | OpenAI `search_context_size`；Brave LLM Context；Tavily `search_depth` + `chunks_per_source`；Parallel `max_chars_total`；Exa `highlights.maxCharacters` |
| 时效与来源约束 | 支持发布时间范围、新鲜度、语言/地区与 allow/block 域名列表；部分支持域名路径前缀 | Perplexity recency + date filter；Exa `startPublishedDate/endPublishedDate`；Parallel `source_policy`；OpenAI / Anthropic domain filtering |
| 引用可追溯 | 返回结构化 `url + title + cited_text` 或高亮片段，让回答可以回指到具体证据 | Anthropic web search citations；Brave / Firecrawl highlights；Parallel excerpts |
| 动态过滤 | 在结果进入上下文前，由模型写代码做过滤、字段抽取与聚合 | Anthropic 2026 web search / web fetch dynamic filtering；与本项目 Code Mode + `extract_data` 方向一致 |
| 阅读器质量 | 从正则清理走向主内容识别、可读性评分与 Markdown 化：保留标题、代码、表格、引用，去掉导航/侧栏/广告 | Jina Reader（readability → turndown → ReaderLM 演进）；Firecrawl markdown |
| 抓取安全 | 限制可抓取 URL 来源、拒绝含凭据 URL、防 SSRF、限制响应大小与重定向 | Anthropic web_fetch 的 URL provenance 与凭据拒绝；本项目已有公网地址校验、DNS pin 与逐跳重定向检查 |

## 2. 本批实现

### 2.1 查询规划与参数（`AgentTool.kt` / `WebSearchOptimizer.kt` / `WebSearchHost.kt`）

- 保留 `query` 为必填核心问题；新增 `objective`（≤500 字）用于重排和相关摘录聚焦。
- 新增 `queries`（1–4 条、每条≤200 字）：模型可显式给出互补短查询；未给出时按问题自动拆分，长中文问句额外生成去掉口语疑问词的短查询。
- 新增 `depth=fast|balanced|deep`：`fast` 只用原查询；`balanced` 最多 3 路；`deep` 最多 4 路、扩大候选池，并在 `fetch_top=0` 时默认抓取前 2 条正文摘录。
- 新增 `published_after` / `published_before`（`YYYY-MM-DD`，含当天）；`time_range` 扩展支持 `hour`，兼容原 `any/day/week/month/year`。
- 新增 `allowed_sites` / `exclude_sites`（各最多 10 个），支持 `example.com` 与 `example.com/docs` 路径前缀，子域名自动匹配；保留单域名 `site` 兼容参数。
- 新增 `max_chars`（2000–12000，默认 8000）作为搜索结果上下文预算。
- 缓存键覆盖所有新增参数，避免不同过滤条件/预算串用；`deep` 或需要正文摘录的请求不写缓存；短时效查询降低 TTL。

### 2.2 过滤与排序（`WebSearchOptimizer.kt`）

- 本地硬过滤：已知发布时间落在 `time_range` 或自定义日期范围之外的命中会被剔除；无法识别日期的结果保留但不享受新鲜度加分，避免 RSS 缺日期时误杀。
- 发布时间统一解析并规范化输出为 `YYYY-MM-DD`，便于模型快速判断时效。
- 站点允许/排除在排序前过滤，并给 Bing 查询追加 `site:` / `(site:a OR site:b)` / `-site:` 提示；带路径过滤只做本地过滤，避免搜索引擎语法差异。
- 排序在既有 RRF + 词面分基础上，叠加 `objective` 相关性、时效加权与轻量来源质量先验（HTTPS、文档/官方/GitHub/Wikipedia/arXiv/.gov/.edu 等），仍保留域名多样性上限与溢出回填。2026-12-26 跟进调整：相关性权重高于 RRF/时效/来源加成，并支持判断并行改写查询的词面覆盖率，只擦到单个常见词的结果在存在更相关候选时会被剔除。
- 追踪参数清理新增 `ref` / `ref_src` / `trk` / `spm` 等，规范化 URL 去重行为保持兼容。

### 2.3 证据输出与预算（`WebSearchFormatter.kt`）

- 输出结构升级为带编号证据块：标题、URL、来源/域名/规范化时间、摘要、正文摘录。
- 按条目分配 `max_chars` 预算：优先完整展示靠前结果；预算不足时整条省略并说明省略数量与调整建议，不再从中间截断 URL 或摘录。
- 检索头部展示参与并行的查询、过滤条件与深度，让模型知道结果边界。

### 2.4 网页读取（`WebPageExtractor.kt` / `AgentToolHost.kt`）

- `readableText()` 优先选择足够长的 `<article>` / `<main>` 主内容，再清理脚本、样式、导航、页眉页脚、表单、隐藏元素与 ARIA 地标，减少侧栏干扰。
- 输出近似 Markdown：保留标题层级、列表、引用、代码块（围栏，保留缩进）与表格（管道表），便于模型直接阅读与引用。
- `extract()` 把章节标题作为段落上下文并参与打分；按词命中、覆盖率、精确短语、章节匹配与位置综合排序，选中的段落按原文顺序拼接，并标注 `【所属章节】`。
- `web_fetch` 传 `query` 时按 `max_chars` 动态增加摘录段数（3–8 段），页面头部新增最多 8 个章节的导航；`offset` 分页逻辑保持不变。
- 非 HTML 资源仍走既有 `download_file` → `attachment_extract` 链路，不在 fetch 内重写文档解析；安全校验（公网地址、DNS pin、逐跳重定向、响应大小）原样保留。

### 2.5 提示词与工具索引（`AgentPromptContributors.kt` / `CodeModeRegistry.kt`）

- 提示词明确：先写清 `query` 与 `objective`，对比/多角度问题用 `queries`，时效与来源限定使用对应参数；搜索结果只是线索，细节用 `web_fetch` 核对，引用前核对原文与规范化日期。
- Code Mode 索引补充 `queries` / `objective` / `depth` / `exclude_sites` / `published_after` / 时效 / 过滤 / 深度等检索词，帮助模型先找到正确工具与参数。

## 3. 明确边界

- 当前仍是无密钥通道：`time_range` 只做本地发布时间过滤与排序加权，不再向必应追加「最近一年」等自然语言提示（实测会显著污染中文多词查询）；部分结果没有发布时间时会保留但降权。
- `fetch_top` / `deep` 的摘录由本地规则从正文选取，不等于语义向量重排；复杂页面仍可用 `download_file` / `extract_data` 做动态过滤。
- 本批没有引入 Jina Reader 等第三方代理抓取，避免把待抓 URL 与页面内容交给额外服务；后续若要接入，应作为明确的可选通道并做隐私说明。
- 无 API Key 的通道依旧受站点改版、风控与地域影响；失败继续按既有 `SearchFailureCode` 归因，不编造结果。

## 4. 后续可演进方向

1. 在保持无密钥默认通道的前提下，预留可选的搜索引擎原生过滤适配层（时效/语言/地区/数量参数），并与本地过滤共用同一 `WebSearchRankOptions`。
2. 为长文档增加段落级 BM25 / 向量混合重排与去重，把 `maxChars` 预算分配到真正互补的证据句。
3. 对齐 Anthropic 的 URL 来源白名单与凭据 URL 拒绝策略：区分用户消息 URL、搜索结果 URL 与页面内跳转 URL，降低间接提示注入风险。
4. 用 Code Mode 实现搜索后的脚本化动态过滤：大结果先落盘，再用 `extract_data` 提取字段与聚合，只在上下文保留精简结论。

## 5. 验证

- `WebSearchOptimizerTest`：显式查询与深度规划、域名/路径过滤、RSS/ISO 日期解析与范围过滤、目标相关性重排。
- `WebSearchFormatterTest`：编号证据格式、预算整条省略与标题保留。
- `WebFetchToolsTest`：主内容选择排除侧栏、代码/表格/引用保留、章节上下文摘录。
- 全量单元测试与 Release 构建结果见提交记录与 CHANGELOG。

## 6. 2026-12-26 反馈修复与必应通道加固

- **详情定位改为操作块 + 操作 ID**：Code Mode 内部工具 ID 改为「外层调用 ID + 序号」；`resolveDetailOp` 优先在用户点击的操作块内查找，旧记录里重名的 `inner-*` 也不会再串页。
- **界面保留完整搜索输出**：`web_search` / `web_fetch` 的 `ChatOp.output` 保留上限提升到 16,000 字，`CodeStageLedger` 同步放宽；详情页可解析全部 `[n]` 结果卡片。
- **必应中文查询修复**：请求附带 `Cookie: SRCHHPGUSR=SRCHLANG=zh-Hans`；HTML 解析兼容移动 Safari 的 `<a><h2>…</h2></a>` 结构；先取 RSS，相关性不足时再取 HTML 并选择词面覆盖率更高的一份。
- **短语化查询改写**：`bingFriendlyQuery` 去除时间/范围/评价前缀与尾部榜单噪声，把核心名词短语加引号并补「推荐」意图词；改写查询与原查询并行，最多 8 路，`rank()` 用全部查询计算相关性和覆盖率。
- **相关性优先于时效**：权重调整为 RRF×5.0 + 相关性×1.6 + 目标×0.25 + 时效×0.25（原始上限 0.45）+ 来源×0.35；`minTermCoverage=0.12` 过滤只命中「最近」等首词的央视网噪声，若没有任何结果达标则回退原排序。
- **验证**：新增查询改写、长句噪声过滤、移动页解析、操作块定位与内部工具 ID 唯一性单测；全量单测 769 项通过。
