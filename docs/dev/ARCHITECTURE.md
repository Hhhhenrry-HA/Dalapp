# 架构

## 现状（2026-12-12，模块与功能迁移完成后）

模块：`:core:model`、`:core:llm`、`:core:runtime`、`:core:environment`、`:core:data`、`:core:designsystem`、`:dsh-client`、`:feature:chat`、`:feature:providers`、`:feature:memory`、`:feature:extensions`、`:feature:environment`、`:feature:settings`、`:app`。切法与依据见 [DECISIONS.md](DECISIONS.md) #13、#14。

已解决：

- 单个 1300 行 ViewModel → 每页一个 ViewModel，按功能放进各自的 `:feature:*` 模块；共享状态在 `:core:data` 的 `session` 包。
- enum + `when` 导航 → Navigation 3 类型化路由（`app/.../ui/navigation/Routes.kt`）。
- `agent-core` 一个大模块 → `model` / `llm` / `runtime` 三个模块。
- 主题、Markdown、附件及通用页面组件 → `:core:designsystem`。
- 功能边界由 Gradle 编译器强制：6 个 `:feature:*` 模块只依赖 `:core:data` 和 `:core:designsystem`，互不依赖，也不依赖 `:app`；`:app` 只剩组装、外壳与版本更新。
- 两个合并页面文件（`SearchCapabilitiesBackupScreens.kt`、`SecondaryScreens.kt`）已拆成每页一文件。

还剩的问题：

- **两个巨型页面文件**：`ChatScreen.kt` 约 1850 行、`PresetsScreen.kt` 约 1200 行，尚未在各自模块内拆成子组件文件。
- `:core:llm` 里没按厂商分子包（见 DECISIONS #13）。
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

- 依赖注入：Metro（见 DECISIONS #5，已上线）。
- 导航：Navigation 3，类型化路由带参数，预测性返回；平板/折叠屏自适应双栏。
- 每页单向数据流：一个 ViewModel、一个不可变 `UiState`、一组操作；SavedState 恢复。
- 生成放进前台服务：离开页面继续生成，结果写库，完成发通知。
- 数据：消息搜索改 Room FTS；对话与消息用 Paging 3；图片用 Coil 3。
- 性能：Baseline Profile、R8 full mode、Compose 稳定性配置。
- 侧栏只留：新对话、搜索、对话列表、环境状态条、设置入口；其余进分组设置页。

### 迁移顺序

1. ~~Metro 验证~~（已完成）。
2. ~~搭模块骨架、依赖图、Navigation 3、设计系统~~（2026-12-12 完成）。
3. ~~按功能把现有代码迁入，行为不变；每步跑测试和 release 打包~~（2026-12-12 完成，6 个 `:feature:*` 模块已迁完）。
4. 前台生成服务、FTS、Paging。
5. 补功能（FEATURE_GAPS）。
