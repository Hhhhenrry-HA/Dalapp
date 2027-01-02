# 手机与 VPS 助手一致性：实现与验收

> 原版 Kotlin 对照。表内列出的是历史实现和独立验收要求。当前工程入口见[架构](ARCHITECTURE.md#当前实现)，实际通过范围见[交接](STATUS.md#当前交接)。

基线 `6959557` · 2026-12-25 · 仅 Dalapp 助手，不含官方 DSH 网页。以下是当前工作区的代码路径和应达到的结果，**不是已通过的测试报告**。检查进度见[当前交接](STATUS.md#当前交接)，长期约束见[决策 #190](DECISIONS.md#190-跨宿主运行规则的归属2026-12-25)。

## 为什么会反复分叉

原来两端都调用同一个模型循环，但宿主先各自删工具，结束后又各自解释回执。手机可以通过“能筛出受托新图”的测试，VPS 也可以通过“受托时没有绘图工具”的测试。两边都绿，发起方仍拿不到图。另一个缺口在展示：下载能返回正确的文件，不代表用户在消息里看得到图。这两类问题不能靠每次发布后分别补按钮解决，也不能凭现象断言当条消息走了哪条路径。

现在按**工作来源、执行者的有效权限、已提交的结果、接收者**检查全程。只换宿主时，固定模型能力、授权、审批选择、输入和交付目标；改变来源时，单独验证新增或失去的权限。连接可达、助手同名、工具同名、文件同名都不建立授权。

## 从用户要拿到的结果开始

| 入口 | 正常结果 | 停止、失败或断线后 |
|---|---|---|
| 私聊、重答 | 用户在原问题看回答和成品；编辑与重答按 [#254](DECISIONS.md#254-私聊只留当前回答2026-12-29) | 按同一规则恢复当前尝试；有操作未确认时先核对，取件失败只重取原件 |
| 群聊 | 只有获准的发言和成品进入群记录；查阅别处不等于公开 | 先查原运行，符合条件的附件由用户决定是否补发；拒绝不发布，不重新点名 |
| 定时 | 在该次日志看结果；检查未命中和重复事件保持安静 | 区分等审批、等待接续、失败、停止和结果未知；不重领同一次任务 |
| 委托、续办 | 发起方从原卡看本次结果；接手方用自己的模型、权限和独立记录 | 只查原回执，不因失联再派；取消跟进不停止接手方，不能续办仍可查结果 |

## 逐项核对

### A · 授权与收尾

| 编号 | 共用判断和宿主责任 | 必须挡住的反例 |
|---|---|---|
| A1 授权修订 | [VPS 授权更新](https://github.com/Hhhhenrry-HA/Dalapp/blob/6959557436b2c8747de67b375a8cb183bedb66e2/server/src/main/kotlin/com/henry/dalapp/server/ServerSharing.kt#L104-L178)按修订使受影响的旧运行失效；[MCP](https://github.com/Hhhhenrry-HA/Dalapp/blob/6959557436b2c8747de67b375a8cb183bedb66e2/server/src/main/kotlin/com/henry/dalapp/server/ServerMcp.kt#L36-L63)在发现和调用前再查当前授权。手机按[当前配置与发现批次](https://github.com/Hhhhenrry-HA/Dalapp/blob/6959557436b2c8747de67b375a8cb183bedb66e2/core/data/src/main/kotlin/com/henry/dalapp/session/SharedServices.kt#L153-L206)复核。 | 离线撤权再以同内容重授，旧审批不能借新版本执行；同版本重复确认不能误取消。主人资料同文重授与首次同步空资料分开验。 |
| A2 结果未知 | [执行循环](https://github.com/Hhhhenrry-HA/Dalapp/blob/6959557436b2c8747de67b375a8cb183bedb66e2/core/runtime/src/main/kotlin/com/henry/dalapp/agent/AgentRunner.kt#L575-L644)区分准备、审批、实际发出和回执提交。命令由会话收尾，付费媒体另记提交时点。[答复结论](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/runtime/src/main/kotlin/com/henry/dalapp/agent/TurnConclusion.kt)和两端替换事务不接受未确认结果。 | 等审批或只等取件时停止，不虚构已执行；已发出无回执不报成功，不自动重试。后续文字不能触发重答替换、群终答发布或任务成功。 |
| A3 定时结果 | 两端调用 [ScheduledExecution](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/runtime/src/main/kotlin/com/henry/dalapp/tasks/ScheduledExecution.kt#L42-L61)。结合本次配对报告、最后一次失败和最新计划判定；[检查基线](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/model/src/main/kotlin/com/henry/dalapp/tasks/TaskResult.kt#L8-L23)只随确认结果变化。 | 失败后仅有正文不能报成功；修复后可在后续批次明确报告。重复事件静默，失败不清基线，明确解除后同一事件可再次触发。 |
| A4 手机跨窗 | [手机接续](https://github.com/Hhhhenrry-HA/Dalapp/blob/6959557436b2c8747de67b375a8cb183bedb66e2/feature/chat/src/main/kotlin/com/henry/dalapp/feature/chat/LocalChat.kt#L1589-L1610)只给同一次、已校验的日志传入计划；[执行循环](https://github.com/Hhhhenrry-HA/Dalapp/blob/6959557436b2c8747de67b375a8cb183bedb66e2/core/runtime/src/main/kotlin/com/henry/dalapp/agent/AgentRunner.kt#L219-L223)复核后恢复原目标、标准和已核对状态。 | 对照连续执行与切窗。已核对后直接写、改目标或删标准均拒绝；旧私聊、别次任务、过期游标不恢复执行权、审批或核对次数。 |

### B · 交付、取件与展示

| 编号 | 实现路径 | 必须挡住的反例 |
|---|---|---|
| B1 受托绘图 | [入口和通道](https://github.com/Hhhhenrry-HA/Dalapp/blob/6959557436b2c8747de67b375a8cb183bedb66e2/core/environment/src/main/kotlin/com/henry/dalapp/env/AssistantTools.kt#L32-L61)决定能否提供绘图；[好友权限](https://github.com/Hhhhenrry-HA/Dalapp/blob/6959557436b2c8747de67b375a8cb183bedb66e2/core/runtime/src/main/kotlin/com/henry/dalapp/agent/ChatExpression.kt#L74-L81)再约束最终工具。成功后只选[本次已配对、放行的生成图](https://github.com/Hhhhenrry-HA/Dalapp/blob/6959557436b2c8747de67b375a8cb183bedb66e2/core/runtime/src/main/kotlin/com/henry/dalapp/agent/DelegationResults.kt#L32-L43)。[空正文收尾](https://github.com/Hhhhenrry-HA/Dalapp/blob/6959557436b2c8747de67b375a8cb183bedb66e2/core/runtime/src/main/kotlin/com/henry/dalapp/agent/AgentRunner.kt#L275-L281)使用同一判据，不把调用前的进度文字交作答案。[手机收件](https://github.com/Hhhhenrry-HA/Dalapp/blob/6959557436b2c8747de67b375a8cb183bedb66e2/core/data/src/main/kotlin/com/henry/dalapp/storage/Delegations.kt#L249-L323)和[VPS 取件](https://github.com/Hhhhenrry-HA/Dalapp/blob/6959557436b2c8747de67b375a8cb183bedb66e2/server/src/main/kotlin/com/henry/dalapp/server/ServerHandoffs.kt#L103-L192)分别核对发起方、原回执、接手方和运行。 | 对照手机→手机、手机→VPS、同一 VPS 内委托。无通道不提供生成工具；拒绝或调用前撤权不发出生成请求。错回执、旧运行、私有预览、未核对图、失败和已删除来源不能换取新字节。已收到的手机副本随发起方记录保存。 |
| B2 原消息看图 | [工作区成品](https://github.com/Hhhhenrry-HA/Dalapp/blob/6959557436b2c8747de67b375a8cb183bedb66e2/feature/chat/src/main/kotlin/com/henry/dalapp/feature/chat/WorkspaceFileDeliveries.kt#L97-L180)以回执、序号、大小和摘要取原件；[群副本](https://github.com/Hhhhenrry-HA/Dalapp/blob/6959557436b2c8747de67b375a8cb183bedb66e2/feature/chat/src/main/kotlin/com/henry/dalapp/feature/chat/ChatAttachments.kt#L188-L218)仅用已公开的本地文件。与普通图片共用[可见时加载和有界解码](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/designsystem/src/main/kotlin/com/henry/dalapp/ui/components/DeliveryImages.kt#L51-L160)。 | 改名、同名替换、伪图片、下载中断和缓存淘汰。普通写入链接不是版本化成品；类型提示只决定是否探测，不足以认定图片。保留文件入口，取件失败重试不触发生成。 |
| B3 群恢复 | [本轮成品筛选](https://github.com/Hhhhenrry-HA/Dalapp/blob/6959557436b2c8747de67b375a8cb183bedb66e2/core/runtime/src/main/kotlin/com/henry/dalapp/agent/GroupTurn.kt#L223-L250)同时用于正常交付、[手机待确认](https://github.com/Hhhhenrry-HA/Dalapp/blob/6959557436b2c8747de67b375a8cb183bedb66e2/core/data/src/main/kotlin/com/henry/dalapp/storage/GroupStore.kt#L387-L419)和[VPS 列举与下载](https://github.com/Hhhhenrry-HA/Dalapp/blob/6959557436b2c8747de67b375a8cb183bedb66e2/server/src/main/kotlin/com/henry/dalapp/server/ServerGroups.kt#L69-L88)。 | 失败、中断、停止后逐项比对列举和按编号可下载的附件；草稿、私有预览、输入原件、未核对或已交还用户的计划都不补发。拒绝、重复取回不产生第二条群消息。 |

### C · 容易被入口掩盖的条件

| 编号 | 实现路径 | 对照条件 |
|---|---|---|
| C1 委托续办 | [续办身份](https://github.com/Hhhhenrry-HA/Dalapp/blob/6959557436b2c8747de67b375a8cb183bedb66e2/core/runtime/src/main/kotlin/com/henry/dalapp/agent/DelegationResults.kt#L10-L25)不含显示名。两端重新核实执行配置及回执，只有进程内等待组能发起跟进。 | 只改名与改人设、权限或模型分开；忙时等待，取消或重启不重放。 |
| C2 手动压缩 | 接单前匹配确认快照；接单后[手机私聊和群](https://github.com/Hhhhenrry-HA/Dalapp/blob/6959557436b2c8747de67b375a8cb183bedb66e2/core/data/src/main/kotlin/com/henry/dalapp/storage/DalappRepository.kt#L539-L549)与[VPS](https://github.com/Hhhhenrry-HA/Dalapp/blob/6959557436b2c8747de67b375a8cb183bedb66e2/server/src/main/kotlin/com/henry/dalapp/server/ServerSharing.kt#L94-L103)区分偏好与授权。 | 只改阈值不废弃在途结果；撤销所用模型或变更原历史不能覆盖现状。 |
| C3 计划权限 | [共用上限](https://github.com/Hhhhenrry-HA/Dalapp/blob/6959557436b2c8747de67b375a8cb183bedb66e2/core/model/src/main/kotlin/com/henry/dalapp/tasks/TaskSpec.kt#L14-L16)允许计划更严格，不许比助手更宽。两端支持助手任务、主动检查和单次立即执行；[VPS 计划](https://github.com/Hhhhenrry-HA/Dalapp/blob/6959557436b2c8747de67b375a8cb183bedb66e2/server/src/main/kotlin/com/henry/dalapp/server/ServerTasks.kt#L55-L101)由所属助手确认。 | 改审批暂停关联模型计划，不能顺带提权；立即执行不恢复暂停计划。纯提醒、版本关注与系统通知仍归手机。 |
| C4 工具供给 | [HTTP MCP 目录](https://github.com/Hhhhenrry-HA/Dalapp/blob/6959557436b2c8747de67b375a8cb183bedb66e2/core/runtime/src/main/kotlin/com/henry/dalapp/agent/McpClient.kt#L63-L83)按完整定义的字节数限额，单服务失败隔离；估算只复用已发现定义。搜索装配和共享共用[当前渠道](https://github.com/Hhhhenrry-HA/Dalapp/blob/6959557436b2c8747de67b375a8cb183bedb66e2/core/runtime/src/main/kotlin/com/henry/dalapp/agent/WebTools.kt#L61-L65)。 | 冷启动未打开设置、目录过大、发现失败、空密钥和撤权分别验。纯文本模型不发现工具；VPS 仍要求 HTTPS MCP。 |
| C5 工作区视觉 | 支持工具和视觉的模型按[共用快照规则](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/environment/src/main/kotlin/com/henry/dalapp/env/WorkspaceImage.kt)读取；两端按[同一布局](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/environment/src/main/kotlin/com/henry/dalapp/env/office/SlideLayout.kt)制作幻灯片示意。 | 检查同一文档、损坏图片、超预算和缺字。VPS 的 Java 17 读图器不解 WebP；示意图不能证明真实排版。模型看图、模型画图和用户看图独立验收。 |

## 回归入口与验收缺口

[共享样本和预期](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/runtime/src/parityTest/kotlin/com/henry/dalapp/parity/AssistantScenarios.kt)只进测试源，不从生产判据计算期望。新增场景先写可观察的结果，再让宿主适配实际入口。**两端都等于独立预期**才算通过；不能让一个宿主的输出充当另一个的答案。

| 共用样本 | 手机侧 | VPS 侧 |
|---|---|---|
| 停止、未知和成功的重答候选 | [Room 版本提交](https://github.com/Hhhhenrry-HA/Dalapp/blob/6959557436b2c8747de67b375a8cb183bedb66e2/core/data/src/test/kotlin/com/henry/dalapp/storage/ReplyVersionRepositoryTest.kt#L133) | [SQLite 版本提交](https://github.com/Hhhhenrry-HA/Dalapp/blob/6959557436b2c8747de67b375a8cb183bedb66e2/server/src/test/kotlin/com/henry/dalapp/server/ServerChatHistoryTest.kt#L98) |
| 失败与修复、重复事件与解除 | [定时收尾](https://github.com/Hhhhenrry-HA/Dalapp/blob/6959557436b2c8747de67b375a8cb183bedb66e2/feature/chat/src/test/kotlin/com/henry/dalapp/feature/chat/ScheduledTurnTest.kt) | [计划执行和基线](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/server/src/test/kotlin/com/henry/dalapp/server/ServerScheduledExecutionTest.kt) |
| 获准与排除的图、同一张 PNG | [卡片投影](https://github.com/Hhhhenrry-HA/Dalapp/blob/6959557436b2c8747de67b375a8cb183bedb66e2/feature/chat/src/test/kotlin/com/henry/dalapp/feature/chat/DelegationCardProjectionTest.kt)、[取件与解码](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/feature/chat/src/test/kotlin/com/henry/dalapp/feature/chat/DeliveryImageTest.kt) | [委托取件与分块](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/server/src/test/kotlin/com/henry/dalapp/server/ServerHandoffMediaTest.kt)、[工作区回执](https://github.com/Hhhhenrry-HA/Dalapp/blob/6959557436b2c8747de67b375a8cb183bedb66e2/server/src/test/kotlin/com/henry/dalapp/server/ServerEngineTest.kt#L1324) |

另外检查[两种工作区的工具装配](https://github.com/Hhhhenrry-HA/Dalapp/blob/6959557436b2c8747de67b375a8cb183bedb66e2/core/environment/src/test/kotlin/com/henry/dalapp/env/AssistantToolsTest.kt)、[执行与切窗](https://github.com/Hhhhenrry-HA/Dalapp/blob/6959557436b2c8747de67b375a8cb183bedb66e2/core/runtime/src/test/kotlin/com/henry/dalapp/agent/AgentRunnerTaskGoalTest.kt#L296-L359)、[手机授权变化](https://github.com/Hhhhenrry-HA/Dalapp/blob/6959557436b2c8747de67b375a8cb183bedb66e2/core/data/src/test/kotlin/com/henry/dalapp/storage/TaskRepositoryTest.kt#L456)、[VPS 授权变化](https://github.com/Hhhhenrry-HA/Dalapp/blob/6959557436b2c8747de67b375a8cb183bedb66e2/server/src/test/kotlin/com/henry/dalapp/server/ServerEngineTest.kt#L405)、[手机收件和备份](https://github.com/Hhhhenrry-HA/Dalapp/blob/6959557436b2c8747de67b375a8cb183bedb66e2/core/data/src/test/kotlin/com/henry/dalapp/storage/AssistantStorageTest.kt#L930)及[群下载边界](https://github.com/Hhhhenrry-HA/Dalapp/blob/6959557436b2c8747de67b375a8cb183bedb66e2/server/src/test/kotlin/com/henry/dalapp/server/ServerGeneratedMediaTest.kt#L163)。

**仍须单独验证**：[两条蓝图旅程](BLUEPRINT.md#跨设备协作)用模拟服务对照模型实际收到的工具、审批与外部调用次数，再在原聊天检查缩略图、轻点看原图、重进、断线重取和错版本。逻辑、存储或解码用例均不能替代真实界面验收。复核具体反馈先取得原助手、入口、运行、当时生效的服务授权、请求工具名和回执类型，不收集密钥、私聊正文或原图。
