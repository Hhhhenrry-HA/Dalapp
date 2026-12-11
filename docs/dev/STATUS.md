# 当前状态

最后更新：2026-12-12

## 分支与提交

- `main`：最新提交 `2015245`（Metro 接入），之前 `b66fc91`（开发文档）、`0b7ec41`（供应商多模型等）。**均未推送**；推送到 `main` 会自动发布（见 AGENTS.md）。
- Metro 已在真机上验证能启动、能聊天，`spike/metro` 已快进合并进 `main` 并删除。
- 数据库版本 4，3→4 迁移**尚未发布**，发布前还能改。
- 协议层改动只用模拟响应测过，没连真实官方接口或中转验证。

## 已修复，待真机复测：「切换模型清空聊天记录」

- **现象（主人真机）**：聊一句 → 去模型页切模型 → 回来后聊天记录没了；侧栏也找不到原会话。
- **原因**：`ConversationDao.upsert` 用的是 `INSERT OR REPLACE`。SQLite 的 REPLACE 是「先删旧行、再插新行」，删旧行触发 `messages` 的 `ON DELETE CASCADE`，该会话的消息全被删光。任何更新会话的操作（切模型、改思考强度、改审批模式、置顶、改名、首条消息改标题）都会触发。
- 这个问题从提交 `08502a6`（Milestone 1）起就存在，不是 Metro 引入的。供应商表 `upsertProfile` 同样问题：会级联删掉 `provider_models`，但目前所有调用方都会重写模型，所以暂未表现出来。
- **已丢失的数据无法恢复**：消息行已从数据库删除，原会话行仍在。
- **修复**：两处改为 Room `@Upsert`（`INSERT … ON CONFLICT DO UPDATE`，不删旧行）。其余 `REPLACE` 的表没有子表，不受影响。
- **回归测试**：`storage/src/test/.../ParentUpdateKeepsChildrenTest.kt`，Robolectric + 内存 Room，验证更新会话保留消息、更新供应商保留模型。首次运行需下载约 210 MB 的 Robolectric Android 运行库。
- **验证**：旧代码下 2 个回归测试都失败（更新会话后消息从 2 条变 0 条，更新供应商后模型从 1 个变 0 个）；修复后通过。全量 70 个测试通过，release 打包通过。

## 下一步

1. 主人真机复测：切模型后聊天记录仍在。
2. 按 ARCHITECTURE「迁移顺序」搭模块骨架、Navigation 3、设计系统。

## 待主人决定

- FEATURE_GAPS 里哪些功能要做、优先级。
- OpenAI Responses 是否发 `store: false`（之前讨论过，未定）。

## 暂不做

- 聊天请求 Bearer 鉴权（主人：没遇到）。
- 工具结果图片挪进 `tool_result`（DECISIONS #4）。
- 开 R8（DECISIONS #7，需先补 keep 规则并真机验证）。
- 修改 LittleWhiteBox 代码（只做了分析）。
