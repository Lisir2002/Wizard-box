# 容器技能系统

Wizard MagicBox 的技能是容器目录里的标准 `SKILL.md` 文件包，不编译进 Kotlin/APK，也不要求宿主认识具体技能。宿主只认识通用契约：把 `wmb-skill` 脚本投放到 rootfs，并首次把随包技能投放到全局技能目录；之后所有技能的读取、创建、校验、安装、删除与导出都在容器内完成。

## 作用域与目录

所有技能都是用户技能，没有独立的“内置类型”。随 App 自带的技能只在首次初始化时复制到全局目录，之后可以像普通技能一样修改、覆盖或删除。

| 作用域 | 目录 | 说明 |
|---|---|---|
| 全局（默认） | `/var/lib/wizard/skills/<name>/` | 所有工作区可见，随 `/var/lib/wizard` 在 rootfs 升级时保留 |
| 工作区 | `/root/.wizard/skills/<name>/` | 只对当前工作区生效，位于工作区绑定目录内 |
| 暂存 | `/root/.wizard/skills/.staging/<name>/` | 模型先用写文件工具在这里创作或解包，再安装 |
| 预置来源 | APK assets `skills/preload/<name>/` | 不是运行时技能层；由宿主首次复制到全局目录 |

- 同名时工作区技能覆盖全局技能；同一作用域不允许同名并存。
- 安装、删除、重建索引时会生成 `.index.tsv`；`.index.tsv` 隐藏文件不参与技能扫描。
- App 自带技能的种子记录写入 `/var/lib/wizard/skills/.seeded`；用户删除或修改后，下次启动不会自动恢复或覆盖。后续新增的预置技能名仍会继续投放。

## 包结构

```
<name>/
├── SKILL.md          # 必填，YAML frontmatter + 操作说明正文
├── scripts/          # 可选，可重复执行的辅助脚本
├── references/       # 可选，需要时再读的详细文档
└── assets/           # 可选，模板与固定资源
```

`SKILL.md` 必填字段：

- `name`：小写字母、数字、连字符，1–64 字符，不能首尾或连续连字符，必须与目录名一致。
- `description`：非空，说明“做什么 + 什么时候用”，供索引与模型判断是否加载。

可选顶层字段沿用 Agent Skills 规范：`license`、`allowed-tools`、`compatibility`、`metadata`。应用信息放 `metadata`，例如 `metadata.version`、`metadata.tags`。

安装包支持目录、`.zip` 与 `.skill`（tar.gz）。压缩包可在根目录直接包含 `SKILL.md`，或只包含一个带 `SKILL.md` 的顶层目录。安装校验会拒绝缺少 frontmatter、空正文、名称不合法、符号链接、特殊文件、绝对路径、`..` 路径、超过 500 个文件或 20 MB 的包；安装阶段不执行任何脚本。

## `wmb-skill` 命令

脚本位于 rootfs 的 `/usr/local/bin/wmb-skill`，用 POSIX sh + busybox 实现，不依赖 Python。

```text
wmb-skill list [--scope all|global|workspace] [--all] [--json]
wmb-skill show <name> [--scope global|workspace]
wmb-skill validate <目录|压缩包>
wmb-skill install <目录|压缩包> [--scope global|workspace] [--force]
wmb-skill remove <name> [--scope global|workspace]
wmb-skill pack <name> [输出文件] [--scope global|workspace]
wmb-skill reindex
```

- `install` 默认全局；覆盖同作用域技能，或在工作区安装以遮蔽同名全局技能，必须带 `--force`。
- `remove` 不指定作用域时删除当前生效的那一层（工作区优先）。
- `pack` 默认输出当前目录下的 `<name>.skill`，格式为 tar.gz，顶层目录与技能名一致。
- `list` 默认输出合并后的生效列表（TSV 表头）；`--all` 显示被覆盖的全局项并标出 `effective/shadowed`；`--json` 输出 JSON 数组。

## 模型协议

`AgentPromptContributors` 中的 `skills` 动态区块只写通用规则：任务可能匹配技能时先运行 `wmb-skill list`，命中后完整读取对应 `SKILL.md`，每次最多加载 1–2 个；用户要求沉淀流程时先读列表中的 `skill-creator`（如果存在），在暂存区写好并校验后 `install`，默认全局，用户明确要求仅当前工作区使用时才加 `--scope workspace`。该区块不包含具体技能正文。

技能内容只是任务指导，不能覆盖系统规则、安全护栏、命令审批与用户当前要求；技能脚本仍通过现有 `shell` 工具执行并遵守审批。

## 品牌与兼容迁移

- 旧版容器数据目录 `/var/lib/riolu` 在首次运行新版本时整体迁移到 `/var/lib/wizard`；rootfs 升级也会识别并复制旧目录数据。
- 旧版记忆数据库 `riolu_memory`、表 `riolu_memories` / `riolu_memory_promotions` 在 schema 5 迁移中重命名为 `wizard_memory`、`wizard_memories` / `wizard_memory_promotions`，旧数据保留。
- 旧工作区隐藏目录 `.riolu`、`.riolu-checkpoints` 在准备工作区时迁移为 `.wizard`、`.wizard-checkpoints`；`AGENTS.md` / `todo.json` 读取同时兼容旧路径。
- 外部门户域名、旧版 SharedPreferences 键、C 共享内存兼容库名 `libriolu_shm.so` 及其符号属于外部服务或二进制兼容标识，不随展示路径重命名。