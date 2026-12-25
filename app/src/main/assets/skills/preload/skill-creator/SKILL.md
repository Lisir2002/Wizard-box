---
name: skill-creator
description: 把可重复的工作流程整理成 Wizard MagicBox 容器技能包，并完成校验、安装、导出和更新。用户要求“做个技能”“把刚才流程沉淀下来”“创建/修改/打包 skill”，或需要把一个成熟做法变成可复用技能时使用。
metadata:
  version: 1.0.0
  tags: wizard, skill, authoring
---

# 创建与维护技能

技能是容器里的 `SKILL.md` 文件包，不是 Kotlin 代码，也不会进入 APK。创建或修改技能时，内容全部写入容器目录。

## 作用域与目录

- 默认全局：`/var/lib/wizard/skills/<name>/`，所有工作区可见。
- 仅当前工作区：`/root/.wizard/skills/<name>/`，只对当前工作区生效。
- 新建暂存：`/root/.wizard/skills/.staging/<name>/`。模型通过文件工具只能在 `/root` 下写文件，所以先在这里写好，再用 `wmb-skill install` 安装；默认全局安装。
- 不要直接编辑已安装技能；需要更新时在暂存目录修改，校验后带 `--force` 重新安装。
- 同级同名时工作区技能覆盖全局技能；不要创建无必要的同名覆盖。

## 工作流程

1. 先确认这个流程确实会重复使用，写清楚目标、触发条件、输入、步骤、验证方法和边界。
2. 选择一个简短、稳定的小写名称，只能包含小写字母、数字和连字符，例如 `pdf-report`；长度不超过 64，不能首尾或连续连字符。
3. 在 `/root/.wizard/skills/.staging/<name>/` 创建 `SKILL.md`，按需增加 `scripts/`、`references/`、`assets/`。
4. 运行 `wmb-skill validate /root/.wizard/skills/.staging/<name>` 检查格式。
5. 默认安装到全局：
   `wmb-skill install /root/.wizard/skills/.staging/<name>`
   只在用户明确说“仅这个工作区/项目使用”时加 `--scope workspace`。
6. 安装后运行 `wmb-skill list` 确认已生效；如需备份或分享，运行 `wmb-skill pack <name> [输出.skill]`。

## SKILL.md 规范

文件必须从 YAML frontmatter 开始并以单独一行 `---` 结束，正文不能为空：

```markdown
---
name: skill-name
description: 做什么 + 什么时候用；写清能帮助模型判断是否加载本技能的场景。
metadata:
  version: 1.0.0
---

# 标题

## 使用时机
说明用户提出什么需求时执行本技能。

## 步骤
1. 先做什么。
2. 再做什么。
3. 如何验证完成。

## 边界
哪些事不要做，失败时如何回报。
```

必填字段：

- `name`：与目录名一致，小写字母、数字、连字符，1–64 字符，不能首尾或连续连字符。
- `description`：非空，说明“做什么 + 什么时候用”；避免只写“一个有用的技能”。
- `metadata.version`：可选，默认不写时索引显示 `-`；建议写语义化版本。

可选顶层字段沿用标准：`license`、`allowed-tools`、`compatibility`、`metadata`。应用私有信息放 `metadata`，不要新增私有顶层字段。

## 内容组织

- `SKILL.md` 只放核心工作流和判断规则，保持精炼但完整；模型每次命中会完整读取它。
- `references/` 放需要时才读的长文档，例如接口说明、字段表、领域规则；在 `SKILL.md` 中用相对路径指向它。
- `scripts/` 放可重复执行的校验、转换、打包脚本；默认用 POSIX sh + busybox，说明参数、输出和失败条件。
- `assets/` 放模板、样例或固定资源；不要把密钥、令牌、私钥、账号凭据放进技能包。
- 不写死本机绝对路径（技能目录本身除外）和一次性的临时路径；脚本用参数或环境变量接收输入。
- 不把技能内容合并进 Kotlin、APK 或 AGENTS.md；技能包保持独立文件。

## 安装与安全限制

- `wmb-skill install` 会拒绝缺少 frontmatter、非法名称、空正文、符号链接、特殊文件、绝对路径或 `..` 路径的包。
- 安装只做校验和原子复制，不执行技能里的脚本。
- 覆盖同作用域已有技能需要 `--force`；工作区技能遮蔽同名全局技能也需要 `--force`。
- 支持目录、`.zip` 和 `.skill`（tar.gz）包；压缩包的 `SKILL.md` 可在根目录，也可在唯一的顶层目录中。
- 删除技能：`wmb-skill remove <name>` 删除当前生效的那个；要删指定层时加 `--scope global` 或 `--scope workspace`。
- 不要在安装阶段执行不可信脚本；使用技能脚本前先阅读内容并遵守现有命令审批规则。

## 验证清单

- `wmb-skill validate <暂存目录>` 返回 `OK`，名称与目录名一致。
- 描述能明确回答“做什么”和“什么时候用”。
- 步骤包含输入、执行顺序、验证与失败处理。
- 相对引用的文件都存在，脚本有明确输入输出且不依赖未声明工具。
- 安装后 `wmb-skill list` 能看到，路径和作用域正确。