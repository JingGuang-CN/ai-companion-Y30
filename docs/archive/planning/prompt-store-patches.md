# Y30 提示词系统补齐清单

> Historical archive / 历史归档：保留原始结论及验证记录；当前开发入口见 [Documentation](../../README.md)。
>
> 目标：对齐 Y20 `core.prompts` 的完整能力，为 `prompt-consolidator` Lua 插件提供支撑。

---

## 现状分析

### Y30 当前状态

- `PromptStore`（`plugin_runtime.rs`）：仅内存态 `Vec<PromptEntry>`，无持久化、无回收站、无出厂备份
- RPC 端点：仅有 `core.runtime.prompts`（只读，返回启用中的提示词列表）
- `assemble_system_prompt`（`session.rs`）：从 `config` 读取 `role` 和 `system_prompt` 字符串，**未接入 PromptStore**

### Y20 已有能力（参考）

- `PromptStore`：用户条目持久化（`prompts.json`）+ 插件条目内存态
- 回收站（`prompt_backups.json`，最多 10 条）
- 出厂备份（`factory_entries`，不可变，来自 manifest）
- 稳定性校验（`validate`，基于插件解析规则）
- RPC 端点：`core.prompts.list_all` / `add` / `update` / `remove` / `toggle` / `validate` / `restore_backup` / `delete_backup` / `reset_plugin_prompt` / `parse_rules` / `list_backups`
- `build_system_prompt(role_id)` 替代硬编码的 `assemble_system_prompt`

---

## 补齐清单

### P0 — 核心能力（必须补齐）

| #   | 模块                | 改动内容                                                            | 说明                                               |
| --- | ------------------- | ------------------------------------------------------------------- | -------------------------------------------------- |
| 1   | `plugin_runtime.rs` | `PromptEntry` 新增 `created_at: String` 字段                        | 用于回收站时间戳显示，对齐 Y20                     |
| 2   | `plugin_runtime.rs` | `PromptStore` 新增 `entries: Vec<PromptEntry>`（用户自有）          | 与现有 `prompts`（插件贡献）分离                   |
| 3   | `plugin_runtime.rs` | `PromptStore` 新增 `backups: Vec<PromptBackup>`                     | 回收站，持久化到 `{data_dir}/prompts_backups.json` |
| 4   | `plugin_runtime.rs` | `PromptStore` 新增 `factory_entries: Vec<PromptEntry>`              | 出厂备份，启动时从 manifest 重建                   |
| 5   | `plugin_runtime.rs` | `PromptStore` 新增持久化方法 `load(path)` / `save()`                | 读写 `prompts.json`（用户条目 + 回收站）           |
| 6   | `plugin_runtime.rs` | `PromptStore::set_plugin_prompts` 同步建立 `factory_entries`        | 插件提示词注册时同步保存原始版本                   |
| 7   | `plugin_runtime.rs` | `PromptStore` 新增 `add` / `update` / `remove` / `toggle` 方法      | 用户提示词 CRUD                                    |
| 8   | `plugin_runtime.rs` | `PromptStore` 新增 `restore_backup` / `delete_backup` 方法          | 回收站操作                                         |
| 9   | `plugin_runtime.rs` | `PromptStore` 新增 `reset_plugin_prompt` 方法                       | 恢复插件提示词出厂版本                             |
| 10  | `plugin_runtime.rs` | `PromptStore` 新增 `validate` 方法                                  | 基于 parse_rules 的稳定性校验                      |
| 11  | `plugin_runtime.rs` | `PromptStore` 新增 `list_all` / `parse_rules` / `list_backups` 方法 | 对齐 Y20 接口                                      |
| 12  | `session.rs`        | 新增 `core.prompts.list_all` RPC 端点                               | 返回全部提示词（用户在前，插件在后）               |
| 13  | `session.rs`        | 新增 `core.prompts.add` RPC 端点                                    | 新增用户提示词                                     |
| 14  | `session.rs`        | 新增 `core.prompts.update` RPC 端点                                 | 更新用户提示词（覆盖前入回收站）                   |
| 15  | `session.rs`        | 新增 `core.prompts.remove` RPC 端点                                 | 删除用户提示词（入回收站）                         |
| 16  | `session.rs`        | 新增 `core.prompts.toggle` RPC 端点                                 | 启用/停用                                          |
| 17  | `session.rs`        | 新增 `core.prompts.validate` RPC 端点                               | 稳定性校验                                         |
| 18  | `session.rs`        | 新增 `core.prompts.restore_backup` RPC 端点                         | 从回收站恢复                                       |
| 19  | `session.rs`        | 新增 `core.prompts.delete_backup` RPC 端点                          | 彻底丢弃备份                                       |
| 20  | `session.rs`        | 新增 `core.prompts.reset_plugin_prompt` RPC 端点                    | 恢复插件提示词出厂                                 |
| 21  | `session.rs`        | 新增 `core.prompts.parse_rules` RPC 端点                            | 返回已注册解析词                                   |
| 22  | `session.rs`        | 新增 `core.prompts.list_backups` RPC 端点                           | 返回回收站列表                                     |
| 23  | `session.rs`        | `assemble_system_prompt` 改用 `PromptStore::list_all`               | 接入用户提示词和插件提示词                         |

### P1 — 增强能力（建议补齐）

| #   | 模块                | 改动内容                                                     | 说明                       |
| --- | ------------------- | ------------------------------------------------------------ | -------------------------- |
| 24  | `plugin_runtime.rs` | `PromptEntry` 新增 `plugin_id: Option<String>` 区分用户/插件 | 当前已有，确认兼容         |
| 25  | `plugin_runtime.rs` | `drop_plugin_prompts` 同步清理 `factory_entries`             | 卸载插件时一并清除出厂备份 |

---

## 文件变更汇总

| 文件                              | 变更类型 | 说明                                                            |
| --------------------------------- | -------- | --------------------------------------------------------------- |
| `host/src/plugin_runtime.rs`      | 修改     | PromptStore 扩展（持久化、CRUD、回收站、出厂备份、validate）    |
| `host/src/session.rs`             | 修改     | 新增 11 个 core.prompts.* RPC 端点；修改 assemble_system_prompt |
| `{data_dir}/prompts.json`         | 新建     | 用户提示词持久化文件（首次 save 时创建）                        |
| `{data_dir}/prompts_backups.json` | 新建     | 回收站持久化文件                                                |

---

## 实现顺序

1. **先改 `plugin_runtime.rs`**：扩展 `PromptStore`（字段 + 方法），确保编译通过
2. **再改 `session.rs`**：新增 RPC 端点 + 修改 `assemble_system_prompt`
3. **最后写插件**：`prompt-consolidator` Lua 插件

---

_清单完毕，确认后开始实施。_
