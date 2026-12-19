# 架构

[正式版和 Debug](DECISIONS.md#33-远程设备进入正式版2026-12-16) 共用的远程外壳由 `DevicePage` 按当前 WebView 绑定增强功能。`AddonPanel` 展示选择与确认，`AddonManager` 串行处理用户请求，`AddonRemote` 负责官方插件管理 RPC，`AddonCatalog` 负责目录和归档校验。持久状态和信任边界见 [决策 #28](DECISIONS.md#28-首次连接的增强功能2026-12-15)。

## Dalapp 服务器上的助手（2026-12-19）

- 规则见[决策 #86](DECISIONS.md#86-助手创建时定家2026-12-19)–[#88](DECISIONS.md#88-按设备单向同步配置2026-12-19)。`:core:host` 是手机与服务器共用的 JVM 契约：`HostWire` 请求/回复、`HostedId(serverId, assistantId)` 与 `ServiceGrant`（单调版本、内容摘要、仅以设备回执确认、撤权写持久墓碑）。服务器上的助手以 `host:<服务器 UUID>:<助手 UUID>` 标识，从不按显示名匹配或合并。
- `:server` 是 JVM 17 Linux 守护进程，`distZip` 产出 `dalapp-server.zip` 并由 `:app` 打包为资产。以用户级 systemd 运行，只监听数据目录内的私有 Unix 套接字；`rpc` 子命令经 SSH exec 转发单行请求与回复（请求上限 4 MiB，回复 8 MiB）。`ServerStore` 原子写入 `config.json`（令牌、用户资料、模型服务、技能与 MCP 的版本条目）和每位助手一份记录及私有工作区、记忆目录。`ServerEngine` 串行处理请求，运行使用工作区与记忆文件工具、执行计划、同步来的只读技能和仅限 HTTPS 的 MCP；没有任意命令工具。守护进程重启把进行中的运行标为中断，不重放。
- `DalappSshHost` 经已固定主机指纹的 SSH 检查环境、校验 SHA-256 后安装、升级、卸载（保留数据）和按日志恢复部署，不使用 sudo、不开公网端口。手机端 `HostFleet` 是配对的唯一所有者：配对令牌存应用私有 `noBackupFilesDir`，不进便携备份；对每台设备逐项登记模型服务、用户资料、技能和 MCP 的授权版本，变化时按设备串行推送，收到同版本回执才标记已同步。设备离线时保持待同步，撤权在回执前不算生效。
- 手机端列表合并本机助手与各设备的服务器助手；`HostedChatScreen` 每次从服务器读取完整历史，不在手机落库，不自动重发。跨设备委托复用 `delegations` 表，目标为服务器助手时由 `HostFleet.dispatch` 以委托编号作运行编号发送，重连后按原编号核对；手机重启不会把这类记录标为中断。

## 本机助手与委托（2026-12-19）

- [一个助手就是一条对话](DECISIONS.md#85-一个本机助手就是一个会话2026-12-19)。Room 9→10 新增 `local_assistants`、`assistant_home` 和 `delegations`。助手以对话 ID 为主键，沿用对话的名称、模型、思考强度和审批设置，另存身份、性格和私有目录键。尚未配置模型时创建的助手在首次提问入库时绑定实际模型；绑定的模型缺失时不切换到其他服务。`assistant_home` 保存唯一的共享用户资料和旧资料迁移标记。私有 Markdown 按目录键分开，`memory_docs` 检索和索引更新都限定同一个键。
- `ensureAssistant` 首次将旧设定、普通记忆和未指定对话的草稿交给默认助手，副本提交后才清理旧数据。旧对话和任务记录保留在历史区，不按标题认领。编辑旧问题在当前助手内追加新一问，不另开对话。删除助手先移走私有目录，再清理所属数据；冷启动按存活的目录键恢复未提交的删除或清除残留。删除最后一位后创建空白助手，不重复迁移。
- `GenerationState` 按助手互斥，恢复备份独占。`LocalChat` 为每次运行持有独立的 `ChatRun`（流式回复、重试、审批、计划、压缩和停止目标）。切换助手只切换订阅。`GenerationServiceHost` 让多项交互工作共用一个前台服务，停止操作按运行编号寻址，最后一项结束才退出。每轮单独连接 SSH；同时使用同一 SSH 配置时共用文件锁，全部释放后才能改动该配置。
- `delegate_task` 在审批通过后预留接手助手，`DalappRepository.appendMessage` 核对当前工具批次，把成功回执和委托记录同事务写入，再由应用作用域启动独立工作。接手方使用自己的对话、模型与权限，不消耗输入框草稿，不再转委托。发起方的卡片锚定原回执，按委托编号展示状态、答复及本次生成的图片；`delegation_status` 只能查本助手发出的委托。双方都不能在交接期间被删除，完成后删除接手方不清除发起方拿到的结果。
- `DelegationSnapshot` 为主对话和旧回复提供同一份卡片状态。接手方有已确认的执行计划时，用发起方、接手方、委托编号和原回执匹配当前卡片，只显示已完成步数与总步数。计数来自本轮 `TaskPlanProjection`，不复制步骤正文、不落库，也不以计划走完代替委托结果。
- 便携备份 v4 按助手携带设定、记忆和委托结果。恢复时分别校验主历史和每个旧回复中的工具调用与回执，不允许跨版本配对。v2/v3 的旧资料只交给原默认助手；若它已删除则另建，不覆盖其他助手。委托记录不是执行队列，进程重启或导入备份后，未结束的委托标为中断，不自动重发。

## 本机助手的工作区（2026-12-18）

- `ExecutionEnvironments` 观察默认偏好 `activeEnvironmentId` 与 SSH 配置。`forManualUse` 供文件浏览和终端使用；远程 DSH 仍由 `DevicePage` 独立打开。`LocalChat` 提交时通过 `forTurn` 固定本轮的 `AssistantWorkspaces`，估算和压缩只组装目录与工具定义，不连接服务器。规则见[决策 #82](DECISIONS.md#82-本机助手与默认工作区2026-12-18)。
- Room 7→8 为每条 SSH 配置增加可空的 `assistantHostKey`，其值就是[授权](DECISIONS.md#83-ssh-逐台授权给本机助手2026-12-18)时确认的 SHA-256 指纹，不另存布尔值。首次准备该目标时 `DalappRepository` 在写锁内核对原配置并标为在用；锁外按需连接、审批和执行，整轮结束或取消后关闭并释放。编辑、删除、导入不得覆盖在用连接。`AssistantHostKeys` 在 SSH 认证前核对主机；命令与文件复用 `SftpFiles` 固定的根目录。
- `TurnWorkspaces` 按 `workspace` 路由；省略时只用本轮默认值。每台设备独立持有文件读取版本与 Shell，记忆只交给手机。`AgentRunner` 提交工具批次前，把公开的 `ToolWorkspace` 随调用保存，保留原始模型参数。审批使用 `PreparedTool` 的本机预览，命令在执行前重新核对已确认的目录。拒绝、失败和进程中断后的未确认记录都保留原目标，不从当前设置推断。文件交付拒绝显式非本机的回执。

## 文件与记忆（2026-12-18）

- `:feature:chat` 的 `LocalChat.toolsFor` 将本轮的 `TurnWorkspaces`、本机记忆仓库提供的 `FileSpace` 和可选的 `ImageSnapshot` 组合为一套工具。`:core:environment` 持有文件契约、本机及 SFTP 后端，每个空间独立加锁，`RunFiles` 的读过版本、分页覆盖和可重定位的原文只在本轮有效。
- `:core:runtime` 的 `AgentRunner` 在审批前调用 `prepare`，`PreparedTool` 暂存操作、失败或预览；预览只给本次审批，不写进历史。`FileBatch` 负责版本复核、同根暂存和回滚。`:core:data` 的 `MarkdownMemoryRepository` 管理 Markdown、编辑校验、目录和备份快照，批次最后由 `MemoryDao` 在一个 Room 事务里更新文档和全文索引。边界见[决策 #79](DECISIONS.md#79-文件批次与读图回放2026-12-18)。
- `LocalChat` 每轮从 `DalappRepository.profileFor` 和 `memoryFor` 取得当前助手的常驻资料与记忆空间。`DalappPrompts` 和 `UpdateProfileTool` 使用同一份资料快照，手动编辑与工具都通过 `replaceProfile` 在 Room 事务中核对原值并写入。目录由 `MarkdownMemoryRepository.directory` 在文件锁内枚举已发布路径、按需检查有限长度的文件头，再由 `MemoryDirectory` 排序和控制预算。聊天只观察索引变更信号，正文走原有文件工具、消息入库和 `HistoryProjector` 回放，见[决策 #81](DECISIONS.md#81-稳定的记忆目录与按需读取2026-12-18)。
- `:core:data` 的 `WorkspaceImageSnapshot` 按本次运行管理读图附件，由 `LocalChat` 在回执写入后交接。`:core:model` 配对工具回执，`:core:llm` 的 `RequestImages` 先为本次请求规划图片，各协议再按原批次回放。文件交付另走成功回执中的本机工作区标记，工具与交付共用 `:core:model` 的 `WorkspacePath`，点开时再由 `FileDeliveryDialog` 核验并复制当前文件。资源与恢复边界见[决策 #80](DECISIONS.md#80-文件并发保护与读图资源边界2026-12-18)。

## 本机定时任务（2026-12-19）

- `:core:data/tasks` 持有 `TaskSpec`、日历计算、`TaskController`、聊天管理工具和结果判定。`TaskStore` 与 `DalappRepository` 共用写锁；Room 8→9 新增计划与执行记录，保留最近 100 条终态和全部活动记录。计划版本与到期点防止重复领取，执行记录中的接续指纹只在两段交接时使用。接续从结果会话最后一问读取，校验整段消息身份、批次及回执，和会话运行日志在同一事务交接。历史被改动、会话删除或被备份覆盖时不从其他内容续跑。
- `:app/tasks` 的 `AndroidTasks` 在写锁内登记计划对应的系统请求，再由仓库提交版本。应用进前台时核对 Room 与系统队列，`ScheduledTaskWorker` 负责带回到期或接续标识。模型任务经过 `GenerationState` 进入同一个 `LocalChat`，让出窗口时释放聊天和 SSH 资源。提醒和 `ReleaseWatch` 不占用模型。`TaskNotifications` 按执行记录上的 `pendingNotice` 投递，处理后清除标记；将已签名的记录目标交给 `MainActivity`，审批目标仍是对应聊天。
- `:feature:chat` 的任务中心、编辑器和聊天调用同一控制器。`TaskSpec.assistantId` 决定执行身份与聊天工具可见的计划，结果仍在独立任务记录中。旧计划没有归属时不读取私有资料。删除助手暂停其模型计划，保留提醒、版本关注和既有结果；补选助手时审批重置为询问，新结果另存。`ScheduledTurn` 管理本次模型上下文和检查报告，`LocalChat` 复用原有工具、审批和回执链路。约束、删除与验收见[决策 #84](DECISIONS.md#84-本机调度与前后台同权2026-12-19)。

## 移动端状态归属（2026-12-18）

本机联网工具由 `:core:runtime` 的 `WebToolsClient` 按运行创建，`WebPageTools` 持有本轮临时网页；历史仍只经正常工具回执路径进入仓库。`:feature:chat` 的 `LastMainInput` 只参与用量展示，不进入压缩预算。详见[网页读取与续读](DECISIONS.md#70-本机网页读取与续读2026-12-18)和[实测输入与估算](DECISIONS.md#71-本机聊天的实测输入与估算2026-12-18)。

本机入口分工见[功能入口与返回](MOBILE_UX.md#功能入口与返回)。`SettingsHubScreen` 中的 `settingsSections` 描述设置分组、目的路由和摘要。`MainActivity` 绑定页面与状态，聊天快捷入口和设置使用同一条目的路由。`AppNavigator` 以实际进入路径维护返回栈。`ShellViewModel` 继续持有版本检查与下载状态。

本机聊天由进程单例 `LocalChat` 持有编辑器、阅读位置和运行归属，`ChatViewModel` 只提供页面入口，`DalappRepository` 通过 Room 管理持久状态。`GenerationState` 协调聊天与恢复备份。交互聊天通过 `GenerationHost` 接入 `:app` 的 `GenerationService`，生命周期见[决策 #47](DECISIONS.md#47-本机任务的前台服务与状态归属2026-12-17)，事务边界见[决策 #37](DECISIONS.md#37-本机恢复与内容保护2026-12-16)。`DeviceHost` 管理设备选择与页面留存，`DevicePage` 管理各自的 WebView、连接提示和手动恢复。见[决策 #38](DECISIONS.md#38-设备页留存和断线2026-12-16)。

`ChatSpeech` 由 `LocalChat` 管理录音、草稿归属和朗读，离开页面时停止录音与播放；设置页与聊天页共享语音配置。`SpeechStore` 单独保管加密配置。`ContextTokens` 估算请求，`ContextBudget` 计算阈值，`CompactionRun` 在发送和工具续跑前确定归档范围。`SummaryWriter` 按压缩模型预算生成摘要，`HistoryProjector` 负责后续回放。详见[决策 #44](DECISIONS.md#44-本机上下文压缩2026-12-17)。`ReplyVersionDao` 保存候选步骤和历史版本，活动历史仍由 `ConversationDao` 管理。`FileDeliveryDialog` 统一处理已校验的工作区文件或远程下载副本。具体边界见[决策 #43](DECISIONS.md#43-本机对话与文件交付2026-12-17)。

## 现状（2026-12-12，模块与功能迁移完成后）

模块：`:core:model`、`:core:llm`、`:core:runtime`、`:core:environment`、`:core:data`、`:core:designsystem`、`:dsh-client`、`:feature:chat`、`:feature:providers`、`:feature:memory`、`:feature:extensions`、`:feature:environment`、`:feature:settings`、`:feature:remote`、`:app`。切法与依据见 [DECISIONS.md](DECISIONS.md) #13、#14、#15。

已解决：

- 单个 1300 行 ViewModel → 每页一个 ViewModel，按功能放进各自的 `:feature:*` 模块；共享状态在 `:core:data` 的 `session` 包。
- enum + `when` 导航 → Navigation 3 类型化路由（`app/.../ui/navigation/Routes.kt`）。
- `agent-core` 一个大模块 → `model` / `llm` / `runtime` 三个模块。
- 主题、Markdown、附件及通用页面组件 → `:core:designsystem`。
- 功能边界由 Gradle 编译器强制：`:feature:*` 只依赖 core 模块（远程模式另依赖 `:dsh-client`），互不依赖，也不依赖 `:app`；`:app` 只剩组装、外壳与版本更新。
- 两种模式共用的聊天展示组件在 `:core:designsystem` 的 `ui/chat`，各模式把自己的领域数据适配进去。
- 两个合并页面文件（`SearchCapabilitiesBackupScreens.kt`、`SecondaryScreens.kt`）已拆成每页一文件。

还剩的问题：

- 聊天与供应商页面已拆出输入区、工具摘要、模型详情和编辑组件；后续仍可按职责进一步拆分 `LocalChat`。
- `:core:llm` 里没按厂商分子包（见 DECISIONS #13）。
- 本机生成已由前台服务维持，进程中断后的恢复沿用[决策 #37](DECISIONS.md#37-本机恢复与内容保护2026-12-16)。
- **消息搜索是 `LIKE` 全表扫描**；对话和消息一次全量读入内存；图片自己解码。
- 没有 Baseline Profile；release 未开 R8（`isMinifyEnabled = false`）。
原项目（`D:\rikkahub`）使用的 Navigation 3 与 WorkManager 在 Dalapp 已分别接入导航与本机调度。Paging 3、Coil 3、Baseline Profile、Koin 仍未采用。底层版本两边相同：AGP 9.4.0、Kotlin 2.4.21、Compose BOM 2026.09.00、Room 2.8.5。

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
| `:dsh-client` | DSH 协议：`DshRpc`、`DshLink`（自动重连）、会话记录与审批/提问归并（纯 Kotlin，见 [DSH_REMOTE.md](DSH_REMOTE.md)） |
| `:feature:chat` `:feature:providers` `:feature:settings` `:feature:memory` `:feature:environment` `:feature:remote` … | 每个功能一个模块，自带页面、ViewModel、导航入口 |
| `:app` | 只做组装：依赖图、导航宿主、Application |

### 技术选型

- 依赖注入：Metro（见 DECISIONS #5，已上线）。
- 导航：Navigation 3，类型化路由带参数，预测性返回；平板/折叠屏自适应双栏。
- 每页单向数据流：一个 ViewModel、一个不可变 `UiState`、一组操作；SavedState 恢复。
- 生成已接入前台服务，详见[决策 #47](DECISIONS.md#47-本机任务的前台服务与状态归属2026-12-17)。
- 数据：消息搜索改 Room FTS；对话与消息用 Paging 3；图片用 Coil 3。
- 性能：Baseline Profile、R8 full mode、Compose 稳定性配置。
- 侧栏和设置分工按[功能入口与返回](MOBILE_UX.md#功能入口与返回)维护。

### 迁移顺序

1. ~~Metro 验证~~（已完成）。
2. ~~搭模块骨架、依赖图、Navigation 3、设计系统~~（2026-12-12 完成）。
3. ~~按功能把现有代码迁入，行为不变；每步跑测试和 release 打包~~（2026-12-12 完成，6 个 `:feature:*` 模块已迁完）。
4. 前台生成服务已实现；继续 FTS、Paging。
5. 补功能（FEATURE_GAPS）。
