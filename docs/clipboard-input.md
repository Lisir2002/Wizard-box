# 剪贴板写入与粘贴输入

为解决长文本、多行、中文/emoji、输入法切换和输入失败问题，设备控制新增专用剪贴板工具与粘贴链路，作为 `device(action="input_text")`（直接输入 / 内置输入法）的补充通道，不删除原有输入方式。

## 1. `clipboard` 工具

- `action="copy"`：把 `text` 原样写入系统剪贴板，支持长文本、多行、中文、emoji、符号；只返回成功/失败、字符数与行数等元信息，不返回或记录正文。
- `action="clear"`：清空系统剪贴板。
- 正文不写入日志、聊天记录、长期记忆、错误信息；错误只给原因类别与长度。
- 功能可用性优先：工具层不按密码框、验证码框、搜索框等字段类型预拦截，也不做敏感词/字段黑名单，也不改写文本；是否输入敏感内容由模型按 `docs/agent-behavior.md` 判断。
- Android 13+ 尽量为剪贴板增加 `ClipDescription.EXTRA_IS_SENSITIVE` 以减少系统预览，但系统/厂商限制不会直接禁用功能；写入失败时尝试降级路径并返回真实原因。
- 不清空/恢复用户原有剪贴板快照；不强制每次粘贴后立刻清空，允许对多个输入框连续粘贴；本轮对话结束（正常完成、停止、失败、取消、离开页面）由 `ChatViewModel.cleanupTurnScreen` 统一清空剪贴板，也可手动 `clipboard(action="clear")`。

## 2. `device(action="paste")`

- 把当前系统剪贴板内容粘贴到当前焦点输入框；可选 `node` / `text` / `desc` / `x,y` 先定位并点击输入框；支持 `replace=true`（先全选/清空再粘贴，页面不支持时尝试长按/按键选中）、`editor_action=go|search|send|next|done|previous`（复用 `input_text` 的提交语义）与 `verify`（默认 `true`）。
- 多级粘贴策略（按可用性依次尝试）：
  1. 可访问节点 Android Accessibility `ACTION_PASTE`（微信复用内置无障碍桥；`replace` 先尝试 `ACTION_SET_SELECTION` 全选）。
  2. ADB `KEYCODE_PASTE`（`input keyevent 279`；`replace` 先尝试 `keycombination Ctrl+A` + 删除）。
  3. 长按输入框后在 UI 树中精确查找并点击「粘贴 / Paste / 粘贴为纯文本 / Paste as plain text」节点（不盲点随机菜单；`replace` 先尝试精确点击「全选 / Select all」）。
  4. 仍失败返回明确 `reason=paste_unavailable`，提示可回退 `input_text` 或重新检查输入框/剪贴板。
- 粘贴后尽量通过 UI 树/无障碍节点回读输入框长度与哈希验证；密码/敏感节点不读取正文；无法回读时如实返回“已执行粘贴动作、无法回读确认”，不虚报成功；回读不一致返回 `paste_verify_failed`。
- 需要 `device` 的「可操作」屏幕授权；授权流程与屏幕三档范围、轮末清理保持与现有设备控制一致。

## 3. 提示词与工具描述

- `AgentTool.kt` 的 `clipboard` / `device` 描述、`CodeModeRegistry.kt` 元信息以及 `AgentPromptContributors.kt` 的 `device` 提示词同步说明：长文本/中文/输入法异常优先 `clipboard(copy)` + `device(paste)`，失败回退 `input_text`；粘贴后验证；剪贴板正文不写日志/记忆、轮末自动清空；工具层不做字段预拦截。
- 静态提示词沿用 `AgentPromptBuilder` 当前预算（静态 15000 / 动态 5000），新增说明保持精炼，不造成原有区块截断。
