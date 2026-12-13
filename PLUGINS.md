# 插件：导入、更新与兼容范围

[English](#english)

在「设置 → 技能」里，点「导入 ZIP 或 SKILL.md」选择本地文件，或打开「插件市场」按名称、作者、标签搜索。市场默认使用 [cmbh0/dsha-market](https://github.com/cmbh0/dsha-market)，也可以更换 HTTPS 索引。断网时只显示同一地址最后缓存的列表，不缓存安装包。

**先预览，再决定是否安装。** 核对来源、版本、要求和说明。已有同名 id 时，点「对比」查看本机和包内版本。替换会覆盖该目录中的本地修改，并移除新版不再包含的旧文件；想保留原版，先在技能详情中导出 ZIP。应用不根据版本字符串判断新旧，也不自动更新。

新装和替换后的技能都处于关闭状态。确认可信后，再到「技能」打开开关。启用后，模型会看到摘要，也能通过 `read_skill` 读取说明和附件。关闭后不再提供摘要或读取入口，不会清除聊天记录中已有的内容。

## 支持哪些文件

| 文件形式 | 标识来源 |
| --- | --- |
| 单个 UTF-8 `SKILL.md` | 文件头里的 `name`，建议用 `weekly-report` 这样的短名称 |
| ZIP 根目录中直接放 `SKILL.md` | 同上 |
| `weekly-report/SKILL.md` | 目录名 `weekly-report`，可使用中文显示名 |
| `repo-main/skills/weekly-report/SKILL.md` | 忽略外层目录；多个同级技能可一起从本地导入 |
| `weekly-report-main/SKILL.md` | 若 `name: weekly-report`，识别源码包的 `-main` 或 `-master` 后缀 |

可导入符合上述结构的 ZIP，包括文件选择器能选到的 ZIP 格式 `.skill`。不支持任意 APK、原生插件、浏览器扩展、脚本运行时或其他宿主的安装钩子。MCP 服务器仍在「设置 → MCP」单独配置，市场不会替你执行命令或填写凭据。

- 按技能目录保留 `references/`、`assets/`、`scripts/`、模板等附件。只写普通文件，不设置可执行位、不运行脚本、不安装依赖。`read_skill` 只适合读取不超过 512 KiB 的文本；二进制附件随包保存、导出。
- 跳过 `__MACOSX`、`.DS_Store` 和隐藏路径（`.agents`、`.claude`、`.codex` 目录除外）。请勿把密钥或私人文件打进技能包。
- 单次最多 8 MiB 输入，ZIP 解压后共 16 MiB，最多 512 个条目，每份 `SKILL.md` 不超过 512 KiB。请使用普通、未加密的 ZIP 和相对路径。不要把一个技能放进另一个技能目录。
- `browser`、`timestamp`、`proactive` 是内置功能的保留标识，不能用外部包替换。导出包不含本机的启用状态。

## 示例：技能说明

兼容原有 DSHA 平铺字段和 [Agent Skills](https://agentskills.io/specification) 常见写法，**不是完整 YAML 解析器**。支持简单标量、常用引号、多行说明（合并为空格），以及 `metadata.author` / `metadata.version`。顶层 `author` / `version` 优先。`compatibility` 和 `allowed-tools` 只用于展示，不意味着设备已具备这些条件，也不会额外授权。

```markdown
---
name: weekly-report
description: >-
  依据当前对话整理本周已完成的工作，
  列出下周计划和待确认事项。
license: MIT
compatibility: 只需要当前对话。
metadata:
  author: Example
  version: "1.0.0"
---
# 周报

按“已完成 / 下一步 / 待确认”分组。缺少的信息留空，不要猜测。
```

## 示例：市场索引

```json
{
  "schema": 1,
  "name": "Example",
  "plugins": [
    {
      "id": "weekly-report",
      "name": "周报",
      "kind": "skill",
      "version": "1.0.0",
      "description": "根据对话整理周报",
      "author": "Example",
      "tags": ["写作"],
      "url": "https://example.org/packages/weekly-report.zip"
    }
  ]
}
```

索引最大 512 KiB。`id` 匹配 `[a-z0-9][a-z0-9_-]{0,63}`，`name` 非空。同一 id 只保留第一个有效条目。用 HTTPS 直链；每个市场包只能包含索引指定的一个技能。可选字段：

- `sha256`：整个 ZIP 的 64 位十六进制 SHA-256 值。格式错误或校验不符时拒绝安装。匹配仅说明下载文件和索引一致，**不能证明作者身份**。旧索引没有该字段时，预览会列出实际摘要供比对。
- `minVersionCode`：整数，要求的最低应用版本代码。低于要求时，界面会提示先更新应用。

## English

Open **Settings → Skills** to import a local ZIP or UTF-8 `SKILL.md`, or search the plugin market. Review the source, SHA-256, requirements and instructions before installing. **Compare** shows the installed version alongside the package. Replacing a skill overwrites local edits, so export the old ZIP first if needed. New and replaced skills stay off until you enable them. Turning a skill off removes it from the prompt and `read_skill`, not from previous conversations.

Local ZIPs may contain one or several distinct skill folders, including repository wrappers. Standalone files and root-level `SKILL.md` packages should declare a short `name` such as `weekly-report`. See the examples above for the supported [Agent Skills](https://agentskills.io/specification) subset. The parser supports plain and simply quoted fields, folded descriptions and nested `metadata.author` / `metadata.version`, not arbitrary YAML. Attachments are stored as regular files. Installation never runs scripts, installs dependencies or grants the tools declared by a skill. Configure MCP separately.

Use unencrypted ZIPs up to 8 MiB compressed, 16 MiB expanded, 512 entries and 512 KiB per manifest. Avoid hidden files, nested skill roots and duplicate IDs. Built-in IDs `browser`, `timestamp` and `proactive` are reserved.

A schema-1 HTTPS index may be up to 512 KiB. Each marketplace ZIP must contain exactly the listed ID. An optional integer `minVersionCode` sets the minimum app build. An optional 64-hex-character `sha256` pins the ZIP bytes; it checks consistency with the index, not publisher identity. Offline catalog fallback is specific to the index URL.
