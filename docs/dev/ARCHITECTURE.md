# 架构

本文描述当前开发工作区，不是已发布 APK 的功能清单。发布和验证范围见[进度记录](STATUS.md)，后续方向见[蓝图](BLUEPRINT.md)。

## 通讯导航与消息投影（2026-12-23）

- [导航栈](../../app/src/main/kotlin/com/henry/dalapp/ui/navigation/Routes.kt)以消息为根。手机助手 ID、`group:<groupId>`、`host:<serverId>:<assistantId>` 贯穿聊天和子页；任务日志另有路由。三个首页的列表位置保留在设备切换层之外，不靠隐藏聊天窗口维持。系统分享由 Activity 作用域的 `SystemEntryCoordinator` 持有，工作区导入按入口 ID 先交接再执行；回执只负责展示。`PendingLinks` 串行处理通知，切换设备前复用聊天网页退出和 DSH 页面替换确认。DSH 仍是[独立网页](DSH_REMOTE.md#现行入口与边界)。
- [消息页](../../app/src/main/kotlin/com/henry/dalapp/ui/screens/Inbox.kt)合并[手机主对话投影](../../core/data/src/main/kotlin/com/henry/dalapp/storage/ConversationPreviews.kt)、手机持有的群公开事件和[VPS 名单投影](../../server/src/main/kotlin/com/henry/dalapp/server/ServerChatPreviews.kt)。`ChatPreview` 带正式消息编号、时间、类型、截短原文、来信数及最后来信编号。私聊按批次匹配成功回执，生成图音只取类型，显式交付文件只取文件名。草稿、活动、审批、任务回执分列，不修改聊天记录；`HostTaskReceipt.startedAt` 是开始时间。
- [本机展示库](../../core/data/src/main/kotlin/com/henry/dalapp/storage/ChatPresentationStore.kt)与聊天记录、全局资料和人物资料分离。偏好、已读游标、头像及昵称放在手机非备份目录。删除只按确认的归属回收；VPS 名单未核实不能用来推断删除。恢复历史时业务库同事务登记 `pending_chat_resets`，写展示库成功才确认，失败在下次打开或手动重试时重放。不保存第二份正文或通用已读事件流。判定见[决策 #164](DECISIONS.md#164-消息按身份进入按可见记录计读2026-12-23)。
- `ChatDock` 先为编辑器和发送键分配空间，再显示可滚动的审批和提示。三种聊天复用 `ComposerFrame`；消息正文仍归各自的编辑器，输入法选区和展开状态只留在当前界面。

## 手机浏览器与命令执行（2026-12-22）

- 手机助手在交互式私聊和群聊中由 `LocalChat` 注册 `BrowserTools`。普通网页正文仍走轻量 HTTP 工具；需页面布局时，`BrowserHost` 将按指定像素测量的 WebView 挂在当前聊天窗口。私聊按助手、群聊按群挂载；同群成员的页面和站点授权仍按执行者隔离。群详情和上下文面板留在同一窗口内；离开窗口、停止、结束或渲染进程退出时关闭相应页面。图像、PDF 和下载文件进入 `WorkspaceImageSnapshot` 的待认领集合，回执入库后由已有附件机制持有。网页操作见[手机使用路径](MOBILE_UX.md#手机助手浏览器)。
- 生成媒体仅在存储首次打开、任务启动前回收。`AttachmentCleanup` 在写锁内对照消息（含群组、任务与接手记录）、回复版本、草稿和委托卡片，只删除附件目录内符合生成器命名规则且无引用的普通文件，不跟随符号链接。无法核对则保留，删除失败下次冷启动再试。
- `BrowserTabs` 以助手、轮次和页面 ID 查找当前存活的页面；工具不再保留第二份 WebView 引用。`BrowserPageTarget` 绑定页面 ID、导航修订、接管代次和完整地址，预览与回执只用脱敏地址；需批准的在线 DOM 动作在执行脚本内再次核对地址。接管前后的跨站阻断计数差只归本次交还。仅显式打开成功后可留页；单次 `browser_read` / `browser_capture`、打开失败和取消走同一释放路径。关闭先撤掉索引，再取消页面操作、接管、文件选择与网络，移除并销毁视图。不保存视图层级或标签页恢复清单。
- `BrowserProfiles` 持有[手机共享登录与站点权限](DECISIONS.md#150-手机共享登录与任务页面回收2026-12-22)，`BrowserRun` 只持有离线、匿名和临时登录分区。原生共享身份在创建页面前锁定所批来源（协议、主机、有效端口），不论是否记住授权。复核可见的主框架导航、操作和结果；跨来源子资源能拦截的只允许匿名读取。内网需单次确认；WebView 不能保证拦截所有重定向、底层网络请求或绑定原生 DNS 结果，不等同于网络沙箱。清除指定网站按主域及子域处理，回调完成前阻止新的原生页面。轮末撤销临时身份，已加载的身份先请求擦除数据，下次冷启动清扫孤立记录。功能退场时清除浏览器专属身份及偏好，再移除注册、路由、目录、资源和依赖，不清 DSH 数据。
- 公开动态与静态模式都使用无 Cookie 的 GET/HEAD，按[系统网络与页面调度](DECISIONS.md#157-系统网络与页面调度2026-12-22)处理代理、首文档跳转和下载。动态模式允许受限脚本，静态和本地 HTML/SVG 禁止页面脚本，离线图表只加载内置资源。模型只能查询指定只读表达式，无原生脚本桥。
- `HistoryProjector` 先按原调用位置配对，再为缺失的调用补未确认结果，不回写日志。`ContextTokens` 与 `RequestImages` 共享 `ImageReplayPlan`：先给必需输入留预算，再从近到远逐次选择可选图像，重复引用也计入 Base64 填充开销。估算只读元数据；发送时按实测长度核对。`browser_capture` 截图与 `read_image` 的图片缺失或超预算时只计省略说明。自动压缩保护最新待回放的完整图像批次并重算请求，不改变已交付的 PNG 或 PDF。
- `CommandSession` 按轮次和工作区持有执行、输出和停止权。默认前台等待 5 秒，默认执行 30 秒，可显式延至 30 分钟。最多留 16 条记录，只淘汰已回报且结果明确的终态。运行中或无法确认终止时，在准备同一目标的文件读取、写入、下一条命令前拒绝；其他目标及命令续读、停止不受此限制。这不是跨轮或外部进程锁。
- `AgentRunner` 通过工具的 `TurnToolWork` 在最终答复前及异常、取消时收尾，停止并等待仍在运行的命令。未回报的终态作为无调用 ID 的工具记录写入原日志，不替换原回执。输出页的 `outputRead` 不表示执行成功；执行超时或 SSH 结果未知，即使已保存回执也阻止成功交付和定时任务让出窗口。停止是否已核实另记 `terminationConfirmed`。
- 标准输出和错误分别保留 40,000 / 20,000 字节的首尾预览，头尾比例 1:3，超限流最多暂存前 8 MiB。回读按流和字节位置续传，暂存失败或截短仍返回可读前缀、内存首尾及实际缺口。轮末删除；进程首次创建暂存区时及随后每小时扫描同一所有者超过 24 小时的失主目录，跳过当前进程持有或无法取得独占锁的目录。
- 手机定时任务在完整批次落库后让出窗口。`TaskOutputs` 只把已确认终止的输出连同原工作区、命令 ID、终态和字节缺口写入应用非备份目录，沿用上述记录数和每流上限。关流后才把摘要随批次游标提交；新窗口独占领取同一运行，核对版本、运行 ID、摘要与批次后恢复为只读记录。缺失或损坏则停止接续，不重跑。交接成功后即删归档，停止、终结、删除助手后回收，冷启动清理失主文件；进程、连接、审批和工作区权限均不入归档。
- Linux VPS 的 `ServerShell` 依赖 `/bin/sh`、`/bin` 或 `/usr/bin` 下的 `setsid`、`kill` 和可读的 `/proc`。先确认独立会话与进程组，再放行命令；保留组长至收尾，正常退出、超时与取消均清理该组并复核存活成员。无法验证不报成功；主动脱离进程组或宿主、JVM 硬故障不保证回收。普通 SSH 不能用断开通道证明命令已结束。
- `AgentRunner` 并发连续、显式允许、无需审批且不结束本轮的只读调用。独立小文件、搜索与命令输出页不按固定数量分批；同一排序键的调用按模型顺序执行，浏览器按页面分键。网页快照及续读、命令启动和停止保持有序。文件共享读、独占写，观察按轮合并；单个 SFTP 通道互斥。进程内 `READ` / `GREP` 以文件大小加权共享内容预算，读前预留，读取时核对长度和 EOF，解码与扫描后归还。预算估算临时内容分配，不是 JVM 堆上限。
- 子调用返回时保留完成时间；父协程按完成通知更新活动，按模型调用顺序提交回执。取消时等子任务退出后只提交已返回的结果。手机本机和托管私聊按批次与调用 ID 集合显示活动。`HostReply.toolActivity` 仅附于当前私聊末页，校验运行、批次及调用 ID，停止、结束或未核实时不显示。VPS 重答期间，`draft` 可携带仅含未完成调用的非流式预览，手机将其单列，不并入旧答案或推进分页游标；候选回执仍归版本日志，成功后才替换正式历史。手机与 VPS 配套升级，实时字段不入库、无需新增数据库迁移。取舍见[决策 #151](DECISIONS.md#151-共享登录边界与同轮工具收尾2026-12-22)与[决策 #153](DECISIONS.md#153-工具交接只延续已确认的事实2026-12-22)。

## 本轮计划与交付

- 共用运行时的 `TaskPlanTool` 定义计划契约。`AgentRunner.run` 各自持有 `TaskPlanRun`，第一份有效计划固定目标和有序标准（包括空列表）。核对提示只进下一次模型请求，不作为用户提问落库。核对期间，工具旁的正文不作为聊天或群进度提交；写入和验收分批，`present`、终答、群发言与付费表达必须通过交付检查。审批和命令收尾仍由原入口负责。见[决策 #177](DECISIONS.md#177-本轮计划先说明目标2026-12-24)。
- [核对期间的生成结果](DECISIONS.md#186-任务核对与重答隔离2026-12-24)由原工具回执持有。`awaitingReview` 随附件描述保存，避免重启后将未核对的文件误当成品；它不参与文件字节身份校验。`ToolFinished.reviewedMedia` 只传本次运行的回执 ID，手机与 VPS 在写入验收回执的同一事务内更新原附件。私聊、重答候选和群工作记录分别写入自己的日志，VPS 修改已发布私聊行时使旧分页游标失效。未放行的原件随所属记录清理，不另建文件队列。
- 压缩和宿主收尾从当前轮配对的成功回执投影计划。压缩只在归档切走最新计划时把它放进检查点。普通历史不恢复执行状态；只有手机定时任务可从校验过的同次日志以 `resumedPlan` 延续目标、标准和写入约束，不恢复审批或核对次数。待核对、已交还用户或已有成功报告时不主动切窗，硬时限仍生效。委托等待只查询宿主当前轮的有效待办，见[决策 #179](DECISIONS.md#179-区分等待委托与交还用户2026-12-24)。
- 本机 `TaskPlanProjection` 随 `ChatRun` 清空。VPS `AssistantLane` 在回执写入后更新内存快照，仅在当前私聊末页附带 `HostReply.planReceipt`；手机按同一份已核实响应中的运行编号展示，不从分页历史猜测。手机与 VPS 需配套升级到[当前通信协议](../../core/host/src/main/kotlin/com/henry/dalapp/host/HostWire.kt#L15)，此回执无数据库迁移。委托卡片仍只从步骤派生进度。

## 两端助手聊天（2026-12-21）

[交互原则](DECISIONS.md#131-助手不按部署位置分叉2026-12-21) · [文件归属与授权](DECISIONS.md#132-同一聊天入口下的文件归属与授权2026-12-21) · [按发言来源授权](DECISIONS.md#162-同一助手按发言来源授权2026-12-23)。

- `LocalChat` 和 `ServerTurn` 根据实际接单记录构造 [AssistantEntry](../../core/environment/src/main/kotlin/com/henry/dalapp/env/AssistantTools.kt#L32-L86)：私聊、重答、发起方续办、群聊、定时、接手委托。共用 `conversationTools` 和 `assembleAssistantTools` 选择来源允许的能力；宿主提供自己的文件、授权和执行器。模型不支持工具时不发现 MCP；估算不取得会话执行权。`enableExpression` 根据执行好友的权限限制生成工具，受托能力说明取自最终工具表。
- `AgentRunner` 与宿主共用一次运行内的 `TurnEffects`，审批、准备与实际发出分开。`TurnConclusion` 判断可读结果、等待委托、受托成品和重答候选；`ScheduledExecution` 从该次日志中的配对报告和计划判定任务结果；`GroupTurn` 负责群发布范围。手机和 VPS 在各自提交边界再次核对，不能用界面状态代替运行结果。分支与反例见[跨宿主核对表](ASSISTANT_PARITY.md#逐项核对)。
- `AssistantSchedules` 共用计划种类、审批预览、归属及版本校验，分别交给手机任务控制器和 VPS 运行槽持有。`TaskSpec`、`TaskResult` 与 `RunStatus` 在 `:core:model`。手机任务可选独立模型和获准的工作区；VPS 使用所属助手的模型和工作区。两端都按[决策 #190](DECISIONS.md#190-跨宿主运行规则的归属2026-12-25)限制计划权限。
- `UpdateProfileTool` 按变更字段展示原值和新值，`SkillProposal` 统一解析预览与保存内容。手机本地对照原值保存；VPS 的个人设置由 `AssistantLane` 在原运行内写入。涉及手机主库时，`HostFleet.approve` 与该设备同步串行，`ServerSharing` 对照原提议核验手机回执；只有已授权的副本进入配置同步。普通审批不等待这一队列。
- `SkillCatalog` 观察仓库在编辑或整包恢复成功后发布的目录，不由页面重新扫描。共享技能时先锁配对记录，再在仓库写锁内核对原件并保存授权。恢复已删除的技能时，在仓库写锁内只查已加载的配对快照，不反向等待配对锁；有旧授权时整包停止。网络同步不占用这两把锁。

| 用户操作 | 共用实现 | 归属和失败处理 |
|---|---|---|
| 排列助手 | `AssistantSidebarOrder`、`AppPreferencesStore` | 顺序属于手机用户，DataStore 按本机 ID 或服务器与助手组合 ID 持久化。首次用旧置顶和名称顺序初始化。按完整名单清除已删除项；离线保留缓存。便携备份只投影手机助手相对次序，不导出 VPS 标识。|
| 同意或拒绝工具 | `HostFleet`、`DalappConnectionPool`、`HostedSession` | 审批保留连接写入租约和配对检查，普通审批绕开设备写队列。原子预留同绑定空闲 RPC 通道，否则用独立控制通道。保留聊天长轮询，匹配运行与审批编号才应用确认；不以旧订阅响应覆盖确认，下一次新审批正常显示。|
| 切换、编辑、定时任务、文件 | `FloatingTopBar`、`AssistantTopBarActions`、`WorkspaceContent` | 手机实时读取；VPS 刷新走连接，浏览与编辑绑定设备、助手和相对路径。写入检查原版本，导入不覆盖同名文件。|
| ＋、相册、拍照、文件、语音、系统分享 | `ChatComposer`、`ComposerMedia`、`SystemDraftInbox` | 权限与采集留在手机。`HostedOutbox` 按目标在不参与备份的私有目录保存草稿；先导入再发送，上传可取消，结果不明先查运行。|
| 发送及读取附件 | `HostFleet.uploadAttachments`、`ServerUploads`、`TurnAttachmentTool` | 按助手和运行暂存，逐块确认并核对完整摘要；入库与问题同事务。群聊只允许当前活跃运行读取本次获准的输入，公共交付接口不提供群输入。工作区导入独立消费暂存。|
| 搜索、编辑、重答、继续、翻译、删除 | `MessageSearchScreen`、`MessageActions`、旧回复面板 | [重答与继续](DECISIONS.md#192-私聊重答与继续2026-12-25)都核对原问题与历史尾。重答和编辑隔离候选；继续消费主线或指定候选的中断点，交由 `AgentRunner` 衔接既有请求。`HostedChatPages` 改写后按修订标识重读，不拼旧页。翻译只处理所选正文，查阅旧版不改变主对话。|
| 上下文、推理、技能、记忆 | `ContextSheetContent`、`SkillsScreen`、`MemoryAndPersonaScreen` | 服务器按完整私聊计算，手机只叠加未发草稿成本；[校准与清空](DECISIONS.md#137-私聊用量与清空2026-12-21)不依赖分页窗口。启用的技能随配置单向同步，服务器不能直接改手机技能库；个人记忆跟随助手，共享记忆双向合并。|

## Android 系统集成（2026-12-21）

- [更新下载](DECISIONS.md#141-更新下载交给-android2026-12-21)独立于助手的前台服务，「关于 Dalapp」和前台提示共用应用级更新状态。

- [入口与授权](DECISIONS.md#129-android-系统入口2026-12-21)、[交接与恢复](DECISIONS.md#130-系统入口交接与恢复2026-12-21)。`SystemEntry` 解析 Intent 和 URI 授权；`SystemEntryCoordinator` 持有未确认请求，`IncomingDialog` 负责文件检查、目标确认及手动分流。`MainActivity` 负责生命周期和导航。`SystemDestination` 描述目标能力，`SystemDraftInbox` 按目标保存等待编辑器接手的请求；本机普通草稿直接交给已加载的编辑器。
- `GroupStore` 通过本机隐藏的 `group-draft:` 日志持久保存群草稿，`GroupComposer` 是编辑缓冲。消息提交和草稿清除共用事务，未发送群附件拥有独立副本，回收时检查其他引用。群草稿不进备份。
- `RemoteInput` 与 `QuickAssistantPanel` 复用 `LocalChat.canQuickReply` / `quickReply`，发送前再次核对身份和授权。`WorkspaceAccess` 绑定授权代次和目录身份；删除、恢复同一助手时，在工作区锁内撤销授权。`WorkspaceDocumentsProvider` 只读，导入与应用内文件选择复用 `importWorkspaceFile`。
- `SystemShortcuts` 等待手机、群聊和设备名单的有效快照，离线服务器单独保留。撤回直接分享不依赖名单加载。通用入口优先，剩余名额按用户选择的优先目标分配。

## 设备通信（2026-12-22）

- `MainActivity` 只提供前台生命周期，`HostFleet` 按配对设备协调条件名单、共享记忆版本与配置同步。`DalappConnectionPool` 独立处理发现通道，沿用相同绑定下的 SSH 登录和逐通道身份验证。`GroupChat` 按设备合并后台群交付，`RemoteGroup` 串行化同群同设备的前缀协商。见[决策 155](DECISIONS.md#155-按设备发现变化与交付群历史2026-12-22)。
- **自有设备。** [OwnerBridge](../../core/data/src/main/kotlin/com/henry/dalapp/storage/OwnerBridge.kt) 只为已确认统一且未开始退出的电脑开回程，手机主动在已有 TLS 路线上分别收请求、送回执。Windows 用户管道经 [OwnedHomes](../../desktop/src/main/kotlin/com/henry/dalapp/desktop/OwnedHomes.kt) 取名单；[OwnerInbox](../../server/src/main/kotlin/com/henry/dalapp/server/OwnerInbox.kt) 只做有界内存交接，每个请求最多取一次。手机按[私聊白名单](../../core/host/src/main/kotlin/com/henry/dalapp/host/OwnerChat.kt)复核操作与两端配对。手机好友走 `PhoneChats` 和原 `LocalChat`，其他宿主走手机已核对的 `HostFleet` 连接；断线按原运行编号核对。设备与好友编号共同定位，不以同名合并；同一宿主已有自有入口时不再显示第二份受邀名单。
- **配置与退出。** [HostConfiguration](../../core/data/src/main/kotlin/com/henry/dalapp/storage/HostConfiguration.kt) 用手机快照计算投影，旧配对未确认时只维护已有授权。[HostConfigDelivery](../../core/data/src/main/kotlin/com/henry/dalapp/storage/HostConfigDelivery.kt) 负责按版本交付。退出意图和撤回版本先写原加密配对记录，避免重启重新同步；确认配置与共享记忆清理后才解绑电脑或卸载 VPS。电脑解绑还撤销受邀访问、委托链接、手机项目权限和中继，清除配对令牌并保留本机好友与历史。失联不等于解绑成功。
- **换地址与远程连接。** [WindowsLanAddress](../../server/src/main/kotlin/com/henry/dalapp/server/WindowsLanAddress.kt) 按 Windows IPv4 路由与接口成本选择在用的物理以太网或 Wi-Fi，换网作废旧码。宿主在选中的私网地址上以同一端口应答 UDP 寻址探测（[`LanBeacon`](../../core/environment/src/main/kotlin/com/henry/dalapp/env/LanBeacon.kt)）。回复只是地址线索：新地址必须出示配对时固定的证书才被采用。管理手机在宿主离线时由 `HostFleet` 寻址并改存地址；使用端在 `FamilySession` 内只在本次运行里换用新地址。出门时 `RoutedLanConnection` 在首个公开 ping 前选路：先直连，不通再经 [`RelayTunnel`](../../core/environment/src/main/kotlin/com/henry/dalapp/env/SshRelay.kt) 走所选 VPS 的本机回环端口，Windows 侧由 [`WindowsRelay`](../../server/src/main/kotlin/com/henry/dalapp/server/WindowsRelay.kt) 保持一条受限 SSH 反向转发。两条路都终止于同一固定证书的 TLS，VPS 只转发密文；已写出的请求不换路重发，空闲时探到家里网络就回到直连。见[决策 220](DECISIONS.md#220-换地址重新寻址与经-vps-中继2026-12-27)。

## 项目群聊（2026-12-21）

- [交互和上下文规则](DECISIONS.md#116-项目群聊与点名回应2026-12-20)。`GroupHistory` 在手机和服务器共用同一套事件校验。`GroupStore` 复用隐藏 Room 日志：`group:` 保存公开事件，`group-work:` 保存按群、成员和可见历史末尾定位的本机工作，`group-pending:` 记录本机待交付媒体和待核对的远端运行，不随备份迁移。群内搜索只读公开事件。
- [群内查阅和交付](DECISIONS.md#163-群内查阅和交付分开2026-12-23)：`ConversationHistoryTools` 在读取时重新核对可见窗口；`AgentRunner` 将本轮私有内容与入库回执分开。`GroupTurn` 将历史文件按公开消息 ID 和一基序号定位，手机校验自有文件，VPS 通过 `groupRun` 返回当前请求。`ServerGroupAttachments` 只在原运行内接受对应传输编号，轮末清理。`HostUpload` 统一远端批次上限；实际上传另查文件大小和摘要。
- `GroupChat` 通过 `GroupRounds` [按消息分轮、同轮并行](DECISIONS.md#126-同一条群消息并行回答2026-12-21)，借用各助手的运行槽；`GroupTurn` 将个人工作穿插回当时看过的公开历史，公开事件仍按普通用户与助手角色投影。
- [群聊交付与点名协作](DECISIONS.md#206-群聊交付与点名协作2026-12-26)：`ToolRegistry` 显式持有本轮 `GroupTurn`。交付开启且模型支持工具时，唯一发言工具是 `deliver_response`，文字用 `body`，有序媒体用 `parts`，均可带 `mentions` 和 `replyTo`。关闭时仍可直接回答或用 `group_reply` 点名。漏交付只纠正当前请求一次，不把草稿当作答复。核对、交付调用不产生群进度。
- `GroupStore.recordQuestion` 与 `ServerStore.beginGroup` 分别在本机和 VPS 将问题及同一份四条预演写入成员工作日志，首请求复用原编号。估算和手动压缩只预留费用，不追加问题或预演；首请求压缩把本轮预演计入固定输入，不交给摘要模型。宿主协议 v27 仅在 `groupSend`、`groupContext`、`groupCompact` 携带生效的 `groupDelivery`，发送和压缩的请求摘要绑定该配置。群副本、轮询、审批和恢复不传工作要求。
- `RemoteGroup` 对成员所在 VPS 使用 `groupReplicaBegin/Page/Commit`，一次最多 256 个事件、3 MiB，传文件名和公开语音转写，不传路径、原件或收件人。首条资料 ID 标记代次，序号和逐条累计摘要验证连续性。未提交页仅供续传，24 小时后失效；提交后按成员确认可见前缀。`groupSend` 只引用确认的前缀和触发事件，原件按[当轮授权](#两端助手聊天2026-12-21)单独上传。`groupRun` 查询同一次执行，`groupDelete` 按成员清理；`group_work` 仍关联运行、历史锚点和请求摘要。拒绝拼接不同历史。
- [查阅与授权规则](DECISIONS.md#144-群记录副本与按需查阅2026-12-22)。`ConversationHistorySource` 从执行地读取本助手原记录，`list_conversations`、`search_messages`、`read_messages` 不依赖当前压缩后输入。`GroupTurn.idle` 复用发言投影，远端由 `groupContext` 估算、`groupCompact` 请求压缩，`group-pending:` 保存待确认任务。
- [群媒体交付与停止确认](DECISIONS.md#127-群媒体交付与停止确认2026-12-21)：`GroupTurn.result` 和恢复操作共用 `recoveredGroupOutput`，由最后的计划回执和本次已提交成品决定可交付集合。VPS 列举与分块下载核对同一集合，`RemoteGroup` 按原设备和助手下载，`GroupStore.publishHosted` 在写锁外校验大小及摘要，在 Room 事务内写入群事件并删除待核对记录。停止后的确认范围见[决策 #190](DECISIONS.md#190-跨宿主运行规则的归属2026-12-25)。

## Dalapp 服务器上的助手（2026-12-19）

- [创建时定家](DECISIONS.md#86-助手创建时定家2026-12-19)：手机和服务器分别持有各自助手的对话、身份、工作区、记忆和运行状态。手机列表统一展示，不把服务器聊天同步进本机 Room。服务器助手不能控制手机。`:core:host` 是手机与服务器共用的 JVM 契约：`HostWire` 请求/回复、`HostedId(serverId, assistantId)` 与 `ServiceGrant`（版本及内容摘要，撤权写持久记录，以对应版本的设备回执为准）。不按显示名匹配助手。
- `:server` 是 JVM 17 Linux 守护进程；`distZip` 产出的 `dalapp-server.zip` 由 `:app` 打包为资产。用户级 systemd 启动服务，只监听私有 Unix 套接字。SSH exec 桥接一问一答的单行 JSON（请求正文最多 4 MiB，回复连同末尾换行最多 8 MiB，[边界处理](DECISIONS.md#99-流式草稿与桥接帧的边界2026-12-20)）。[决策 #93](DECISIONS.md#93-服务器采用单进程分助手运行与增量读取2026-12-19)：`ServerStore` 以 SQLite WAL 保存设备、共享项、助手、消息及运行。问题和运行一起提交；删除后编号不可复用，独立工作区和 Markdown 记忆在提交后清理。[模型、工具服务、MCP 和配对凭据加密落盘](DECISIONS.md#123-连接身份与凭据保护2026-12-21)，不是整库加密。安装和服务启动均拒绝旧快照；[数据库缺失时先判断能否初始化](DECISIONS.md#95-缺少服务器数据库时区分首次启动和数据异常2026-12-20)，服务还核对数据库标识与版本。
- `ServerEngine` 负责认证与分派，`ServerSharing` 串行处理配置、准入和撤权；`AssistantLane` 分助手处理运行与提交，不跨模型请求、工具、等候审批或订阅持锁。服务器 SQLite 的 `user_version` 由 [ServerStore 的 SCHEMA](../../server/src/main/kotlin/com/henry/dalapp/server/ServerStore.kt#L49-L54) 定义，与[通信协议版本](../../core/host/src/main/kotlin/com/henry/dalapp/host/HostWire.kt#L12-L18)独立。[复用原生 SSH 桥](DECISIONS.md#135-ssh-通道不再启动中转-jvm2026-12-21)：打包时使用 Go 交叉编译 `server/bridge/main.go`，在 `libexec` 放置 Linux amd64 和 arm64 静态程序，安装与升级校验两份，连接时选择本机架构。旧协议设备可在创建助手、聊天、服务详情或设备管理中升级服务，沿用设备编号、配对和已有数据；新写入的委托历史不支持在旧服务上读取。服务端重启将活动运行标为中断，不重放模型、工具或审批。
- `ServerTurn` 与本机共用 `AgentRunner`、上下文预算和压缩、[工具装配](#文件与记忆2026-12-18)及委托协议。两端按[全局压缩策略](#全局压缩策略)先提交检查点再使用；主对话和任务分别取历史。服务器有自己的工作区、Markdown 记忆、执行计划、共享的只读技能和 HTTPS MCP，[语音、绘图、搜索和网页读取](DECISIONS.md#125-语音消息和设备服务共享2026-12-21)随配置自动同步。
- 手机端仅复用与当前设备、指纹、配置、配对和服务器身份相符的短时 SSH 会话。聊天订阅、下载与日志读取、控制请求[共用登录但分通道](DECISIONS.md#124-同一配对共用-ssh-登录2026-12-21)，安装管理独占。首次读取最近一页，可向前翻阅；按提交序号补齐断线缺口，草稿和审批只看追平后的最新状态。最长 12 秒的长轮询不是通知推送。过大的单条消息用提示占位，不改变服务器原文。
- `DalappSshHost` 经核对主机指纹的 SSH 检查环境、校验归档后安装、升级、卸载（保留数据）和恢复部署，正式部署不使用 sudo、不开放新的公网端口。手机端 `HostFleet` 管理配对，配对令牌不进便携备份；[自有设备自动同步](DECISIONS.md#230-自有设备与受邀访问分开2026-12-27)，撤权在设备回执前不算生效。模型只从已确认、摘要匹配且编号无歧义的服务中选择。

### 使用端授权

- 按[决策 #215](DECISIONS.md#215-一部管理手机与独立使用端2026-12-26)，[ClientDirectory](../../core/host/src/main/kotlin/com/henry/dalapp/host/ClientDirectory.kt) 由每台宿主持有。仅原配对能发邀请、确认范围和撤销。两分钟内只接收一个申请，重新生成或重启作废；[ClientIdentity](../../core/host/src/main/kotlin/com/henry/dalapp/host/ClientIdentity.kt) 用独立的 P-256 密钥签署完整请求和一次性随机数，验证宿主身份的加密通道仍然必需。没有新增公网监听，也不把 SSH 登录授权当作使用端凭据。
- [ServerStore](../../server/src/main/kotlin/com/henry/dalapp/server/ServerStore.kt) 升级到 schema 11 时，先核对原配对可解密，保留 `device` 原记录。`client_grants` 以[宿主密钥封存](../../server/src/main/kotlin/com/henry/dalapp/server/ServerClientRegistry.kt)已确认的客户端资料；撤销提交后只保留编号与公钥摘要。`client_runs` 在普通发送接单的同一事务保存发起端，随原运行删除。没有新增对话、任务或工作区副本。临时上传按助手、运行和客户端隔离，成功后清除，未完成按原限额和到期机制回收。
- 受邀使用端请求先经过[独立白名单](../../core/host/src/main/kotlin/com/henry/dalapp/host/ClientChat.kt)，再进入原 [AssistantLane](../../server/src/main/kotlin/com/henry/dalapp/server/AssistantLane.kt)。进入助手运行槽后复核权限，撤销与写入准入串行；读取及订阅等待不占授权锁，回复前再核对。名单、可用模型、请求状态、私聊页与审批按[显示字段](../../server/src/main/kotlin/com/henry/dalapp/server/ServerClientChat.kt)重新构造，不发送整份配置、人格、原始工具输出或记忆。仅接受私聊已交付成品的凭据，不能用工作区路径或任务、群、委托的编号取件。接入界面和网络范围见[当前交接](STATUS.md#当前交接)。

- 手机按[决策 #217](DECISIONS.md#217-手机本地好友沿用原私聊接单2026-12-26)由 [PhoneHomeService](../../core/data/src/main/kotlin/com/henry/dalapp/storage/PhoneHome.kt) 持有一次开启的[局域网监听](../../core/data/src/main/kotlin/com/henry/dalapp/storage/PhoneLan.kt)，仅绑定选中的私网 IPv4，地址消失即关闭。证书密钥在 AndroidKeyStore，沿用 [Android TLS 签名要求](https://developer.android.com/reference/kotlin/android/security/keystore/KeyGenParameterSpec.Builder?authuser=00)。[PhoneRegistry](../../core/data/src/main/kotlin/com/henry/dalapp/storage/PhoneRegistry.kt) 在不备份目录原子替换加密的本机编号、使用端公钥、按好友的权限及存储绑定，撤销只留编号和公钥摘要。没有把网络管理凭据或手机端口发给 VPS；关闭期间仍可在本机查看、撤销。
- [PhoneAccess](../../core/data/src/main/kotlin/com/henry/dalapp/storage/PhoneAccess.kt) 在接单、批准、停止及返回结果前重查同一次授权。网络只收使用端操作。[PhoneChats](../../core/data/src/main/kotlin/com/henry/dalapp/storage/PhoneChats.kt) 限定模型显示与[原私聊分页](../../core/data/src/main/kotlin/com/henry/dalapp/storage/PhoneHistory.kt)，按原库顺序保留隐藏位置，重写或重开后旧游标失效。由 [LocalPhoneTurns](../../feature/chat/src/main/kotlin/com/henry/dalapp/feature/chat/LocalPhoneTurns.kt) 接到 [LocalChat](../../feature/chat/src/main/kotlin/com/henry/dalapp/feature/chat/LocalChat.kt) 原前台运行槽与同一张审批卡；保存时再次核对好友、模型、压缩配置和原历史末尾，不让使用端指定数据库主键。
- [独立邀请](../../core/host/src/main/kotlin/com/henry/dalapp/host/FamilyInvite.kt)与管理配对码分开。客户端的 [FamilySession](../../core/host/src/main/kotlin/com/henry/dalapp/host/FamilySession.kt) 通过原局域网 TLS 入口核对证书，逐连接核对版本、设备编号后才发申请或签名请求。名单响应还要与本机保存的客户端编号、公钥指纹一致。订阅和普通操作分连接，失去连接不代发写入。
- [WindowsClientKeys](../../server/src/main/kotlin/com/henry/dalapp/server/WindowsClientKeys.kt) 在宿主 `data` 同级的 `client-keys` 目录，用当前用户 ACL 和 DPAPI 封存每台宿主的独立密钥、固定端点、客户端编号和本机备注。待确认记录核对成功后原子更名；旧窗口不能覆盖另一份登记或删除新授权。移除只删本机的指定密钥，撤权仍在管理手机上做。不保存邀请码、管理令牌、SSH 身份、聊天缓存和草稿。
- [DesktopHome](../../desktop/src/main/kotlin/com/henry/dalapp/desktop/DesktopHome.kt) 各自维护名单游标和本次授权范围。[消息窗口](../../desktop/src/main/kotlin/com/henry/dalapp/desktop/Messages.kt)按设备会话与原助手编号路由，姓名、地址、显示标记仅用于查找。失联保留当前窗口里的草稿，恢复后先核对原运行。名单失去权限、设备身份变化或本机移除时，停止相应订阅，清掉该端的会话、审批、草稿和预览；其余设备不受影响。

### 全局压缩策略

- [决策 #188](DECISIONS.md#188-所有助手共用压缩设置2026-12-24)：手机只保存一份 `AppSettings.autoCompactPercent` 和 `compactionPresetId`。[CompactionPolicy](../../core/data/src/main/kotlin/com/henry/dalapp/storage/CompactionPolicy.kt)负责本机模型解析和配对投影。聊天模型决定预算及保护范围，压缩模型只负责写摘要。关闭自动压缩不绕过输入上限。
- `HostFleet` 沿用配置同步、重试与回执；`Pairing.compaction` 只保存策略版本、摘要和已确认版本，用于断线或重启后核对。先撤权，再写策略，再发送新增服务。指定模型的投影带有对应服务编号和授权版本；无授权也保留模型编号。策略不传密钥、不替代模型授权。
- `ServerSharing` 将 `HostCompaction` 按设备写入现有 `sharing` 的加密全局记录，下一版覆盖上一版，不新增表或助手字段。VPS 可在手机离线时按已存策略运行；升级后首次收到策略前不自行选用压缩模型。`AssistantLane` 在准入锁内比对期望策略，手动请求必须携带确认快照。已有运行继续用准入快照；撤销或替换所用服务时取消相关运行。私聊和群成员分别保存检查点，确认快照只用于当次操作。

### 服务器上的权限、任务和交付

- [权限边界](DECISIONS.md#120-服务器助手的命令跟随输入框下的权限开关2026-12-20)：命令、写文件和委托都只看助手的权限模式，审批走共用的 `AgentRunner`。`ServerShell` 只执行非交互命令，以守护进程的服务账户身份从该助手工作区启动，清空守护进程环境变量；不做命令隔离，可联网和访问该账户的文件。批准后若工作目录被替换则拒绝执行；停止、超时会结束整个进程树。
- [项目文件夹](DECISIONS.md#218-宿主项目文件夹按好友授权2026-12-27)：`ServerProjects` 持有宿主上登记的真实文件夹（`projects`、`project_grants`，schema 13），管理手机经 `HostFleet.manageProjects`、Windows 本机经设置页按版本号改动；使用端不可管理。`ServerTurn` 与手机共用 `TurnWorkspaces`：`local` 是助手自己的工作区（成品只从这里交付），每个已授权项目是一个 `PROJECT_WORKSPACE` 目标，首次调用才打开，文件工具与 `ServerCommands.shell` 以该文件夹为根。每次调用和审批后派发前都重查授权、登记路径和真实路径，撤权或退役立即生效。移除登记只删记录。
  - [管理手机好友](DECISIONS.md#219-管理手机好友经配对使用宿主项目文件夹2026-12-27)：授权存于 `project_phone_grants`，随名单回复下发到 `HostDevice.projects`。手机 `HostFleet.projectTargets` 为每个授权项目生成 `RemoteTarget`，内部是 `RemoteProjectWorkspace`（`FileSpace` + 远端文件后端 + 命令端口），经 `projectCall` 在 `PROJECT` 连接通道上传单个原语。宿主 `ServerProjects.call` 每次按配对身份与名单重查，文件原语交 `ProjectFileHost`，命令交 `ProjectCommands`（本次运行内的命令表，按项目与好友绑定）。
- `ServerTasks` 在守护进程中约每 5 秒检查到期项。助手忙时等空闲，错过多次只领取一次；领取后从本次时间算下一次。每位助手最多 32 个计划，列表显示最近 30 次运行，单次日志可向前翻页。主对话显示执行状态、本次审批和独立的最近任务回执；按回执编号查看日志，不把日志拼入主对话。暂停不停止已领取的工作，模型、服务授权或操作权限改变后，待执行计划须重新确认。没有服务器任务通知推送。操作路径见[移动交互](MOBILE_UX.md#功能入口与返回)。
- `ServerDownloads` 只在助手空闲时按成功的工作区文件回执与结果序号取件；任务日志还要匹配该助手的任务运行。普通写入链接指向当前文件；明确交付的成品逐块核对回执摘要，同名替换不能充当原件。见[工作文件与执行环境](#工作文件与执行环境)。
- `HostFleet.dispatch` 在手机提交委托回执后才发送，`ServerHandoffs` 只允许同一服务内的助手互相委托。`HostHandoffRef` 绑定原回执、接手方与运行；手机发起时在接手问题中记录引用摘要，VPS 发起时查发起方已提交的回执。`handoff` 按原引用查状态和可交付图片，下载的每个分块复核同一范围。普通附件下载不能取受托日志里的文件。重启和断线只核对原运行，不重新派单。
- 手机发起的跨设备委托在原卡保存图片描述，下载校验完成后才将本机副本关联到卡片。接手方从已确认的设备名单中移除时，只保留已收到的副本；便携备份不携带远端取件权。同 VPS 委托的手机缓存按配对与回执隔离，读缓存也重新确认授权。

### 宿主之间的委托链接

- 按[决策 #221](DECISIONS.md#221-宿主之间的委托链接2026-12-27)，管理手机用两边各自的配对设置链接（[HostFamilyLinksDialog](../../feature/environment/src/main/kotlin/com/henry/dalapp/feature/environment/HostFamilyLinksDialog.kt) → `HostFleet.createFamilyLink`）：发起宿主 `familyLinkPrepare` 生成 P-256 签名钥与 Ed25519 登录钥，只交出公钥；接手宿主 `familyLinkGrant` 把它登记为 `ClientGrant.delegation` 的独立授权（无聊天权限，指纹绑定宿主编号、链接编号、公钥和 SSH 登录）；发起宿主 `familyLinkInstall` 保存路线。保存失败时手机撤回刚发的授权。路线三选一：家庭网络内的固定证书 TLS、VPS 回环上 Windows 的远程连接端口、对方 VPS 的受限客户端登录（[FamilyLink](../../core/host/src/main/kotlin/com/henry/dalapp/host/FamilyLink.kt)）。
- 接手宿主：[ClientChat](../../core/host/src/main/kotlin/com/henry/dalapp/host/ClientChat.kt) 对链接只放行 `familyLinkTargets`、`familyLinkDelegate`、`familyLinkStatus` 三种完整信封；每次都走 challenge 签名，`AssistantLane.linkRequest` 在运行槽内经 `whileCurrent` 复核授权。接单按 `(链接, 运行编号)` 幂等：同编号、同正文与来源只回报已有运行，内容不同则拒绝。`link_runs` 与原运行同事务写入并随运行删除。接手方用自己当前的模型、审批模式、工作区和独立委托日志，来源为 `DelegationDevice.HOST`，`AssistantEntry.Delegated` 不提供委托工具，因此不能再转交；不收附件，不回传图片，状态只回文字结果，运行中不带审批预览。
- 发起宿主：`ServerHandoffs` 在本机助手之后列出各链接当前的可接手好友（编号与本机或其他链接冲突的不列出），预留时不占对方运行槽。`ServerFamilyLinks.dispatch` 在发起方回执提交后写 `remote_handoffs` 并在本进程内用同一运行编号重试投递；对方拒绝即记为失败。守护进程每轮 `runDue` 至多 10 秒一次只查状态，终态在同一事务写入回执的 `returned` 并删除该行，于是只追加一次 NOTICE，`delegation_status` 与卡片读同一份状态。重启后不重发，只查询；对方确认没有这个运行或已撤权则记为中断。移除链接时把未完成的委托记为中断并删除封存的密钥记录（[ServerFamilyLinkStore](../../server/src/main/kotlin/com/henry/dalapp/server/ServerFamilyLinkStore.kt)，宿主密钥 AES-GCM 封存）。

## 本机助手与委托（2026-12-19）

- `local_assistants` 以对话 ID 为主键，每位助手只有一条主对话，独立拥有名称、身份、风格、模型选择、思考强度、审批设置、草稿、工作区、记忆和任务归属。`assistant_home` 只存共享用户资料；私有 Markdown 与 `memory_docs` 的搜索和索引按助手目录键隔离。当前没有未归属助手的聊天或「历史对话」入口；[全局搜索](../../app/src/main/kotlin/com/henry/dalapp/ui/screens/InboxSearch.kt)默认在本机检索联系人、本机主对话和公开群消息。搜索某个 VPS 私聊要选定助手并主动提交；请求前后核对配对、在线状态与名单。编辑已有提问是在同一助手中发送新一问，不创建另一条对话。
- `ensureAssistant` 在没有本机助手时创建空白助手，不接管旧数据。删除先隔离助手的私有目录，再清理所属记录；冷启动按存活的目录键恢复未提交的删除或清除残留。删除时移除该助手的 SSH 授权，暂停依赖该助手的模型计划；任务结果的归属见[本机定时任务](#本机定时任务2026-12-19)。
- `GenerationState` 按助手协调互斥，备份恢复独占。`LocalChat` 为每次运行持有独立的 `ChatRun`（流式回复、重试、审批、计划、压缩和停止目标）。切换助手只切换订阅。多项交互工作可共用 `GenerationServiceHost` 的前台服务，停止按运行编号寻址。
- `delegate_task` 在审批通过后预留接手助手，`DalappRepository.appendMessage` 在同一事务内保存成功回执和委托记录，再启动独立工作。接手方用独立通讯日志、自己的模型与权限，不消耗输入框草稿，不再转委托。发起方的卡片按委托编号展示答复、图片和进度；`delegation_status` 只能查自己的委托。双方不能在交接期间被删除；完成后接手方的删除不清掉发起方已经收到的结果。
- [委托来源](DECISIONS.md#106-接收方按消息保存委托来源2026-12-20)在接手方 `AgentMessage.delegationSource` 上。本机在业务库的 `messages.delegationSourceJson` 保存，VPS 由原消息 JSON 保存。`modelUserText` 负责组装模型所见的来源，供四种协议、预算和摘要共用。可选字段随本机消息进入便携备份，没有来源的历史不需转换。
- [回执与自动续办](DECISIONS.md#114-委托结果交回与按需续办2026-12-20)共用[稳定通讯事件](DECISIONS.md#115-委托结果只追加一次受托执行使用独立日志2026-12-20)。`delegationResultMessage` 和 `delegationContinuationMessage` 写结构化 NOTICE，`HistoryProjector` 只将这两类通知计入可见历史并生成带来源的资料。预算、摘要、供应商协议共享投影，续办边界参与压缩保留。手机由 Room 观察终态及 `GenerationState` 排队，VPS 由 `AssistantLane` 在现有调度中领取；手机委托 VPS 的终态仍由 `HostFleet` 核对。
- `DelegationSnapshot` 为主对话和旧回复提供同一份卡片状态。计划进度以发起方、接手方、委托编号和原回执匹配；来自本轮 `TaskPlanProjection`，不持久化，也不以计划结束代替委托结果。

## 本机助手的工作区（2026-12-18）

- 每位本机助手对话默认使用自己的手机工作区。`ExecutionEnvironments.forTurn(assistantId)` 为本轮装配本机端点与该助手获准的 SSH 端点；工具可显式选择这些服务器。需要模型的计划可为本次运行选一个获准的目标；不可用时不换到另一台设备。没有全局执行目标。工作目录不构成命令权限沙箱；SSH 命令按远端登录账户权限执行。
- 「设备管理」按具体设备打开手动文件或终端，不读取也不改变聊天的目标、助手权限或所在设备。保存连接、手动维护、授权某位本机助手使用以及为服务器安装并配对 Dalapp 是不同操作。
- [主机身份](DECISIONS.md#123-连接身份与凭据保护2026-12-21)约束所有 SSH 登录；助手访问还需本机助手 ID 授权。没有获准的助手时连接只供手动使用。准备某一目标的工具时，`DalappRepository` 在写锁内复核配置和该助手的授权；按需连接并在本轮释放。已在用的连接受保护，编辑、删除、导入不能覆盖；SSH 握手在认证前核对主机身份。每个目标独立持有文件读取版本与 Shell，同台配置的并发文件操作共用文件锁。
- `AgentRunner` 提交工具批次前保存公开的 `ToolWorkspace`，保留原模型参数。审批预览来自实际目标的 `PreparedTool`；拒绝、失败、中断后的记录不会按新默认值推断目标。文件交付拒绝显式标为非本机的回执。

## 工作文件与执行环境

- `assembleAssistantTools` 按宿主和任务类型注册 `WorkProductTools`。手机与服务器分别操作当前助手所在设备的自有工作区，不跟随默认 SSH 目标；私聊和群聊均可使用，受委托执行不注册这组工具。`TurnAttachmentTool` 按本轮附件 ID 读工作副本，`FileBatch` 负责新文件提交；同轮文件工具、原生文档操作和手机脚本共用 `RunFiles`。附件、原生读写和群交付副本上限见 `MessageAttachment.MAX_BYTES`，私聊工作区成品上限见 `WorkspacePath.MAX_DELIVERY_BYTES`。
- `:core:environment` 的 `OfficeDocuments` 限制 ZIP 展开、XML 和修改量。PPTX 按演示顺序和对象 ID 修改文本、字色、字号、位置和大小；DOCX 按段落，XLSX 按已有单元格。另存后重读目标，核对未变部件。`present` 对这三类成品另查包与主要结构，包含幻灯片图表及其声明的内嵌数据部件是否存在且非空，不执行公式、不打开内嵌程序、不连接数据源。`SlideDiagram` 共用显式文本对齐、垂直锚点、换行与内边距（缺省按 OOXML 默认值）做边界估算与溢出标注，模型可见的图走 `ImageSnapshot` 并将 `possible_overflow` 并入 `warnings`，用户预览从交付暂存副本按页读取。
- `AgentRunner` 在有未结束、结果未确认或同批后续启动的命令时拒绝 `present`。`workspaceDeliveries` 解析成功回执；手机暂存时核对 SHA-256，`ServerDownloads` 按助手、回执和序号定位，`ServerWorkspace` 每个分块都复核成品摘要，接收端再校验整份副本。见[决策 #159](DECISIONS.md#159-工作副本与成品按版本分开2026-12-22)。
- `PhoneJavaScriptTool` 通过 AndroidX JavaScriptSandbox 隔离同步计算，`WorkspaceTransform` 只传受限文本，脚本没有应用文件句柄。VPS 的 `workspace_runtime` 复用 `CommandSession`，检查系统工具，经显式批准后在助手工作区同级 `office-runtime/venv` 安装固定版本的 Python 二进制包并核对导入；不改系统解释器。
- 远程 MCP 用 `McpHttpClient` 处理 Streamable HTTP 的 JSON 和 POST 事件流；手机 `McpToolbox` 复查保存的配置和发现批次。设备 stdio 由 `SshMcpManager` 单独管理，`McpInstallStore` 在手机加密保存安装定位信息，`McpSshTransport` 只向核验过的 Linux 账号发送固定程序和结构化输入。调用前复核授权、助手身份、目标和工具定义。第三方程序按次启动，不是权限沙箱。操作入口见[移动端流程](MOBILE_UX.md#工作文件与-mcp)。

## 文件与记忆（2026-12-18）

- [主人档案、共享长期记忆与助手私有资料](DECISIONS.md#111-主人共享记忆与助手私有记忆2026-12-20)由 `DalappPrompts` 在手机和 VPS 的聊天、任务与委托中统一说明。手机以独立于助手 UUID 的 `shared` 根及同名索引范围存储共享 Markdown。审批、回执与目录分清 `shared` 和 `memory`，都不跟随 SSH 工作区选择，不是文件交付入口。
- `HostFleet` 根据[自有设备范围](DECISIONS.md#230-自有设备与受邀访问分开2026-12-27)生成共享记忆版本，应用前台刷新及手机共享内容变化驱动同步。`ServerReplica` 用 SQLite 的 `sharing` 行保存该设备最后收到的主库、离线修改与授权版本，`ReplicaFiles` 为工具提供事务视图。分片只在内存组装，传输中断后重新拉取；[合并、撤权与容量边界](DECISIONS.md#112-按设备双向同步共享记忆2026-12-20)独立于模型、USER、技能和 MCP 的单向授权。

- `:core:environment` 定义文件契约和本机／SFTP 后端。`assembleAssistantTools` 在本机和服务器分别装配工作区、助手私有记忆和获准的主人共享记忆；宿主各自提供获准端点、技能和 MCP。`RunFiles` 的读过版本、分页覆盖和原文重定位只在本轮有效。
- `:core:runtime` 的 `AgentRunner` 在审批前调用 `prepare`，预览只用于该次审批，不进聊天历史。`FileBatch` 复核版本、暂存和回滚。`:core:data` 的 `MarkdownMemoryRepository` 管理 Markdown、校验与备份快照；`MemoryDao` 在单个 Room 事务内更新文档和全文索引。边界见[决策 #79](DECISIONS.md#79-文件批次与读图回放2026-12-18)。
- 本机每轮通过 `profileFor` 和 `memoryFor` 获取当前助手资料和记忆。手动编辑和工具经 `replaceProfile` 核对原值。`MemoryDirectory` 控制目录预算；正文按需走文件工具和原有历史投影。见[决策 #81](DECISIONS.md#81-稳定的记忆目录与按需读取2026-12-18)。
- `WorkspaceImageSnapshot` 按运行管理读图副本；`:core:model` 配对工具回执，`:core:llm` 规划图片和协议回放。文件交付使用成功回执中的本机工作区标记，`FileDeliveryDialog` 打开时再核验文件。资源与恢复边界见[决策 #80](DECISIONS.md#80-文件并发保护与读图资源边界2026-12-18)。

## 本机定时任务（2026-12-19）

**当前只有一位使用者，未实测定时任务。** 下述是源码行为，不是实际运行或已有任务数据的记录。

- `:core:model` 的 `TaskTiming` 供手机与 Linux 共用。`:core:data/tasks` 持有本机计划、调度状态、聊天工具及结果判定，`TaskStore` 与仓库共用写锁。计划版本与到期点防止重复领取；保留最近 100 条终态和全部活动记录。长任务只在确认的历史边界接续，核对原日志中的消息、批次和回执；不从另一条对话接着跑。
- 需要模型的任务绑定一个本机助手并使用其私有资料及获准的目标。运行结果进入任务中心的独立日志详情；存储复用消息表，但不出现在助手列表、主对话、搜索、草稿或便携备份中。打开日志不改助手选择；审批、停止和接续绑定对应日志与运行。删除助手暂停其模型计划，保留提醒、版本关注与已有结果；重新指定助手按新归属运行，审批恢复为询问。
- `AndroidTasks` 先登记系统请求再提交计划版本；`ScheduledTaskWorker` 带回到期或接续标识。纯提醒与 `ReleaseWatch` 不占用模型。结果通知定位任务运行记录，待审批的模型任务可返回任务日志处理。界面路径见[功能入口与返回](MOBILE_UX.md#功能入口与返回)。

## 手机网络

- [决策 #176](DECISIONS.md#176-手机独立代理与固定节点2026-12-24)。手机 `NetworkManager` 在创建依赖图前恢复本机配置。`NetworkStore` 用现有 Android Keystore `SecretCipher` 加密开关、节点、选中 ID 与订阅地址，原子写入不备份目录；按来源删除，不保存延迟或可用性。撤除功能时移除应用入口、路由装配、打包任务并清理 `network.enc` 和内核缓存，不删除共享密钥。
- [代理配置编辑](DECISIONS.md#181-手机代理配置可编辑2026-12-24)：`NetworkEdit` 复用 `NodeImport` 的节点校验与标识算法，保存时按最新 `NetworkState` 合并并拒绝过期编辑或同来源重复节点。`NetworkManager` 通过原有配置提交入口落盘并判断是否切换出口；更换订阅地址和刷新共用提交路径。
- [REALITY 首次连接自适配](DECISIONS.md#180-reality-首次连接自适配2026-12-24)：`NetworkNode.realityPq` 是本机记住的握手参数，缺省为空。它不参与导入配置和 ID 计算，刷新时仅由相同来源的相同 ID 继承，随节点移除。只在生成 CLI 配置时合入。写入失败仍使用已验证值并在网络页提示。
- `ProxyGateway` 在核准调用方和请求行后、转发前与手动测试共享 `RealityFlight`。`RealityProbe` 每种模式单独启动带认证的临时 CLI，专用 OkHttp 不经应用网关、不跟随重定向，结束即回收。未确认时，业务流只按原配置转发一次。浏览器和订阅按当前网关是否仍需首次协商预留时间。下载订阅和测试都不持有状态锁；写回时重新检查网关、选择和原握手参数。只更新网关后续连接的内核，不重装路由、重开端口或关闭页面；旧内核在最后一条流结束时回收。
- [国内直连](DECISIONS.md#184-手机国内直连2026-12-24)：`NetworkState.domesticDirect` 随本机配置加密保存，缺省关闭。`ChinaRules` 在 IO 线程按需校验并读取[随包域名和双栈网段快照](../../app/src/main/assets/china-rules/NOTICE.txt)，整份有效才使用。`ProxyGateway` 验明调用方后、REALITY 协商前按请求目标分流；只有代理分支进入固定出口的 Mihomo。直连 CONNECT 确认 TCP 建联后才应答；明文 HTTP 重建源站请求头、剥离代理认证，单次请求限定正文边界。两路都受网关连接上限和关闭流程约束，移除分流时同步移除规则资源及偏好字段。
- `DomesticDns` 仅对命中的域名用固定 IP 引导阿里公共 DNS 的 HTTPS JSON 接口 `/resolve`，检查双栈、别名链与公网地址，使用核准 IP 拨号。每页用 `DnsLookupScope` 取消自己的请求，不关闭共享解析器。只有显式 `.local` 走系统解析且只接受局域网结果。匿名浏览器照常校验地址，只 CONNECT 核准 IP；握手期间在当前网关按本机 TCP 端点关联原域名，不传额外头、不再解析，不因共享 CDN 改道。原生浏览器预检不代表能控制 Chromium 或远端节点的最终解析。
- [网关连接复用](DECISIONS.md#197-模型断线与工具回执分开处理2026-12-25)：`NetworkRoute` 的 OkHttp 网络拦截器复核实际出口后，对经内置网关的普通明文 HTTP 请求设置 `Connection: close`，直连分支与代理节点分支一致。HTTPS 隧道、协议升级、回环地址和未启用内置网关的请求保持原行为。
- [分流建联](DECISIONS.md#187-分流建联与节点编辑校验2026-12-24)由 `NetworkRoute` 按请求目标分配时间，不改共享客户端的默认值。`SshGatewayProxy` 只为 CONNECT 格式化 IPv6 地址，建立隧道后恢复正常 SSH 超时，不更改主机指纹校验对象。
- `NetworkRoute` 在系统选择返回时复核出口，切换时清空空闲池并通知旧 SSH 会话断开。WebView 覆盖前关闭联网页，等当前代回调后再允许创建。独立代理下内置浏览器对未命中直连规则的公网域名经所选节点向 Cloudflare `1.1.1.1` 做 HTTPS DNS 预检，不发本地名称、不回退系统解析。启用代理时安装包走应用内私有下载，关闭时仍交给系统。服务器不安装覆盖。
- [打包任务](../../app/build.gradle.kts)按 ABI 核对官方压缩包 SHA-256，在原生库目录放置独立可执行文件，许可随包。`ProxyGateway` 核对本进程打开的 TCP 客户端与入站连接两端，无法证明归属就拒绝；`ProxyCore` 每次启动生成独立随机凭据，使用上游 [HTTP 用户配置](https://github.com/MetaCubeX/mihomo/blob/v1.19.27/listener/inbound/auth.go) 和 [连接认证](https://github.com/MetaCubeX/mihomo/blob/v1.19.27/listener/http/proxy.go)。先验证调用端及请求行，后启动内核。监督进程等内核退出，父应用管道关闭触发回收。双向静默 15 分钟关闭流，最后一条有效流结束 60 秒后释放；代理 SSH 不额外保活，有实际流量的长连接仍可持续。无 VPN 服务、局域网监听、控制 API、自动订阅更新或健康轮询。

## 存储与便携备份

- `LocalDatabases` 为同一仓库装配 [业务库 Room 16](../../core/data/src/main/kotlin/com/henry/dalapp/storage/DalappDatabase.kt#L22-L35)（`dalapp.db`）与 **配置库 Room 1**（`dalapp-services.db`）。`DalappRepository.openStorage` 先打开业务库完成[配置分离](DECISIONS.md#103-长期连接配置独立于业务库2026-12-20)，再校验配置、凭据和助手授权，之后界面、任务和设备同步才开始订阅。`ServiceChanges` 管理删除助手和备份恢复时的跨库回退。两库版本和 ZIP 格式分别演进。
- 好友设定与媒体答复的归属、临时状态和删除规则见[决策 #174](DECISIONS.md#174-好友资料与一次有序答复2026-12-24)。[手机迁移](../../core/data/src/main/kotlin/com/henry/dalapp/storage/DalappDatabase.kt#L27-L35)将参考图按好友独立保存，删除好友时级联清理。VPS 在[服务器库](../../server/src/main/kotlin/com/henry/dalapp/server/ServerStore.kt#L225-L232)升级，手机与服务器依[协议版本](../../core/host/src/main/kotlin/com/henry/dalapp/host/HostWire.kt#L15)配套更新，不借用手机表或聊天缓存。
- 业务库从 12 迁移到 13 仅增加 `pending_attachment_deletes`。本机清空、VPS 回执及播放副本的恢复见[回收与用量来源](DECISIONS.md#142-清空后的回收与用量来源2026-12-22)。
- 便携备份写 **V6（`dalapp-backup-v6`）**，也能读 V5。V6 按好友独立校验并导入外貌参考图与音色绑定，不带媒体授权、音色收藏或语音凭据。已有好友保留本机媒体授权，新增好友恢复为每次询问；V5 缺少的表达设定不覆盖本机已有值。模型服务按完整 `ProviderProfile`（含模型列表）写入 `profiles.json`。校验格式、条目和摘要后才进入恢复。
- ZIP 包含本机助手的设定、主对话、旧回复、委托结果、私有 Markdown 记忆及相关附件，共享用户资料、手机共享记忆主库，以及手机上的模型服务、MCP、SSH 连接配置、技能和应用设置。凭据默认排除；[加密备份规则](DECISIONS.md#123-连接身份与凭据保护2026-12-21)。无凭据备份只在符合保留条件（如同一模型服务协议与地址）时保留本机已有凭据。**不备份**工作区文件、任务计划和日志、SSH 助手授权、服务器配对或服务器助手数据、DSH 设备和会话、草稿与上次打开位置。
- 恢复按标识合并，不能借同一个 ID 将任务日志变成助手对话；还原的 SSH 连接不带助手授权。相同内容的附件按摘要复用，不按归档文件名覆盖已有本机文件。未完成的委托作为中断结果导入，不重新下发。写入前暂存文件，失败尝试回滚文件与设置；回滚本身失败要报告，不能保证任何失败都等于数据未改动。

## 移动端状态归属（2026-12-18）

- `MainActivity` 与 `AppNavigator` 绑定页面、状态和实际返回栈；设置入口与聊天快捷操作复用路由。`LocalChat` 持有按助手划分的编辑器、阅读位置和运行状态，`ChatViewModel` 提供页面入口，`DalappRepository` 管理持久状态。交互聊天由 `GenerationHost` 接入 Android 前台服务，见[决策 #47](DECISIONS.md#47-本机任务的前台服务与状态归属2026-12-17)。
- `MainActivity` 向应用级 `TaskNotifications` 提供可见性；`DeviceHost` 展示应用内定时提醒，`GenerationService` 独立维护运行通知和唤醒锁。规则见[决策 #97](DECISIONS.md#97-业务通知只在离开应用后发送2026-12-20)。
- `ChatSpeech` 管理聊天录音、草稿归属和朗读，`SpeechStore` 单独保存加密配置。`ContextTokens` 估算请求，`LastMainInput` 的实测值只参与用量展示，`CompactionRun` 与 `SummaryWriter` 负责归档和摘要，`HistoryProjector` 投影后续历史。`ReplyVersionDao` 保存候选及旧回复；活动历史仍由 `ConversationDao` 管理。
- `DeviceHost`、`WebDeviceStore` 与 `DevicePage` 属于独立的 [DSH WebView 流程](DSH_REMOTE.md)：设备选择、保存、网页会话与浏览器登录。`AddonPanel` 展示插件管理，`AddonManager` 串行处理修改，`AddonRemote` 调用所需官方 RPC，`AddonCatalog` 管理目录校验。原生 DSH 聊天已移除；`dsh-client` 只保留增强功能依赖的 RPC 回复解析和错误类型。

## 当前模块

| 模块 | 归属 |
|---|---|
| `:core:model`、`:core:llm`、`:core:runtime` | 模型和消息契约、各家推理协议、公共 Agent 循环与工具 |
| `:core:environment` | 文件、Shell、SSH、终端与工具装配 |
| `:core:host`、`:server` | Dalapp 设备契约与 Linux 守护进程 |
| `:core:data` | Android 侧 Room、DataStore、仓库与应用作用域状态 |
| `:core:designsystem` | 主题、Markdown 和聊天等通用展示 |
| `:feature:chat`、`:feature:providers`、`:feature:memory`、`:feature:extensions`、`:feature:environment`、`:feature:settings` | 按功能组织页面和页面状态，不相互依赖 |
| `:app` | 应用组装、导航、Android 任务和 DSH WebView 外壳 |
| `:dsh-client` | DSH 插件管理所需的 RPC 回复解析 |

2026-12-12 已完成从单一大 ViewModel、枚举导航和 `agent-core` 到按功能划分、Navigation 3、Metro 及核心模块拆分；历史依据见[决策 #13–#15](DECISIONS.md)。当前本机消息搜索仍使用 `LIKE`，历史未分页，未采用 Paging 3、Coil 3 或 Baseline Profile；这些不是已交付能力。

## Windows 目标结构

以下是[Windows 专项](BLUEPRINT.md#windows-专项)的实现边界。依据见[决策 #204](DECISIONS.md#204-windows-是又一台-vps2026-12-26)，施工与验收见 [Windows 设计](WINDOWS_DESIGN.md)，实测范围与缺口见[当前交接](STATUS.md#当前交接)。

- **宿主**：Windows 运行与 VPS 相同的[服务器宿主](#dalapp-服务器上的助手2026-12-19)，不另写宿主、Agent 循环、存储或审批。现有 `:server` 在[启动时](../../server/src/main/kotlin/com/henry/dalapp/server/Main.kt#L29-L48)选定一组 [ServerPlatform](../../server/src/main/kotlin/com/henry/dalapp/server/ServerPlatform.kt) 实现。平台负责系统操作；进程锁内仍由同一个 `ServerStore`、`ServerEngine` 和调度循环处理请求。配置、助手身份和请求不能切换平台。当前已接入 Linux 和 64 位 Windows；系统操作见[系统层清单](WINDOWS_DESIGN.md#需要替换的系统层)。[本机命名管道](../../server/src/main/kotlin/com/henry/dalapp/server/WindowsEndpoint.kt)提供的来源身份独立于请求正文，权限由[宿主入口](../../server/src/main/kotlin/com/henry/dalapp/server/ServerEngine.kt)限制，窗口不取得手机令牌。
- **配置与共享记忆**：与 VPS 相同，由手机按[自有设备范围](DECISIONS.md#230-自有设备与受邀访问分开2026-12-27)自动下发配置、[双向合并共享记忆](DECISIONS.md#112-按设备双向同步共享记忆2026-12-20)。Windows 保存最后收到的版本，手机离线时照常运行，不另存一套配置。
- **分发**：[按用户安装和登录自启](DECISIONS.md#212-windows-分发和登录启动2026-12-26)。运行环境与客户端跟随程序，不在用户数据目录安装。[桌面入口](../../desktop/src/main/kotlin/com/henry/dalapp/desktop/Desktop.kt)通过 [WindowsLocalHost](../../server/src/main/kotlin/com/henry/dalapp/server/WindowsLocalHost.kt) 核验管道并连接，不打开宿主数据库。
- **手机接入**：[HostFleet](../../core/data/src/main/kotlin/com/henry/dalapp/storage/HostFleet.kt) 分开连接方式与宿主操作。VPS 使用现有 SSH 桥，Windows 使用[局域网 TLS 连接](../../core/environment/src/main/kotlin/com/henry/dalapp/env/DalappLanHost.kt)；两者传递同一套 `HostWire` 请求和回复，复用宿主认证、配置同步和助手分派。[首次登记](../../server/src/main/kotlin/com/henry/dalapp/server/ServerSharing.kt)由传输来源决定准入；登记顺序和信任边界见[决策 #213](DECISIONS.md#213-局域网登记与本机配对页2026-12-26)。
- **桌面窗口**：[消息页](../../desktop/src/main/kotlin/com/henry/dalapp/desktop/Messages.kt)使用 Kotlin/JVM 与 Swing，按[自有配对](#设备通信2026-12-22)或[受邀使用端授权](#使用端授权)和原助手编号持有[当前窗口的对话](../../desktop/src/main/kotlin/com/henry/dalapp/desktop/Conversation.kt)。手机和桌面共用 `:core:host` 的[分页与游标](../../core/host/src/main/kotlin/com/henry/dalapp/host/HostedChatPages.kt)、[待定操作核对](../../core/host/src/main/kotlin/com/henry/dalapp/host/HostedActionReconciliation.kt)及 `:core:environment` 的[文件变更预览](../../core/environment/src/main/kotlin/com/henry/dalapp/env/FileApprovalPreview.kt)。[文件传输](../../desktop/src/main/kotlin/com/henry/dalapp/desktop/DesktopFiles.kt)沿用宿主附件与取件协议，下载核对完整摘要后才交给[只读预览](../../desktop/src/main/kotlin/com/henry/dalapp/desktop/DesktopPreview.kt)。窗口状态、身份和交付边界见[决策 #214](DECISIONS.md#214-桌面私聊沿用宿主回执2026-12-26)。
