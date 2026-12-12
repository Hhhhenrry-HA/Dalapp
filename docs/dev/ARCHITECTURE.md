# 架构

## 现状（2026-12-12，迁移第一阶段后）

模块：`:core:model`、`:core:llm`、`:core:runtime`、`:core:environment`、`:core:data`、`:core:designsystem`、`:dsh-client`、`:app`。切法与依据见 [DECISIONS.md](DECISIONS.md) #13。

已解决：

- 单个 1300 行 ViewModel → 每页一个 ViewModel（`app/.../feature/<名字>/`），共享状态在 `:core:data` 的 `session` 包。
- enum + `when` 导航 → Navigation 3 类型化路由（`app/.../ui/navigation/Routes.kt`）。
- `agent-core` 一个大模块 → `model` / `llm` / `runtime` 三个模块。
- 主题、Markdown、附件组件 → `:core:designsystem`。

还剩的问题：

- **功能还没拆成 Gradle 模块**：ViewModel 已按功能分包，页面仍在 `app/.../ui/screens`。
- **巨型页面文件**：`ChatScreen.kt` 约 1850 行；`PresetsScreen.kt` 约 1290 行；`SearchCapabilitiesBackupScreens.kt`、`SecondaryScreens.kt` 各把三个无关页面塞在一起。
- `:core:llm` 里没按厂商分子包。
- **生成跑在 `viewModelScope`**：Activity 销毁或进程被杀，回复中断。
- **消息搜索是 `LIKE` 全表扫描**；对话和消息一次全量读入内存；图片自己解码。
- 没有 Baseline Profile；release 未开 R8（`isMinifyEnabled = false`）。
原项目（`D:\rikkahub`）用了 Navigation 3、Paging 3、WorkManager、Coil 3、Baseline Profile、Koin，Dalapp 都没有。底层版本两边相同：AGP 9.4.0、Kotlin 2.4.21、Compose BOM 2026.09.00、Room 2.8.5。

## 目标结构

### 模块（边界由编译器保证，功能模块之间不互相依赖）

| 模块 | 内容 |
|---|---|
| `:core:model` | 领域模型，纯 Kotlin |
| `:core:llm` | 协议层，按厂商分子包 `openai/`、`anthropic/`、`google/`，加公共传输 |
| `:core:data` | Room、DataStore、仓库 |
| `:core:runtime` | Agent 循环、历史投影、提示词、工具（联网、MCP、技能） |
| `:core:designsystem` | MD3 Expressive 组件、主题 |
| `:core:environment` | 本机 Shell、SSH、终端 |
| `:dsh-client` | 远程模式：DSH 登录、RPC、WebSocket 多路复用、会话与审批（2026-12-12 已建，纯 Kotlin，见 [DSH_REMOTE.md](DSH_REMOTE.md)） |
| `:feature:chat` `:feature:providers` `:feature:settings` `:feature:memory` `:feature:environment` … | 每个功能一个模块，自带页面、ViewModel、导航入口 |
| `:app` | 只做组装：依赖图、导航宿主、Application |

### 技术选型

- 依赖注入：Metro（见 DECISIONS #5，待验证）。
- 导航：Navigation 3，类型化路由带参数，预测性返回；平板/折叠屏自适应双栏。
- 每页单向数据流：一个 ViewModel、一个不可变 `UiState`、一组操作；SavedState 恢复。
- 生成放进前台服务：离开页面继续生成，结果写库，完成发通知。
- 数据：消息搜索改 Room FTS；对话与消息用 Paging 3；图片用 Coil 3。
- 性能：Baseline Profile、R8 full mode、Compose 稳定性配置。
- 侧栏只留：新对话、搜索、对话列表、环境状态条、设置入口；其余进分组设置页。

### 迁移顺序

1. ~~Metro 验证~~（已完成）。
2. ~~搭模块骨架、依赖图、Navigation 3、设计系统~~（2026-12-12 完成）。
3. 按功能把现有代码迁入，行为不变；每步跑测试和 release 打包。（ViewModel 已按功能拆分；页面与 ViewModel 挪进 :feature:* Gradle 模块待做）
4. 前台生成服务、FTS、Paging。
5. 补功能（FEATURE_GAPS）。
