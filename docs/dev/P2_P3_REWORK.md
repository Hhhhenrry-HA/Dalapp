# Dalapp 开发返工交接：助手核心与三端独立运行

> 历史交接。下文的退回、批次、路径和验收结果只对应当时的版本；现行顺序见[施工计划](IMPLEMENTATION_PLAN.md#现行交付顺序)。

2026-12-28　｜　交给开发负责人、内核、Android、Windows、Linux 和回归负责人

**退回 P2，暂停扩大 P3。** 现版手机、电脑和 VPS 仍共用 Kotlin 的 AgentRunner。Rust 候选重写了执行循环，已能接单、调用工具、审批、停机重开和按版本交付，但在选模型、记住约定、长任务和定时执行上有可复现的退步。三端普通启动还缺从用户配置到模型请求的连接。先解决这些主路径，保留现有的平台成果。

**第一批交给内核组：K1 核对用户所选模型 → K2 补身份和记忆目录 → K3 修长聊压缩 → K4 修长任务与交付。** 验证时同时看模型收到什么、工具实际做了什么、主人最终拿到什么。

[现场复现](#现场复现) · [P2 返工单](#p2-返工单) · [P3 返工单](#p3-返工单) · [平台实跑与分期](#平台实跑与分期) · [复验与交付](#复验与交付)

## 负责人先分这三步

1. **先保住主人下达的那一次指令。** 内核组先接 K1、K2、K3、K4，平台组提供原版调用入口和现场样本。用同一项工作贯穿：主人给小林配置服务，在原私聊选模型，按先前约定整理一份长报告，批准写入，再确认交付。中途另开窗口、修改选择、停止或丢回执，都要能说明哪一次工作生效、实际调用了谁、哪一版交到哪里。
2. **再按完整功能移交。** K5–K10 分给运行时、工具、调度与数据负责人。现场复现列出已确认的阻断点和改进机会；按[逐模块清单](ARCHITECTURE_AUDIT.md#逐模块处置)补查其余路径，特别是正常使用、取消、断流、重启、撤权和删除。原版自身的缺陷也要修，见 E5。
3. **核心行为稳定后再接宿主。** 三端先共用 S1、S2，再按[#247](DECISIONS.md#247-三端串行恢复2026-12-28)逐端施工。每端先走普通启动，不能靠测试先塞好模型、代调页面或直接操作底层数据库。跨端、桌面窗口和正式切换另见末尾分期。

按[决策 #242](DECISIONS.md#242-重构逐项改进找不到改进点才允许持平2026-12-28)：以原版正确行为为底线，主动查错，能大幅改善就大幅改善。找不到改进点才允许有依据地持平。补回缩水只算恢复，其他收益不能抵消单项退步。

**交接版本。** `D:\dalapp`，`main`，`fa3921de312f375f9b6eea2e9a925bf669fc288f`。核对时 `app`、`core`、`feature`、`server`、`desktop` 与 HEAD 一致。[手机 LocalChat](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/feature/chat/src/main/kotlin/com/henry/dalapp/feature/chat/LocalChat.kt#L1633) 与 [ServerTurn](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/server/src/main/kotlin/com/henry/dalapp/server/ServerTurn.kt#L81) 调用原版 AgentRunner；候选由 [Resident](../../native/resident/src/pump.rs#L131) 调 [Home::converse](../../native/kernel/src/chat/runner.rs#L532)。**`native/` 和这份交接均在未提交工作区。只拿 main 或普通 git diff 会漏掉候选。** 接手前核对[快照](#复验与交付)，别把 `.tmp/`、构建产物或用户资料打包交接。

**授权边界。** [决策 #240](DECISIONS.md#240-三端宿主与平台入口只在隔离候选接合2026-12-28) 的隔离范围内，Android 候选的旧业务按 [#260](DECISIONS.md#260-安卓只保留原界面和系统接入2026-12-29) 同批删除。仅本机离线、临时样本，不碰真实库、密钥、设备或外部服务，不部署、切换正式产品、提交、推送、发布或重启外壳对测。

## 现场复现

**证据范围。** 「实跑」取本机源码编译，按场景执行原版或候选的实际逻辑；Rust 侧用临时 SQLite。模型和工具使用离线替身，定时任务传入固定时间。各节标题注明实跑了哪一侧。「源码」指顺着调用者、数据和出口核对。「已有记录」指此前平台试验，本次另核对留存包。E1–E8 是复现编号，不计入现有测试通过数。

### E1 长任务在第 32 步被截断（两套执行器实跑）

首问 `measure entries`，每轮只调用一次 `measure`，参数 `{"n":i}` 从 1 递增，调用号为 `c` 加序号，工具原样返回参数。读满 N 条后，下一轮只输出 `done`。调用号各不相同，无写入、无重复参数、无断流。

| 需要读取 | Kotlin：模型请求 / 实际工具 / 结局 | Rust：模型请求 / 实际工具 / 结局 |
|---|---|---|
| 31 条 | 32 / 31 / 完成 | 32 / 31 / 完成 |
| 32 条 | 33 / 32 / 完成 | 32 / 31 / 失败，无续接步骤 |
| 40 条 | 41 / 40 / 完成 | 32 / 31 / 失败，无续接步骤 |

Rust 窗口 1,048,576 字节、预留 128，第 32 步内核请求序列化后只有 4,590 字节。模型此时给出最终文字可完成，仍要工具就报 `Budget`，第 32 次工具根本没执行。定位：[原版循环](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/runtime/src/main/kotlin/com/henry/dalapp/agent/AgentRunner.kt#L621)、[候选上限](../../native/kernel/src/chat/runner.rs#L12)与[判停位置](../../native/kernel/src/chat/runner.rs#L541)。返工 K4。

### E2 长聊漏掉旧约定，还会过早拒绝请求（候选实跑）

每组新建同样的私聊，预留 128 字节，不置顶。首问（`\n` 表示换行）`FORMAT\nRULE_SECOND_171\n` 后接 260 个 `x`，首答 `REPLY_FIRST_839`。第二问 `recent`，答 `REPLY_LATEST_228`。第三问 `recall ` 后接若干 `y`。直接检查第三次生成前模型收到的请求。

| 窗口 / y 数 | 实际结果 |
|---|---|
| 4096 / 410 | 原约定、首答、最近答复都在。 |
| 1024 / 410 | 被压缩部分只剩 `FORMAT\n`。约定第二行和首答均不在请求中，最近答复仍在。原问和首答各能从历史搜到 1 次。 |
| 1024 / 580 | 直接报 `Budget`，模型操作数 0。去掉首轮的对照能回答。保留原历史，手动保留最近一轮、将较早一轮归纳为 `FORMAT RULE_SECOND_171 REPLY_FIRST_839` 后，同一问题一次完成。 |

[自动摘要](../../native/kernel/src/chat/context.rs#L101)只取用户首行前 80 字符；[预算检查](../../native/kernel/src/chat/context.rs#L246)从旧向新走，读到第一条较大的旧记录时就可能返回，来不及看到真正要保留的最新轮。手动摘要仅作对照，不要求主人替系统整理历史。返工 K3。

### E3 在执行中切换成功，旧窗口发送时换了实际模型（候选宿主接口实跑）

同一临时家、同一位助手，服务 `svc` 第 1 版有 `alpha`、`beta` 两个模型。用同一 `Resident.exchange` 模拟两个窗口的调用顺序，在模型替身处暂停并记录实际目标。

1. 在私聊选 `beta`，选择修订变为 1，选择本身没有发消息。第一问正常答复。
2. 第二问送达 `beta` 后暂不返回。另一入口以选择修订 1 改选 `alpha`，返回成功、修订 2。放行原答复，第二问状态变成 `Changed`。
3. 窗口 A 读到 `alpha`，窗口 B 改选 `beta` 成功、修订 3。A 不刷新直接提交新问题。请求被接收，实际调用 `beta`。相同请求号、相同正文重投仍返回原运行，这一点要保留。

[原手机换模型](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/data/src/main/kotlin/com/henry/dalapp/storage/DalappRepository.kt#L1034)与[新问题入库](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/data/src/main/kotlin/com/henry/dalapp/storage/DalappRepository.kt#L680)、[原宿主选模型](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/server/src/main/kotlin/com/henry/dalapp/server/AssistantLane.kt#L453)与[发问](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/server/src/main/kotlin/com/henry/dalapp/server/AssistantLane.kt#L656)会核对忙碌和所见设置。候选[选模型](../../native/kernel/src/chat/services.rs#L190)核修订但不查忙；[新问题](../../native/resident/src/api.rs#L101)只带目标、请求号、文字和文件基版，[接单](../../native/kernel/src/work.rs#L334)先去重再读当前配置。手机[禁用按钮](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/native/mobile/android/kotlin/Conversation.kt#L200)管不到另一个入口。代价是中断有效工作，或把正文发给主人在此窗口没选的模型。返工 K1。

### E4 配置存在，普通启动找不到可用服务（候选宿主实跑）

沿用 E3 的配置，分别打开同一临时家。先用 `register_service` 登记服务资料，不写凭据。

| 打开方式 | 可选服务 | 选模型 / 新消息 |
|---|---|---|
| 默认 `Ports::default()` | 0 | 选择和发送均返回 `missing`。 |
| 仅在测试中装入相同服务、相同修订的请求通道 | 1 | 可以选 `beta`，可以答复。 |
| 停机后按默认方式重开 | 0 | 历史选择仍是 `beta`，新消息返回 `missing`。 |

[默认通道](../../native/resident/src/lib.rs#L46)为空，[服务列表](../../native/resident/src/api.rs#L415)按本次进程实际能调用的服务及版本过滤。[手机](../../native/mobile/src/lib.rs#L233)、[电脑与 VPS](../../native/host/src/main.rs#L58)的普通入口都走这套默认值（入口据源码）。隔离包故意离线。接产品时要接通真实配置的装配流程，不能删过滤条件让列表看起来有模型，也不让主人多做一次“绑定”。返工 S1。

### E5 原版提醒覆盖了工具的业务字段（Kotlin 执行器实跑）

合成一个只读 `measure` 工具，连续三次以相同参数成功返回 `{"reminder":"KEEP_ONE","dalappReminder":"KEEP_TWO","data":900}`。核对第四个 `LlmChatRequest` 的最后一条工具消息：`reminder` 与 `data` 保留，`dalappReminder` 被重复调用提示覆盖。原始回执中 `KEEP_TWO` 仍在。

[原版注入提醒](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/runtime/src/main/kotlin/com/henry/dalapp/agent/ToolLoopFeedback.kt#L40)遇到第一个同名字段便改用第二个名字，[下一次生成](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/runtime/src/main/kotlin/com/henry/dalapp/agent/AgentRunner.kt#L509)读到的工具事实随之改变。这个反例说明为什么要保留提醒又改进传递方式。返工 K4。

### E6 写进了记忆，首问却没带助手身份和目录（候选宿主实跑）

新建名为 `ASSISTANT_K71` 的助手，选 `beta`，保存私有记忆 `FORMAT_K83`，正文 `RULE_OF_MEMORY`。首次发送 `now`，在模型适配器入口截取完整的 [Request](../../native/kernel/src/chat/mod.rs#L60)：

- `messages` 只有 `User("now")`，整个请求没有助手名或这条记忆的标题。
- 此配置下列出的工具为 `memory_save`、`memory_search`、`release_reply`、`delegation_status`。能主动搜记忆，和每次都能看见自己的身份、获准的目录，是两件事。

[手机](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/feature/chat/src/main/kotlin/com/henry/dalapp/feature/chat/LocalChat.kt#L1003)与[原宿主](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/server/src/main/kotlin/com/henry/dalapp/server/ServerTurn.kt#L226)把资料、目录、工作区和技能送进[统一系统提示](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/runtime/src/main/kotlin/com/henry/dalapp/agent/DalappPrompts.kt#L87)。候选[拼请求](../../native/kernel/src/chat/runner.rs#L215)缺少这一层。返工 K2，目录和工具的内容归 K6。

### E7 迟到一次，下次执行时间也被推迟（两套调度计算实跑）

以 UTC 1970-01-01 00:00 为首期，每 15 分钟执行，第一次到 00:07 才领取。用固定时间 420,000 毫秒调用两套实现，无需等待真实闹钟。

| 输入 | Kotlin `TaskTiming.nextAfter` | Rust `schedule / claim_due` |
|---|---|---|
| 迟 7 分钟领取 | 下次 00:15（900,000） | 下次 00:22（1,320,000） |
| 将间隔设为 1 分钟 | 拒绝 | 内核接受 |

[原版](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/model/src/main/kotlin/com/henry/dalapp/tasks/TaskTiming.kt#L19)从计划起点推算，[原宿主](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/server/src/main/kotlin/com/henry/dalapp/server/ServerStore.kt#L563)也按该日历推进；[候选](../../native/kernel/src/channels/tasks.rs#L283)用实际领取时间加间隔。重复领取同一期返回相同运行、`fresh=false`，去重要保留。返工 K8。

### E8 留存产物与工具链（本机实物核对）

- [Android 留存包及摘要](../../native/mobile/EVIDENCE.md#L26)：重算未签名 APK 的 SHA-256 和长度，均与记录相符。直接列 ZIP 条目，只有 `arm64-v8a`、`x86_64` 两种原生库；`assets/dalapp-host-linux/` 下 0 项。
- [Windows 镜像摘要](../../native/host/package/README.md#L46)：两个留存目录的 EXE 摘要一致，符合记录。镜像自检和安装程序各有自己的交付物。
- 本机当前 Rust 已安装目标仅 `aarch64-linux-android`、`x86_64-linux-android`、`x86_64-pc-windows-msvc`。缺 32 位 Android 双目标与 Linux GNU 双目标。返工 A5、W1、L1。

## P2 返工单

**终态分工。** 以[业务归属与移交](ARCHITECTURE.md#业务归属与移交)和[各模块职责](ARCHITECTURE.md#模块边界)为准。下列编号是派工建议，范围按[施工计划 2A–2D](IMPLEMENTATION_PLAN.md#p2-按完整功能移交)。

### K1 · 2A 私聊与接单｜修复 E3，用户决定用哪个模型

- **改哪里：** [选择、发送入口](../../native/resident/src/api.rs)和内核接单事务。按[决策 #248](DECISIONS.md#248-每位助手在自己的私聊圆环里选模型2026-12-29)，新好友不带模型；点原私聊圆环只改该助手，保留历史和其他资料。区分用户更换模型与服务被撤销，不能因“正在运行”阻止撤权。
- **交付条件：** 重做 E3：忙时不改，原回答正常完成；空闲时切换只生效一次。旧界面发新问题时核对所见模型、服务版本、执行设置与有关历史，变了就保留草稿、显示当前选择，等主人再发，模型调用数为零。已经接收的同号同内容先查原回执，不能因为换模型而重做；同号改内容拒绝。原选择失效时提供重新选择入口，绝不暗换。

### K2 · 2A 请求组装｜修复 E6，让助手知道自己是谁

- **改哪里：** 把 E6 原版各入口的系统信息接入共用请求和各协议的实际输出。分别核对姓名、人设、交流方式、用户资料、本机位置、获准的私有与共享目录、当前工作区、可用技能、群聊和受托任务特有规则。[原模型设置](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/model/src/main/kotlin/com/henry/dalapp/agent/AgentContracts.kt#L116)还含上下文、输出上限、视觉、推理档位和温度等；[候选预设](../../native/kernel/src/chat/services.rs#L8)只有名称、字节窗口、预留量、工具和推理开关。逐个追到实际请求和用量回显，不把字节当成厂商 token。
- **交付条件：** 对照首问、改名后追问、同名助手、关闭工具、撤共享、换工作区、改推理强度。检查真实发出的请求中有正确身份和可用目录，有工具权限时能按需读取约定；不把整份私有正文塞进目录，不带入别人资料、未获准工具或密钥。最终回答与记录能追到本次使用的模型和用量来源。

### K3 · 2A 长聊｜修复 E2，保住旧约定与最新进展

- **改哪里：** 对照[原版归纳、分段与预算复算](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/runtime/src/main/kotlin/com/henry/dalapp/agent/ContextCompactor.kt#L117)，把自动摘要从首行摘抄恢复为有内容的归纳，覆盖用户后文、助手结论、关键工具结果、未完成目标。先确定必须保留的当前工作、置顶和最近轮次，再为可压缩前缀腾空间。[候选手动预览与应用](../../native/kernel/src/chat/context.rs#L127)已有内核方法，需经宿主交给主人，区分预览、确认与历史变化。
- **交付条件：** E2 两个短窗口样本在有效预算内带着约定、旧结论、近答完成，原历史能查。多次压缩、跨工具批次、编辑后回退、手动确认时另一端变更历史分别核对。真实超限或摘要失败能说明怎么处理，不替换有效摘要、不遗失原文、不在未确认时重复计费。

### K4 · 2A 执行循环｜修复 E1，同时消除原版 E5

**缺口和改法：**

1. **长任务与提醒。** 消除按固定轮数截停的退步，不把 32 改成另一个常数。按[原规则](DECISIONS.md#61-本机助手工具循环2026-12-17)区分正常推进、重复成功和连续同错。保留同参成功第 3、5、8 次及连续同错的提醒；提示与业务返回分开传递，不能再覆盖字段、污染回执或生成虚假用户消息。停止、权限失效、预算确实不足仍应生效。
2. **并行与顺序。** [原版按工具资格和顺序分组](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/runtime/src/main/kotlin/com/henry/dalapp/agent/AgentRunner.kt#L533)，[候选逐个执行](../../native/kernel/src/chat/runner.rs#L454)。恢复独立只读、无需审批的并行；同一顺序组、写操作、审批、交付不得抢跑。按调用顺序配对结果，慢请求和取消不能留下在后台继续写的命令。
3. **计划和交付。** 补齐[本轮计划](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/runtime/src/main/kotlin/com/henry/dalapp/agent/TaskPlanTool.kt#L7)与[交付前核对](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/runtime/src/main/kotlin/com/henry/dalapp/agent/AgentRunner.kt#L568)：目标、判断完成的条件、证据、等待或交还原因要能跨中断核对。已核对后又改成果，必须重验。定时 `task_report`、批准 `release_reply`、[助手组织最终答复](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/runtime/src/main/kotlin/com/henry/dalapp/agent/DeliverResponseTools.kt#L9)各有职责，互不替代。

**交付条件：** E1 三档均完成且无重复工具；E5 两个业务字段和提醒都能被模型分别读到，原回执逐字不变。再让两个独立只读操作逆序完成、同批夹入写入、核对后又修改、审批中停止、命令未确认、等委托回传。核对记录、可恢复位置及主人最终收到的文件；不能用一句“做完了”提前结束。

### K5 · 2A 模型与历史｜保住正常重试，分清继续、重答与结果不明

- **现状：** [原请求和模型发现](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/llm/src/main/kotlin/com/henry/dalapp/agent/DirectLlmClient.kt#L45)含 OpenAI Chat / Responses、Anthropic、Google / Vertex。[候选协议分发](../../native/resident/src/stream.rs#L17)有前三种及可选 Gemini，也有[清单解析](../../native/adapters/src/openai/service.rs#L72)。要逐一补齐从服务发现、分页、认证方式到实际请求、思考和工具回放、用量与停止原因的链路，含 Google 和 Vertex 各自的配置。
- **行为差异：** [原版单步重试](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/runtime/src/main/kotlin/com/henry/dalapp/agent/ModelRetry.kt#L49)对可重试失败最多重试 3 次，限制等待并提示，另有格式纠正和[中断续接](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/runtime/src/main/kotlin/com/henry/dalapp/agent/ReplyContinuation.kt#L34)。候选[在格式失败时重置后再试一次](../../native/kernel/src/chat/runner.rs#L429)，另有[提问替换与模型续接](../../native/kernel/src/chat/question.rs)。把明确未受理、可纠正的完整拒绝、可续接中断、发出后回执不明分别处理。最后一种只核对，禁止自动再发。
- **交付条件：** 同一问题在首字前失败、工具后拒绝、流到一半掉线、主动停止、重启后分别回看和操作。可重试时只补失败的模型步骤，能取消等待，不重做工具、不新增用户提问；未确认草稿不进正式上下文。编辑和重答遵循 [#254](DECISIONS.md#254-私聊只留当前回答2026-12-29)。长历史分页、检索、删除再重开不串轮、不复活旧权限。
- **原页反例（A2 同验，代价：丢改字、丢付费进度、重复付费）**：先问天气得到北京的回答，再重答，多次查天气后分别停止、让工具失败、断流、杀进程；再做一轮先把问题改为指定城市。各自核对眼前气泡、工具明细、重开、搜索、下次实际请求和新导出；旧答以及被覆盖的问句均不可恢复，核对继续时工具调用次数不增。0.0.36 的[本机](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/data/src/test/kotlin/com/henry/dalapp/storage/ReplyVersionRepositoryTest.kt#L161)、[托管](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/server/src/test/kotlin/com/henry/dalapp/server/ServerChatHistoryTest.kt#L106)用例包含旧预期；以[当前记录导出](../../native/probe/tests/portable.rs)和[私聊中断](../../native/probe/tests/chat.rs)核对回执、隔离与防重。

### K6 · 2B 记忆、技能与工作区｜从“查到条目”做到“能用它完成工作”

- **现状：** 对照[原工具装配](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/environment/src/main/kotlin/com/henry/dalapp/env/AssistantTools.kt#L61)、[文件](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/environment/src/main/kotlin/com/henry/dalapp/env/WorkspaceTools.kt#L18)与[命令](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/environment/src/main/kotlin/com/henry/dalapp/env/CommandTools.kt#L14)。候选[资源层](../../native/kernel/src/resources/access.rs#L163)可创建、授权、搜索；[工具目录](../../native/kernel/src/resources/catalog.rs#L177)有私聊查找与修订已有条目、项目版本读写、登记操作等；[宿主入口](../../native/resident/src/api.rs#L717)只开放其中一部分。不能凭工具名称相似认定已移交。
- **要交：** 恢复私有与共享记忆分区、资料修改、技能新建/阅读/激活/更新与删除、历史工具；按入口决定能做什么。对照自有工作区、已授权项目与逐台授权的远程工作区，补齐目录分页、文件名匹配、内容搜索、局部修改、删除、附件引用、命令输入输出、等待与停止。版本留档与操作用户原项目分别验证。
- **完成条件：** 同名记忆和同名项目不串读，换项目不丢记忆；指定项目失效时不改投默认目录。拒绝后原件不变，批准后只改对应基版，命令中断可查实际结果。工具撤权后旧审批和旧检索结果不能带来新访问。

### K7 · 2B 服务工具与交付｜从工具目录走到原件

- **现状：** [候选目录](../../native/kernel/src/resources/catalog.rs#L213)有检索、生成、Office 与 MCP 接口，[本地 Office](../../native/resident/src/approvals.rs#L115)可走内置实现。当前[私聊专用核对](../../native/kernel/src/resources/tools.rs#L219)只接受合计不超过 64 KiB 的文字和文本文件；这是该核对入口的上限，别误作整个文件库的上限。
- **要交：** 按[跨宿主 B1–B3、C4–C5](ASSISTANT_PARITY.md#逐项核对)分别接 MCP 发现与调用、搜索和取回、看图与出图、语音和媒体、办公文档读取/编辑/预览。补齐大文件和非文本成品可准确辨认的核对及有序回复；保留完整文字可逐项检查。一次服务失败不拖垮其他服务，纯文本模型不做工具发现。
- **完成条件：** 无合法收件通道时不发起付费生成。预览、未确认输出和过期版本不能被交付。按[决策 #241](DECISIONS.md#241-转达工作统一回原私聊转达方只能提交2026-12-28)保留转达只可提交、原私聊分别批准写入与交付；空文件、同名替换、断点取件、撤回、再打开核对回执和字节。撤回只阻止继续取件，保留项目里本已写成的版本。

### K8 · 2C 调度｜修复 E7，按主人的日历和原计划执行

- **现状：** [原计划](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/model/src/main/kotlin/com/henry/dalapp/tasks/TaskSpec.kt#L6)独立保存任务类型、时区日历、指定模型和工作区等。候选[时间表](../../native/kernel/src/channels/tasks.rs#L30)是工作/检查、绝对首期和可选毫秒间隔。[内核](../../native/kernel/src/channels/tasks.rs#L221)有确认、立即执行、删除等，[宿主](../../native/resident/src/api.rs#L668)只接了部分；有[批次保存和挂起](../../native/kernel/src/channels/tasks/batches.rs#L267)方法，需从执行循环和系统窗口真正触发。
- **要交：** 按[决策 #84](DECISIONS.md#84-本机调度与前后台同权2026-12-19)恢复聊天和任务页创建、下次时间、查看记录、暂停、改期、立即执行、停止本次和删除；手机另保留无模型普通提醒和版本关注。任务沿用确认过的模型、工作区与权限，不随聊天改选，不扩大审批权。
- **完成条件：** E7 回到 00:15，拒绝低于 15 分钟的重复间隔。核对日、周、月、月底、夏令时、漏过多期、重复唤醒、暂停后立即执行。只有完整批次能安全让出并续接一次；检查失败不当作未命中，不清基线。通知能回到原任务。

### K9 · 2C 群聊、委托与通知｜补齐主人能控制的入口

- **现状：** [群管理与点名](../../native/kernel/src/channels/groups.rs#L195)、[委托撤销与跟进](../../native/kernel/src/channels/delegation.rs#L177)有内核能力；[宿主](../../native/resident/src/api.rs#L682)有建群、发帖、点名、查回传等，[执行器](../../native/resident/src/pump.rs#L83)会领跟进。补成员变动、查看成员工作、停止与删除、失败后核对补发、取消跟进与撤回委托的可达入口，先做好同家。
- **完成条件：** 群邀请已有助手；无点名不擅答，成员退出重入不能读回不该看的记录。私聊、成员工作和公开消息分开，附件只按原回执公开一次。取消跟进不停止接手方；重启不重派，失效通知和旧审批不再接单。按[跨宿主 A1–C5](ASSISTANT_PARITY.md#逐项核对)核身份、收件人、可见历史、撤权和删除结果。

### K10 · 2D 数据与退出｜每完成一项，同时交其退出路径

- [原版备份](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/data/src/main/kotlin/com/henry/dalapp/storage/DalappBackupManager.kt#L611)有按选择导出、密码和导入流程。[候选导出与重建](../../native/kernel/src/portable/mod.rs#L68)目前提供可读导出、明文样本和独立只读副本。逐项列出本轮新增资料、版本、附件和引用的去向，把可读导出、只读核对、产品备份与可写迁入分开交付。
- 加入一项能力就复跑[移除与只读重建](../../native/README.md#只读样本与移除演练)：保留原私聊、来源、文件版本和历史回执，不能恢复旧凭据、审批、自动执行或接续权。缺件、篡改、超限、写入中断要能核对，原家不变；仍被引用的项目不能强删。完整迁入与切换演练排在 P6。

## P3 返工单

**先接能完成工作的代码，再安排系统实跑。** 对应 P2 用例稳定后，按[#247](DECISIONS.md#247-三端串行恢复2026-12-28)逐端推进，依据[三个家独立运行](IMPLEMENTATION_PLAN.md#p3-让三个家独立运行)。以下为源码追踪结果，E4、E8 有独立实测。各端都要交一条从空白临时家开始的记录：正常启动 → 配置服务 → 原私聊选模型 → 完成 K1–K9 中适用的工作 → 停止、重开 → 查原记录、取原件、导出。离线测试只替换最外层传输，保留正常配置、启动和调用路径。

### S1 · 三端共用：接通配置到请求，解决 E4

- **目前断在启动。** 对照[原版保存服务、获取模型](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/feature/providers/src/main/kotlin/com/henry/dalapp/feature/providers/ProvidersViewModel.kt#L47)。候选手机[面板打开](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/native/mobile/android/src/com/henry/dalapp/mobile/MobileApplication.java#L97)传空通道，另有[特殊打开和登记资料](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/native/mobile/android/src/com/henry/dalapp/mobile/MobileApplication.java#L121)供[测试](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/native/mobile/tests/android/PanelJourneyTest.kt#L85)使用。Windows/Linux 的[普通启动、登记资料](../../native/host/src/main.rs#L58)与[指定本地模型启动](../../native/host/src/service.rs#L31)分开，后者只接选定的本机通道。
- **要交：** 宿主按本家已授权配置与版本，装入可用的服务、实际请求地址、协议、凭据和代理；配置增改删、停止重开、后台唤醒都走这条路。模型由主人在聊天中选。区分没配置、配置失效、暂时不可用和发送结果未知，告诉主人去哪处理。两项服务中一项失效，不应影响另一项。重跑 E4，普通重开可直接继续，撤销后旧配置不再能发出新请求。

### S2 · 三端共用：把可调用的资源交给同一个宿主

- **目前断在装配。** [默认外部资源接口](../../native/resident/src/lib.rs#L46)不可用；[命令测试](../../native/host/tests/process/approval.rs#L75)主动装入已登记操作。[工作区导入](../../native/host/src/workspace/mod.rs#L43)读快照并写入托管副本。K7 的本地 Office、内核记忆和版本库已能独立工作，保留。
- **要交：** 将 K6、K7 的资源登记、实际访问、审批、停止、撤权和回执接到每端日常启动路径。主人选“导入副本”和“在已授权项目里改原文件”要看到不同结果。覆盖同名、审批后目标被替换、工作中撤权、命令未确认退出。每家只有一个写入者，关闭窗口不丢工作，停宿主可收尾；设备缺的能力原地说明，不偷偷移到另一台。

### P3 历史迁移

K3、K5 与 A2 合批交付 [#255](DECISIONS.md#255-私聊长期保存原文分页全文检索大块内容-7-天精简2026-12-29)。按[数据归属](ARCHITECTURE.md#数据与升级)在 Rust 实现，沿原页走完以下旅程。

- **打开 → 上翻 → 搜索跳转 → 回到底部 → 发送（卡顿、内存耗尽）。** 复用[私聊游标](../../native/kernel/src/chat/history.rs#L274)，补目标前后定位和大消息按需读取。排除工作页循环取完所有页（当时路径 `../../native/mobile/product/src/data/kotlin/com/henry/dalapp/storage/WorkDesk.kt#L74`）及群聊同类路径。分别记录一天与十年样本的冷读、各操作用时、峰值内存和实际读入量；另测稀有词、常见词和无命中。
- **查出处 → 删除或撤权 → 重开、重建索引再查（泄露、旧文复活）。** 将[主人搜索](../../native/kernel/src/chat/history.rs#L294)与[助手搜索](../../native/kernel/src/resources/tools.rs#L875)的两处扫描改接同一索引，核对中文、代码标识符、不同助手与群成员可见范围。命中后复核权限、原文和位置；测试索引重建途中中断及并发删除。
- **多次压缩 → 整理记忆 → 核对未决操作 → 精简（不可逆丢失、重复执行）。** 改掉[单条摘要覆盖](../../native/kernel/src/chat/context.rs#L49)及[结束即清回放](../../native/kernel/src/chat/runner.rs#L441)。逐一缺少精简条件、恰好七天、结果未明均须原样保留；符合条件后核对首尾、原大小、精简时间、检索及工具提示，外部操作回执须完整。没有可核实的记忆整理进度就不精简。

### Android · 应用与系统入口

**隔离验证的可复用能力：** [独立 Application 持有 JNI 会话，面板读写意图](../../native/mobile/README.md#本机面板旅程)。保留原私聊[核对](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/native/mobile/android/kotlin/ReviewPanel.kt#L53)、[按回执取件](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/native/mobile/android/kotlin/PrivateReply.kt#L63)、[另存](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/native/mobile/android/kotlin/SaveAttachment.kt#L53)、[仅处理眼前这次工作](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/native/mobile/android/kotlin/WorkRecovery.kt#L23)，以及已接的本机听写、朗读、选文件和拍照。 复用其底层行为和测试样本，产品画面从下方 A2 指定的现版入口接入。

- **A1 请求通道。** [隔离包检查](../../native/mobile/android.ps1#L231)明确排除联网权限，继续保留。另在获准的产品接合路径接原代理、系统凭据和服务网络能力。现有[JNI 回调](../../native/mobile/src/model.rs#L21)按完整请求/响应各 8 MiB、10 秒等待，[Java](../../native/mobile/android/src/com/henry/dalapp/mobile/ModelBinding.java#L36)进程内单槽。恢复逐段显示、长响应、等待首字时停止、各助手独立运行；让慢请求和未退回的旧回调不能串到下一次工作。按 S1 覆盖冷开和[系统唤醒](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/native/mobile/android/src/com/henry/dalapp/mobile/MobileApplication.java#L381)。
- **A2 正式 Compose 入口。** 按[原版接合方案](#a2-原版接合方案)从现用 Android 页面改接业务。无可选模型时从原聊天能找到服务设置，设置完成原路返回。接推理和审批模式、草稿、流式思考和工具进展、Markdown、历史搜索、编辑、重答与继续、附件和交付、手动压缩，再接资料、记忆、技能、MCP、项目、群、委托、任务和备份。复用[同一提问操作](../../native/kernel/src/chat/question.rs)，不在页面重写内核。返回和切窗保留草稿、位置；过期操作提示回原聊天核对。
- **A3 浏览器工具。** [现有用例](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/native/mobile/tests/android/PanelScreenTest.kt#L571)直接调 [present](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/native/mobile/android/kotlin/ForegroundBrowser.kt#L38)。先让一次真实的隔离工作从工具发起，在原私聊展示离线页：后台时告诉主人回哪条聊天；前台可跳过、打开、关闭、交回。只有本人看见并主动交回才继续；失焦、撤权、停止或换窗后旧页面失效。再按 [BrowserTools](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/feature/chat/src/main/kotlin/com/henry/dalapp/feature/chat/browser/BrowserTools.kt#L22) 与 [BrowserHost](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/feature/chat/src/main/kotlin/com/henry/dalapp/feature/chat/browser/BrowserHost.kt#L141)接回标签、交互接管、登录、读页、操作、上传、WebView 与 JavaScript；[静态文件预览](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/native/mobile/android/kotlin/StaticPage.kt#L74)保持隔离。
- **A4 系统入口。** [现有 Worker](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/native/mobile/android/src/com/henry/dalapp/mobile/MobileWakeJob.java#L31)定期唤醒。按[原任务入口](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/app/src/main/kotlin/com/henry/dalapp/tasks/AndroidTasks.kt#L139)和 K8 接日历到期、改期撤销、安全让出与继续；接回前台长工作、通知定位、快捷回复、面板和异地接单的本机入口。锁屏、停止、进程回收和通知重复投递不重领。补应用内录音与消息附件、相机和文件授权。听写只生成草稿，朗读只读已完成答复，拍照保存副本不自动发消息。
- **A5 发行构建。** 按[决定 #303](DECISIONS.md#303-安卓仅支持-64-位2026-12-30)核对正式包与候选包内的架构，缺目标或混入表外原生库都不通过。接正式混淆压缩配置后核对 JNI 入口、原生库、权限和启动。带 Linux 双包的部分与 L1 共交。

#### A2 原版接合方案

**状态：按[#247](DECISIONS.md#247-三端串行恢复2026-12-28)接合原产品入口，进展见[当前交接](STATUS.md#当前交接)。** 先核对[逐模块处置](ARCHITECTURE_AUDIT.md#逐模块处置)、[手机入口与返回](MOBILE_UX.md#功能入口与返回)、[屏幕和手势](MOBILE_UX.md#屏幕和手势)、[视觉与无障碍](MOBILE_UX.md#统一视觉和无障碍)与[决定 #246](DECISIONS.md#246-保留现有安卓版页面停止扩建平行界面2026-12-28)。以现版实现为功能底线；[设计规范草案](DESIGN_SYSTEM.md)仍待评审。

**开工先看改动落点。** 从[原导航](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/app/src/main/kotlin/com/henry/dalapp/MainActivity.kt#L467)追到实际页面和回调，按[业务归属与移交](ARCHITECTURE.md#业务归属与移交)标出本批由哪个 Rust 用例接替哪段 Kotlin 业务，再写代码。若首步是新建同用途页面、另配主题、把多个原操作并成简表，或直接从测试调用接口代替原入口，退回方案。下列路径在同一批内连起来检查，不按按钮逐次整包回归。

| 主人在手机上做什么 | 保留的实际入口 | 接合位置与不能退步的结果 |
|---|---|---|
| 从消息或通讯录进小林私聊，在草稿里留有附件时打开模型服务 | [原应用主题](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/app/src/main/kotlin/com/henry/dalapp/MainActivity.kt#L162)、[原私聊](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/app/src/main/kotlin/com/henry/dalapp/MainActivity.kt#L963)、[带助手身份的设置入口](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/app/src/main/kotlin/com/henry/dalapp/MainActivity.kt#L994) | 保留原导航、主题偏好、编辑器、阅读位置与附件；返回同一助手。从「我」进入只管理服务，按原路返回。 |
| 从私聊圆环选模型、调整思考，或进服务编辑器只保存或保存并选用 | [PresetsScreen](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/feature/providers/src/main/kotlin/com/henry/dalapp/feature/providers/PresetsScreen.kt#L99)、[服务详情](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/feature/providers/src/main/kotlin/com/henry/dalapp/feature/providers/ProviderDetailScreen.kt#L71)、[逐模型编辑](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/feature/providers/src/main/kotlin/com/henry/dalapp/feature/providers/ProviderModelEditors.kt#L144) | [私聊圆环](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/feature/chat/src/main/kotlin/com/henry/dalapp/feature/chat/ChatScreen.kt#L546)和[服务回调](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/app/src/main/kotlin/com/henry/dalapp/MainActivity.kt#L707)共用[原版隔离装配](../../native/mobile/README.md#原版应用入口)的读取、发现、保存、删除和选用；保留设备状态与 ownerId。只保存不代选；选用不发消息。区分保存失败与保存成功但选用失败，显示实际生效项，保留未完成的编辑。 |
| 按旧约定出长周报，中途停止、切窗或收不到回执 | [ChatScreen](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/feature/chat/src/main/kotlin/com/henry/dalapp/feature/chat/ChatScreen.kt#L143)、[LocalChat](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/feature/chat/src/main/kotlin/com/henry/dalapp/feature/chat/LocalChat.kt#L191) | 保留模型、思考和权限选择、用量、输入、流式思考与工具进展、Markdown、搜索、编辑、重答与继续、压缩。先拆开页面用到的状态和动作，再把接单和执行交给[同一个宿主](../../native/resident/src/api.rs#L691)。旧选择不派发，提示核对且留草稿；结果不明回原操作核对，不重发。 |
| 比对周报新旧内容，同意写入，再决定是否发到这条私聊，重开取原件 | [原审批卡](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/feature/chat/src/main/kotlin/com/henry/dalapp/feature/chat/ChatScreen.kt#L914)、[原审批回调](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/app/src/main/kotlin/com/henry/dalapp/MainActivity.kt#L975) | 对接[按操作核对与分别批准](../../native/resident/src/api.rs#L883)，保留原审批内容与操作。核对目标、版本和完整成品；读失败可拒绝或返回。拒绝交付不撤销写入；同意后按原回执取件。 |
| 打开原任务中心查看计划与单次日志，切聊天模型、停用原服务再恢复 | [原任务导航](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/app/src/main/kotlin/com/henry/dalapp/MainActivity.kt#L603)、[TaskCenterScreen](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/feature/chat/src/main/kotlin/com/henry/dalapp/feature/chat/TaskCenterScreen.kt#L85) | 沿用进行中、计划、历史与原编辑器，接 TaskController 背后的[调度与记录](../../native/resident/src/api.rs#L1040)。聊天改选不改计划；缺模型或工作区时指明缺项，主人明确重选后才变更。[候选计划结构](../../native/kernel/src/channels/tasks.rs#L35)缺独立工作区字段，归 K8 补齐。 |

**接原页的对照条件（当前证据见[原版应用入口](../../native/mobile/EVIDENCE.md#原版应用入口)）。**

- [模型资料](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/model/src/main/kotlin/com/henry/dalapp/agent/AgentContracts.kt#L62)分开保存服务标识和名称、模型记录 ID、请求模型 ID 和显示别名。[候选预设](../../native/kernel/src/chat/services.rs#L97)需按服务和记录识别模型。按同名不同服务、只改别名、重开后再选复核：不得串选、丢别名，或把别名发给服务。保留逐模型输出上限、温度、能力与六档思考设置，不套用首项参数。
- [原列表认证](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/model/src/main/kotlin/com/henry/dalapp/agent/AgentContracts.kt#L32)独立于生成；[候选列表](../../native/resident/src/connect.rs#L266)和[生成](../../native/resident/src/connect.rs#L212)分开配置认证。用内存响应核对两种请求分别采用的协议和认证方式，改列表选项不得改正常聊天请求。
- [原上下文预算](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/runtime/src/main/kotlin/com/henry/dalapp/agent/ContextBudget.kt#L16)按 token 计，[候选预算](../../native/kernel/src/chat/services.rs#L97)按请求实际大小计算。不能把 128K 直接改作字节数。用同一份中文长报告、英文和工具回执核对压缩时机、实际请求及用量显示；缺失的能力由内核补齐，界面不另算一套。

**装配与移交。** 执行[安卓重构终态](ANDROID_END_STATE.md)，按[仓库施工纪律](../../AGENTS.md#安卓重构施工纪律)开工和交接。独立应用身份、临时家与内存传输；不启动正式 Application 或初始化真实库。

按[每张返工单交回什么](#每张返工单交回什么)逐项交原版、返工前、返工后的同场景证据：页面来源与返回路径、同一操作前后画面、实际请求与重开结果。视觉对照按[手机验收办法](MOBILE_UX.md#验收办法)核对，明确区分源码、主机渲染和真机。跨助手误发、丢草稿、丢原件、重复扣费按风险定点回归。无原页面证据记待核对；独立面板的截图和通过数只算联调。

### Windows · 无窗口宿主

**沿用：** [独立镜像](../../native/host/package/README.md#本机复验记录)已在现有开发机普通用户环境跑过真实管道、第二写者拒绝、中文联系人和文件导入、停机、重开、原件导出。现有产物只有宿主 EXE。

- **W1 安装与生命周期。** 参照[原安装交付](WINDOWS_DESIGN.md#验收)补新宿主的安装、每用户登录自启、手动再启动时定位已运行的同一家、显式停机和卸载保留数据。用已安装的那份程序走完整流程，不能用开发目录启动代替。窗口、托盘、更新按后续分期。
- **W2 工作执行。** 将 S1、S2 接到[本机管道](../../native/host/src/local/windows.rs#L206)、[按用户保护的凭据](../../native/host/src/local/windows/security.rs#L344)、[项目路径](../../native/host/src/workspace/windows.rs)和[进程树](../../native/host/src/process/windows.rs#L90)。从聊天实际发起查看、修改、启动命令、取消和超时。保留对进程树每个已捕获成员退出的核对，不能只看首进程退出。停止结果不明不释放为已完成，不重发。
- **W3 后台独立运行。** 关闭控制入口后定时任务、审批待办和工作记录仍归宿主；重新连接回原助手。异常中止后重开能分出中断、已完成和待核对，停机导出可读。用受控本机入口先走完这些路径，不引入第二份桌面业务逻辑。

### Linux / VPS · 同一宿主与手机供包

**沿用：** [既有演练](../../native/distribution/README.md#实测与缺口)覆盖供包规则、模拟升级中断、撤权、卸载保留数据和用户服务模板静态检查。旧 APK 中的 JVM 宿主与两份 Go 转发程序不能充当新宿主。

- **L1 构建与入包。** 先补[离线输入](../../native/distribution/README.md#离线输入2026-12-28)：依赖快照、两种 GNU 标准库、C 编译器和归档工具。用[双目标构建](../../native/distribution/build_linux.py#L138)产出 Linux amd64、arm64 真实宿主，核对运行依赖。由[同一清单](../../native/distribution/release.py)驱动 APK 入包、手机读回、架构选择和字节核对；[手机校验入口](../../native/mobile/android/src/com/henry/dalapp/mobile/AndroidLinuxPackages.java#L13)要拿到真实双包及独立可信的清单摘要。
- **L2 平台接合。** 将 S1、S2、[用户服务模板](../../native/distribution/dalapp-host.service.in#L9)、[私有目录与套接字](../../native/host/src/local/linux.rs#L53)、[用户身份](../../native/host/src/local/linux.rs#L149)、[文件边界](../../native/host/src/workspace/linux.rs#L20)、[进程组](../../native/host/src/process/linux.rs#L17)接成可启动、停止、重启和导出的服务。核实重复启动、旧套接字、跨用户、文件替换、命令后代与超时收尾。
- **L3 安装与受限入口。** 按[现有手机安装流程](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/environment/src/main/kotlin/com/henry/dalapp/env/DalappSshHost.kt#L156)补识别目标、上传已核包、暂存、停旧写者、切换候选、业务探活与原家确认。接回[受限桥](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/server/bridge/main.go#L45)及授权更新，不能把本机所有者接口交给受限入口。中断后先核对哪一版在写、原家是否一致，再决定能否继续；撤权立即生效，卸载保留数据。现有[演练程序](../../native/distribution/rehearsal.py)只处理样本，部署另须授权。

## 平台实跑与分期

**以下单列，需另获相应环境和操作授权。** 代码任务按上一节分，设备、系统或部署条件不能代替代码任务，现有离线通过数也不能消除平台缺口。

| 平台 | 必须交回的系统证据 |
|---|---|
| Android | 目标系统加载实际 APK，离开 VPS 和 DSH 仍可工作；冷启、系统密钥失效、锁屏、强停与进程回收、系统唤醒、通知与快捷回复、前后台切换、浏览器真实绘制和接管。用系统提供器测另存取消、返回失焦、缺写权、中途撤销、部分写入后的提示与重选；核对录音、朗读、相机和文件原字节。按 ABI 分列构建、安装、实际运行。 |
| Windows | 干净普通用户系统无开发环境安装 → 重启登录 → 手动再开，仍是一个写者。另测跨账户、断电后恢复、目录联接/硬链接/替换、真实进程树停止、停机导出。对应 [W02、W04–W08](WINDOWS_DESIGN.md#验收) 可独立验证的宿主部分。 |
| Linux | 两种架构逐一记录编译、目标系统加载和用户服务实跑结果；从管理手机安装、探活、升级中断、旧实例仍在、受限凭据更新和卸载保留数据。按 W01 核身份、助手、任务和历史；跨设备与正式迁入另验。 |

**P3 退出条件：** 三端分别通过普通入口走完共享业务，能独立工作、停机、重开和导出。对照表逐项标出改进或有依据的持平；存在退步、缺入口、缺实跑证据的项目保持未完成。

**P4、P5、P6 均未开始。** 按[施工顺序](IMPLEMENTATION_PLAN.md#施工顺序)，P4 接自有配对、配置和共享记忆同步、跨端工作/抢批/撤权、受邀端与跨家委托（含 W03 等跨端部分）；P5 接统一网页、Tauri 窗口、扫码和更新的完整旅程（含 W09）；P6 做迁入与退场演练，实际切换另行决定。DSH 独立入口与退场条件按 P7 处理。

## 复验与交付

### 先核对拿到的是哪份代码

按开头的 HEAD 取原版；另需工作区的 `native/`、这份文档和所引用的本轮开发资料。候选核查时共 **205 个文件**，内容指纹 `1838435915646371AC7ACDE33A367C9563A42AABC74247550AA09F0AEF89F0D4`。在仓库根目录用 PowerShell 7.1 或更高版本复算（含未跟踪、排除忽略项，按原始字节计算，换行转换也会改变结果）：

```powershell
[string[]]$snapPaths=git -c core.quotePath=false --no-optional-locks ls-files -co --exclude-standard -- native
[Array]::Sort($snapPaths,[StringComparer]::Ordinal)
$digests=foreach($docItem in $snapPaths){$docItem+' '+(Get-FileHash -Algorithm SHA256 -LiteralPath $docItem).Hash}
$sourceBytes=[Text.Encoding]::UTF8.GetBytes(($digests -join [char]10))
[pscustomobject]@{nativeFiles=$snapPaths.Length; nativeHash=[Convert]::ToHexString([Security.Cryptography.SHA256]::HashData($sourceBytes))} | Format-List
```

不一致时先记录文件差异与接手版本，再复跑反例。不要用提交、覆盖或回退工作区的方式“对齐”。

### 本次复核的范围

- **原版：60/60。** 本机 JBR 21、Kotlin 2.4.21、JVM 17 目标，取 `core/model`、`core/llm`、`core/runtime` 源码和本地依赖直接编译。JUnit 4 运行 `ToolLoopFeedbackTest`、`AgentRunnerTaskGoalTest`、`AgentRunnerContractTest`、`ContextBudgetTest`、`MemoryContextTest`、`SummaryRequestTest`。
- **候选：61/61。** Rust 1.101.0，`channels` 19、`chat` 7、`portable` 9、`resources` 16、`lifecycle` 10。仓库根目录、离线依赖齐备时：

```powershell
$env:RUSTUP_AUTO_INSTALL = '0'
$env:CARGO_NET_OFFLINE = 'true'
cargo test --release --locked --offline --manifest-path native/Cargo.toml -p dalapp-probe -p dalapp-resident --test chat --test channels --test resources --test portable --test lifecycle -- --test-threads=2
```

- **专项反例另跑。** E1、E5 在 Kotlin 用 `LlmAdapter` 与 `AgentTool` 记录请求和调用次数；E1、E2 在 Rust 用 `Home::converse`，`ChatModel::generate` 记录序列化前请求，E1 另接 `Tools`。Rust 预设开启工具和推理，固定服务 `svc` 修订 1，E1、E2 选 `alpha`；E3、E4、E6 共用一个临时家按 E4 的三种打开方式先后核对，窗口 65,536、预留 128。E7 直接算日历和领取。反例由临时程序驱动，复跑时按[现场复现](#现场复现)控制输入、顺序与停顿点，不依赖本机临时文件；上面的套件命令不会自动运行反例。
- **此前记录，勿与本轮相加。** [Rust 全工作区](../../native/README.md#windows-离线工作区检查)格式、Clippy 与 145 项通过、2 项忽略；[JNI 两组探针与 Android 30 项主机测试](../../native/mobile/EVIDENCE.md#L22)。这些检查与上面的退步同时成立。

### 每张返工单交回什么

1. **开工前：** 谁在哪个入口要做什么，正常和失败时看到什么；原版正确行为、原版缺陷、候选退步和出错代价。注明功能所有者、唯一事实来源、注册入口、依赖、临时态与必须跨重启的事实、需支持的数据、删除路径和最少必要测试。大改先给方案。
2. **改后：** 同一输入的原版、返工前、返工后三列证据。按需要交脱敏请求、工具次数和顺序、回执、原文件摘要、重启和撤权结果；先让反例在有问题的版本上失败，再验证修复。标明实际运行平台与使用的替身。
3. **负责人判定：** 逐项记「退步 / 恢复原能力 / 有依据地持平 / 改进 / 大幅改进 / 待核对」。写清用户具体得到什么、剩余缺口和复核入口；恢复后继续查原版能改善的地方。按 #242 决定该项能否移交，禁止用通过总数、文件数或粗算百分比代替。
