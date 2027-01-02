# Dalapp 全仓架构审计与模块处置

> 历史审计。处置清单保留用于复查，当前模块与发布边界见[架构](ARCHITECTURE.md#当前实现)。

2026-12-27 · `main` / `fa3921d` · 静态审计，供主人评审。下文「现状」指这次代码基线，「处置」指建议施工时如何移交，不代表已经改完。

[依赖和交付](#依赖和交付) · [关键发现](#关键发现) · [终态技术蓝图](ARCHITECTURE.md#终态架构) · [逐模块处置](#逐模块处置) · [数据处置](#数据处置) · [分阶段施工](IMPLEMENTATION_PLAN.md)

**结论：保留产品行为与原生手机体验，改掉同一件事由不同入口各自决定的结构。** 现有系统已经有共用的模型循环、工具和双平台宿主。真正的分界在循环前后：谁接单、用哪份历史、谁能批准、出了外部影响如何确认、哪一版能交给谁。先让同一位助手在没有窗口时办完一件事，且能在另一端核对，再扩大替换。只换窗口解决不了这些问题，按文件逐行翻译也解决不了。

## 依赖和交付

**覆盖口径。** 以 Git 索引盘点 1,084 个受控文件、[全部 17 个 Gradle 模块](../../settings.gradle.kts#L23-L40)。845 个 Kotlin 文件中，608 个在 `main`、234 个在 `test`，另有 `debug`、`release`、`parityTest` 各 1 个。下表数字是生产/测试 Kotlin **文件数**，不是用例数或通过率。另查了 Android 清单和资源、Go 桥、安装脚本、Windows 安装包定义、3 条工作流、2 个 CI 辅助脚本、`tools` 下 19 个文件的归属、测试样本和设计文档。按模块依赖和关键调用链读源码，不等于逐行检查 1,084 个文件；未审计第三方压缩库内部、二进制或本机私有配置。未跟踪的样稿只作设计参考，临时原型和构建输出不算产品。

```text
箭头 = 编译时直接依赖（省略外部库，花括号表示分别依赖）
app → {runtime, environment, data, designsystem, 六个 feature, dsh-client}
每个 feature → {data, designsystem}      designsystem → model
data → {runtime, host}                  host → environment → runtime
runtime → {model, llm}                  llm → model
server → host                          desktop → {host, server}
dsh-client → 无其他项目模块
```

- **编译并不隔离。** [data](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/data/build.gradle.kts#L42-L52) 和 [host](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/host/build.gradle.kts#L13-L16) 等通过 `api` 继续导出底层模块。六个功能不互相引用是好边界，但并不防止页面直接拿到模型客户端、设备协议和执行类型。[应用装配](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/app/src/main/kotlin/com/henry/dalapp/di/AppGraph.kt#L60-L112)把这些类型和手机接单绑到了一起。
- **产物还有两条反向关系。** [桌面编译依赖 server](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/desktop/build.gradle.kts#L21-L27)，[server 的 Windows 打包配置](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/server/build.gradle.kts#L65-L92)又把桌面 JAR 放进镜像；这是分发关系，不是互相调用两个执行器。另一路是 [server 的 Linux ZIP 和双架构 Go 桥](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/server/build.gradle.kts#L32-L63) → [APK 资产](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/app/build.gradle.kts#L13-L30) → [管理手机取出并核对宿主身份](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/data/src/main/kotlin/com/henry/dalapp/storage/HostFleet.kt#L610-L625) → SSH 安装。删掉 `:server` 会同时影响电脑安装、手机构建和 VPS 部署。
- **当前没有正式的 Dalapp Web 客户端。** 仓库内的 Swing、Android Compose、DSH WebView、手机助手浏览器、离线设计稿是五种不同用途。已有网页资源不能直接算作 Windows/VPS 共用的业务前端。

## 关键发现

按「如果直接替换，用户会失去什么」排序。**阻断**表示未证明新实现满足条件前不能切换，不等于认定当前版本已经出过事故。

### 1. 助手能在页面外工作，但接单规则仍跟着聊天模块走

- 手机上，[通知快捷回复](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/app/src/main/kotlin/com/henry/dalapp/integration/NotificationReplyReceiver.kt#L43)、[计划唤醒](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/app/src/main/kotlin/com/henry/dalapp/tasks/AndroidTasks.kt#L259-L264)和[异地私聊](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/feature/chat/src/main/kotlin/com/henry/dalapp/feature/chat/LocalChat.kt#L683-L735)都进入 `LocalChat`。它有应用级实例，不要求聊天页面已经显示；问题是新入口必须依赖一个还管选中项、草稿和编辑器的功能。[手机提交事务](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/data/src/main/kotlin/com/henry/dalapp/storage/DalappRepository.kt#L625-L655)已复核助手实例、历史尾和模型，不应丢掉。
- [系统助理面板](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/app/src/main/kotlin/com/henry/dalapp/integration/AssistantPanelActivity.kt#L76-L106)是主人解锁后使用的本机界面；[使用端](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/data/src/main/kotlin/com/henry/dalapp/storage/PhoneChats.kt#L56-L112)按授权访问原私聊。两者都不是小艺的传话接口。**原助手使用自己的历史是正确行为。** 缺的是不必申请私聊阅读权就能转达一条指令的入口。
- **阻断：** 拆出接单和控制用例后，未打开页面也能提交；从别处发来问题不切换屏幕、不清空主人未发的草稿。按[外部调用](ARCHITECTURE.md#外部调用)分别检查助手实际拿到的上下文和调用方实际收到的内容。

### 2. 原请求、执行和重连已有关联，不能丢掉任何一环

- [宿主准入](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/server/src/main/kotlin/com/henry/dalapp/server/AssistantLane.kt#L635-L662)遇到已有运行号，核对来源、正文、附件等内容后返回原运行；新私聊再核对历史修订、忙闲和模型。[接单事务](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/server/src/main/kotlin/com/henry/dalapp/server/ServerStore.kt#L548-L603)关联原问题与运行。[启动恢复](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/server/src/main/kotlin/com/henry/dalapp/server/ServerEngine.kt#L52-L64)把活动轮标中断，不重播。手机则用[原问题作收据](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/data/src/main/kotlin/com/henry/dalapp/storage/PhoneChats.kt#L157-L188)。两端约束相近，持有和查询方式不同。
- [桌面](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/desktop/src/main/kotlin/com/henry/dalapp/desktop/Conversation.kt#L78-L122)在内存保留待核对操作、查原运行和历史末页；[手机托管对话](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/feature/chat/src/main/kotlin/com/henry/dalapp/feature/chat/HostedChatScreen.kt#L192-L239)同时管理页面、待确认操作与上传，[本机发件草稿](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/data/src/main/kotlin/com/henry/dalapp/storage/HostedDraftStore.kt#L28-L41)另有发送标识。只复制页面会丢掉窗口被杀后的核对依据。
- **阻断：** 由接单宿主给出权威结果，客户端保留跨重启核对所必需的关联号；发出后丢回包、关窗再开、相反审批和断电都从原操作恢复。未确认的写入或付费调用不得被一段完整的模型回复掩盖。

### 3. 已经共享的逻辑远多于模型调用，迁移成本不能只算聊天

- [模型协议分派](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/llm/src/main/kotlin/com/henry/dalapp/agent/DirectLlmClient.kt#L33-L73)、[历史投影](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/model/src/main/kotlin/com/henry/dalapp/agent/HistoryProjector.kt#L12-L60)、[压缩检查点](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/runtime/src/main/kotlin/com/henry/dalapp/agent/ContextCompactor.kt#L45-L53)、[单步重试](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/runtime/src/main/kotlin/com/henry/dalapp/agent/ModelRetry.kt#L37-L60)和[并发收尾](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/runtime/src/main/kotlin/com/henry/dalapp/agent/AgentRunner.kt#L592-L646)是不同责任。供应商专属回放现在甚至进入了基础消息投影；应移回协议适配器，不能删其行为。
- [来源决定可用工具](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/environment/src/main/kotlin/com/henry/dalapp/env/AssistantTools.kt#L89-L124)，[重答与受托交付](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/runtime/src/main/kotlin/com/henry/dalapp/agent/TurnConclusion.kt#L3-L37)、[定时判定](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/runtime/src/main/kotlin/com/henry/dalapp/tasks/ScheduledExecution.kt#L42-L60)各有成功条件。群点名、委托续办、技能、MCP、语音、绘图、网页与办公均有各自的上下文、工具和收件范围。
- **阻断：** 沿用[跨宿主独立预期](ASSISTANT_PARITY.md#逐项核对)，比较实际提供的工具、调用次数、审批、落盘与最终可取的版本，而非文字相似度。迁移某一能力必须同时交代不允许它的那些入口。

### 4. 现有权限层次有价值，万能请求包不适合继续扩张

- [HostWire 30](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/host/src/main/kotlin/com/henry/dalapp/host/HostWire.kt#L14-L78)把管理凭据、配置、聊天、审批、文件、任务、群和记忆放到同一类型。[服务端分派](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/server/src/main/kotlin/com/henry/dalapp/server/ServerEngine.kt#L88-L118)、[受邀身份复核](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/host/src/main/kotlin/com/henry/dalapp/host/ClientDirectory.kt#L192-L223)和[手机监听](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/data/src/main/kotlin/com/henry/dalapp/storage/PhoneAccess.kt#L7-L55)仍有实际的拒绝和撤权检查，不能把「类型太宽」说成「没有鉴权」。
- 自有电脑经[在线管理手机](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/data/src/main/kotlin/com/henry/dalapp/storage/OwnerBridge.kt#L21-L69)联系别家；[回程队列](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/server/src/main/kotlin/com/henry/dalapp/server/OwnerInbox.kt#L36-L88)在内存等待交接，不是目标持久接单。受邀使用端、受限 SSH、跨家委托和项目来访各有自己的权限，不能继承这条路。
- **阻断：** 新协议按调用身份和功能收窄类型，服务端仍逐项鉴权。换网后不换家，撤权时已挂起的读取也要复核。新浏览器先经管理手机同意，不能由服务器管理员登录或 Windows 本机信任推导出普通网页权限。

### 5. 文件交付和二十年可读不是同一个承诺

- [工作区选择](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/environment/src/main/kotlin/com/henry/dalapp/env/TurnWorkspaces.kt#L19-L48)、[审批前后版本核对](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/environment/src/main/kotlin/com/henry/dalapp/env/FileBatch.kt#L20-L61)、[命令冲突和收尾](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/environment/src/main/kotlin/com/henry/dalapp/env/CommandSession.kt#L49-L86)与[助手自有成品](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/environment/src/main/kotlin/com/henry/dalapp/env/WorkProductTools.kt#L25-L49)不能合并成一个任意路径工具。项目登记指向用户原目录，[移除登记](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/server/src/main/kotlin/com/henry/dalapp/server/ServerProjects.kt#L33-L49)不删除目录。
- 服务器[上传附件](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/server/src/main/kotlin/com/henry/dalapp/server/ServerStore.kt#L672-L701)有分块与接收记录，但[按回执取工作区文件](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/server/src/main/kotlin/com/henry/dalapp/server/ServerDownloads.kt#L12-L25)仍依赖原路径及摘要。它能防止交付同名错误版本，不能保证找回被覆盖的旧字节。[手机便携包](ARCHITECTURE.md#存储与便携备份)也不是整套系统的灾备。
- **阻断：** 明确收录的成品必须在改名、覆盖、源设备退役后仍能凭备份验回指定版本。历史上只有路径且原件已丢的，列明缺失，不能拿新文件冒充。详见[数据处置](#数据处置)。

### 6. 首装、升级和回收有隐藏依赖

- [新建服务器库](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/server/src/main/kotlin/com/henry/dalapp/server/ServerStore.kt#L148-L179)也会经过旧版升级步骤：[初始化先建早期结构](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/server/src/main/kotlin/com/henry/dalapp/server/ServerStore.kt#L187-L214)，再建密钥库、媒体、群副本、画像、客户端和项目。**不能先按「旧迁移」批量删除**，否则空库也缺表。Android 则有[旧库配置转移](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/data/src/main/kotlin/com/henry/dalapp/storage/SplitServices.kt#L11-L42)和[特定旧版本重置](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/data/src/main/kotlin/com/henry/dalapp/storage/DalappDatabase.kt#L414-L422)。
- [Windows 更新](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/desktop/src/main/kotlin/com/henry/dalapp/desktop/DesktopUpdate.kt#L45-L88)核对大小和摘要，但安装命令退出后即重开窗口，不能由重开证明升级成功。[Linux 部署](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/environment/src/main/kotlin/com/henry/dalapp/env/DalappHostScripts.kt#L145-L201)有部署锁和切换记录，恢复旧程序不等于恢复了匹配的旧数据。
- **阻断：** 新建库直接生成完整当前结构，单独验证新装与升级。切换必须核对新进程版本、原身份、数据和单实例。没有可用的原程序与对应数据副本，不进入破坏性步骤。

### 7. 跨端性能和验证证据不能从单测数量推断

- [手机检索](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/data/src/main/kotlin/com/henry/dalapp/storage/DalappDatabase.kt#L105-L120)按页找候选，但[原私聊观察和取历史](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/data/src/main/kotlin/com/henry/dalapp/storage/DalappDatabase.kt#L149-L153)读整条；远端是按页补读。不能照搬为每次跨语言传全量历史。流式预览、模型上下文、历史浏览需要不同的读取范围。
- [共同场景](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/runtime/src/parityTest/kotlin/com/henry/dalapp/parity/AssistantScenarios.kt#L7-L45)由 [data](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/data/build.gradle.kts#L29-L34)、[chat](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/feature/chat/build.gradle.kts#L29-L34) 和 [server](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/server/build.gradle.kts#L22-L24) 的测试源码集使用。它是可保留的独立预期，不是完整三端验收。下表 `0` 仅表示该模块没有自己的 `src/test` Kotlin 文件。
- **阻断：** 先固定同一份长历史和大附件样本、设备及对照方式，再测首屏、追平、内存、取消和包体。关键平台未运行或跳过必须单列；本次没有测量结果。

## 逐模块处置

**保留**指沿用实现；**重构**指保留可用部分并移交越界职责；**重写**指行为和验收保留、生产实现替换；**删除**只在替代物验收或产品退出条件成立后执行。批次见[施工顺序](IMPLEMENTATION_PLAN.md#施工顺序)，标号表示主要移交批次，不表示立即删除旧目录。

| 模块（生产/测试） | 主处置 | 要留下或移交的责任 | 退出边界 |
|---|---|---|---|
| [core:model](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/model/build.gradle.kts) 22/0 | 拆分重写 · P1–P2 | 身份、会话、回执、计划各归所属功能；外观与标签留客户端；[服务配置](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/model/src/main/kotlin/com/henry/dalapp/agent/AgentContracts.kt#L77-L92)与可展示模型分型 | 不让含凭据的对象穿过普通客户端契约；最后一个消费者改用新类型后删旧模型包 |
| [core:llm](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/llm/build.gradle.kts) 15/8 | 重写 · P2 | 保住 OpenAI 兼容、Responses、Anthropic、Gemini/Vertex、列模型、SSE、用量、图片和失败分类；移出 Android 专属[路由覆盖](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/llm/src/main/kotlin/com/henry/dalapp/network/NetworkRoute.kt#L16-L30) | 模拟流及异常对照通过后删 JVM 协议实现；不因移除模型包而删手机网络支持 |
| [core:runtime](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/runtime/build.gradle.kts) 51/34 | 拆分重写 · P1–P2 | 运行器只管模型步进、审批和效果收尾；压缩、计划、群、定时、委托、表达、搜索、图音、MCP、技能及各自提示归对应功能；保留可用技能原文和独立场景 | 不留第二套 Kotlin 循环、并行结论算法或按平台分叉的提示副本 |
| [core:environment](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/environment/build.gradle.kts) 55/22 | 拆分重写 · P2–P4 | 文件变更、查找、命令、产物、Office、SSH/SFTP、MCP、设备安装分别交给功能与系统适配；手动终端不借助手权 | 替代路径能报冲突、停止、未知和撤权后，移除旧执行器和仅供旧宿主的探测脚本 |
| [core:host](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/host/build.gradle.kts) 36/6 | 重构契约、重写实现 · P1/P4 | 身份、授权修订、分页、附件引用和去重语义保留；各功能发布窄命令与查询，连接处理凭据 | 全部调用方切换后删除大请求包、旧动作分派及仅为旧端保留的字段，禁做透明万能转发 |
| [server](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/server/build.gradle.kts) 65/39 | 重写 · P1–P4 | 单宿主、分助手执行、权威提交、任务与配对留在共享实现；沿用[平台分界](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/server/src/main/kotlin/com/henry/dalapp/server/ServerPlatform.kt#L6-L42)，另接 Web | 双系统安装、存储、密钥、命令与受限转发通过后删 JVM 守护进程、JDBC/JNA 专属依赖和旧分发任务 |
| [desktop](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/desktop/build.gradle.kts) 26/6 | 替代后删除 · P5 | 从 [Swing](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/desktop/src/main/kotlin/com/henry/dalapp/desktop/Desktop.kt#L110-L147)提取真实配对、续聊、操作核对、审批、文件、更新验收；交互改用同版网页，系统行为归薄壳 | 真实宿主、窄宽窗、登录自启和更新均通过后移除旧窗口、启动器、快捷方式目标及旧更新脚本 |
| [core:data](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/data/build.gradle.kts) 80/38 | 拆分重构 · P2–P4 | [仓库](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/data/src/main/kotlin/com/henry/dalapp/storage/DalappRepository.kt#L113-L162)中的业务库、授权、群、委托、任务和同步交宿主；展示偏好、系统凭据、录音播放、文件选择留 Android | 移除旧业务 DAO、执行状态和向页面导出的全套运行依赖；有展示库消费者时保留其 Room 依赖 |
| [core:designsystem](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/designsystem/build.gradle.kts) 20/6 | 保留 · P3 | Compose 主题、Markdown、图片与附件显示保留；改接展示类型，参考[待评审的设计规范](DESIGN_SYSTEM.md)对照网页 | 不承载鉴权和取件判定；解除对整个业务模型包的依赖，不把 Compose 搬进网页 |
| [feature:chat](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/feature/chat/build.gradle.kts) 97/34 | 重构 · P2–P4 | 留编辑器、消息、审批卡、阅读和预览；移走接单、计划、群点名、委托、业务重连。[浏览器](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/feature/chat/src/main/kotlin/com/henry/dalapp/feature/chat/browser/BrowserTools.kt#L13-L40)与 JS 执行留手机能力适配 | 删 `LocalChat` 中执行和 `LocalPhoneTurns` 中业务控制，不删主人面板、草稿和前台网页接管 |
| [feature:providers](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/feature/providers/src/main/kotlin/com/henry/dalapp/feature/providers/ProvidersViewModel.kt#L28-L64) 5/0 | 重构 · P3 | 保留编辑和选择；服务验证、拉模型、原助手绑定与修订进入用例 | 页面对 `DirectLlmClient` 和全仓库的直接调用退场；切换页面不串改模型 |
| [feature:memory](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/feature/memory/src/main/kotlin/com/henry/dalapp/feature/memory/MemoryViewModel.kt#L80-L106) 6/2 | 重构 · P3 | 留编辑、冲突呈现和选图；主人档案、共享与私有原文分属各自所有者 | 移除页面对存储实体和同步判定的依赖；索引可重建，不删原文 |
| [feature:extensions](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/feature/extensions/src/main/kotlin/com/henry/dalapp/feature/extensions/ExtensionsViewModels.kt#L99-L130) 7/2 | 重构 · P2–P3 | 留技能和 MCP 配置；把发现、安装、授权、失效和跨端更新交各自用例 | 改配置必须失效旧发现；退场只清所属缓存和凭据，不波及其他设备的工具 |
| [feature:environment](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/feature/environment/src/main/kotlin/com/henry/dalapp/feature/environment/EnvironmentViewModels.kt#L40-L57) 26/2 | 重构 · P3–P4 | 留扫码、系统权限、终端和文件界面；设备诊断、部署、项目授权与[待核对导入](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/feature/environment/src/main/kotlin/com/henry/dalapp/feature/environment/HostedWorkspacePendingImport.kt#L11-L38)移出页面 | 新安装方式就绪才删 Java 准备步骤；原请求结清才清旧待办，不能重传代替核对 |
| [feature:settings](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/feature/settings/src/main/kotlin/com/henry/dalapp/feature/settings/SettingsViewModels.kt#L38-L64) 16/2 | 重构 · P3 | 留系统设置、诊断、选择备份位置；服务配置、备份范围、恢复互斥交所属用例 | 移除页面直接写跨端业务偏好及仅靠界面阻止恢复并发的路径 |
| [app](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/app/build.gradle.kts#L160-L173) 80/32 | 保留原生应用、重构装配 · P3–P5 | [系统入口](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/app/src/main/AndroidManifest.xml#L54-L171)、导航、通知、前台服务、WorkManager、语音、文件提供、网络与更新留 Kotlin；改装配为一个嵌入宿主 | 不由页面启动业务；移除旧执行器注入和旧 ZIP 生产任务，仍可从手机安装 VPS |
| [dsh-client](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/dsh-client/src/main/kotlin/com/henry/dalapp/dsh/DshHttp.kt#L9-L32) 1/1 | 过渡保留、达标后删除 · P7 | 仅为[插件管理](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/app/src/main/kotlin/com/henry/dalapp/AddonRemote.kt#L20-L44)解析官方 WebView RPC；不重写为新内核模块 | [DSH 退场条件](BLUEPRINT.md#dsh-退场条件)全部满足后与专属入口一起删，绝不删除远端会话 |

### 模块以外的交付物

| 范围 | 处置与退出条件 |
|---|---|
| [Linux Go 桥](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/server/bridge/main.go#L45-L126)、[部署脚本](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/environment/src/main/kotlin/com/henry/dalapp/env/DalappHostScripts.kt#L173-L271)、[安装检查](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/environment/src/main/kotlin/com/henry/dalapp/env/DalappSshHost.kt#L356-L405) | 由原生宿主的受限转发子命令接替。保留管理员与使用端分路、固定路由、用户级服务、安装锁与在役版本核实。双架构均验证后，同批替换 APK 内包、校验目录、[手机准备向导](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/feature/environment/src/main/kotlin/com/henry/dalapp/feature/environment/HostPreparation.kt#L29-L60)和专用登录钥的受限命令，再删 Go 编译链；不改用户其他 SSH 配置。 |
| [Windows MSI](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/server/windows/Dalapp.wxs#L4-L41)、[镜像和安装检查](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/server/build.gradle.kts#L86-L181) | 沿用按用户安装、登录启动、数据与程序分离、图标和单实例目标。换为原生宿主、同版网页和 Tauri 壳；重做产物检查后删 JRE、Java 启动项与旧镜像脚本。MSI 是交付格式，不因换壳而放弃安装和更新验收。 |
| [移动网络和独立代理](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/app/build.gradle.kts#L32-L74)、分流规则、离线图表资源 | 保留代理独立进程、固定来源/摘要和随包许可；[换路](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/app/src/main/kotlin/com/henry/dalapp/network/NetworkManager.kt#L45-L94)还影响助手浏览器。ECharts、Mermaid 与其声明归手机浏览器，不随 DSH 退场，不直接移作新 Web 前端。 |
| [Gradle 和版本目录](../../gradle/libs.versions.toml)、[验证](../../.github/workflows/verify.yml#L13-L57)、[发布](../../.github/workflows/release.yml#L253-L279) | 保留 Android 工具链、统一定版和 APK/MSI 一起发布的要求。接入原生库、宿主、同版网页、受限桥、依赖清单与安装验证。Linux 包目前在 APK 内，不是独立上架项。保留 [Linux](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/.github/scripts/prepare-server-isolation-tests.sh) 和 [Windows](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/.github/scripts/windows-user-owner.ps1) 测试环境语义，不能靠跳过关键平台验收放行。 |
| [DSH 兼容工作流](../../.github/workflows/dsh-compat.yml)、[探测](../../tools/dsh-watch/probe.mjs)、[WebView 走查](../../tools/dsh-verify/webview-inspection.mjs) | 与插件目录、调试样本、专属 JS/CSS、通知测试、部署技能和发布流程里的 DSH 步骤列为一组，P7 按实际消费者清理。兼容检查不证明 Dalapp 自有 Web 可用。[通用手机走查工具](../../tools/ui.ps1)不随之删。 |
| 文档、图标、许可证、发布记录和样稿 | 保留来源与历史验收证据。现行入口说明随替换更新；旧发布说明不改写成新设计。样稿只定体验，不作为产品构建输入；[正式图标](../icon.png)则是当前桌面资源。 |

## 数据处置

**这是一张处置表，不是实机数据盘点或清空授权。** 当前零用户阶段不为旧 Dalapp 版本长期带兼容层，遵循 [#91](DECISIONS.md#91-v10-前不保留向后兼容包袱2026-12-19)。所有开发设备原件默认不动。若主人指定保留某份现有资料，只对确认的实际版本在隔离副本做一次性提取、核对与交接，不把旧类型编进日常读写；不认识的格式停下。支持真实用户后的承诺另见[数据与升级](ARCHITECTURE.md#数据与升级)。

| 对象与现状 | 切换时如何处理 | 失败和删除边界 |
|---|---|---|
| 手机[业务、配置和便携包](ARCHITECTURE.md#存储与便携备份)，另有 [Room 展示库](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/data/src/main/kotlin/com/henry/dalapp/storage/ChatPresentationStore.kt#L63-L75)、偏好与语音配置 | 按归属分别核对；保留指定助手实例、消息顺序、版本、草稿及附件引用。展示偏好仍归本机，重建检索和预览索引。备份导入不代替完整交接 | 恢复失败保留原库、原配置和文件；游标重置、待删附件与待撤权先核实再清，不能当缓存扔掉 |
| [服务器 SQLite、WAL 和凭据库](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/server/src/main/kotlin/com/henry/dalapp/server/ServerStore.kt#L119-L180)，私有目录、媒体和配置副本 | 停写并取得一致快照，不能只复制主库。对照家、助手、运行、回执、文件摘要和凭据可用性。升级原家与在新机器恢复分开 | 根目录不空却缺数据库、密钥打不开或身份变了，禁止初始化空家；卸载程序不删资料 |
| [群公开史和成员工作](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/data/src/main/kotlin/com/henry/dalapp/storage/GroupStore.kt#L126-L134)、[委托](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/data/src/main/kotlin/com/henry/dalapp/storage/Delegations.kt#L211-L272)、[计划与接续](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/data/src/main/kotlin/com/henry/dalapp/tasks/TaskStore.kt#L303-L334) | 保持群公开范围、成员与轮次关联、委托双方日志和回执、计划修订与已领取事实；切换前核对在途工作，未知单列 | 不把群工作或受托日志插入私聊；不重领、不重派、不重放旧审批。删除按所属记录释放引用，不牵连其他记录仍使用的附件 |
| Markdown 记忆、技能、附件、肖像、工作区、交付与外部项目 | 原文与收录字节为准，核对私有/共享归属和冲突版本；分清项目原目录、工具临时文件与已交付副本 | 没有可验证版本则标缺失。移除项目仅撤登记、授权和关联命令；最后引用释放后才清理受管文件 |
| 配对、模型凭据、SSH 身份、同步修订、浏览器/系统授权 | 同机升级核对原系统密钥和授权代次；异机恢复默认不激活信任或执行，重新验证和绑定；展示端不复制秘密 | 删除助手或恢复前处理系统文件授权；远端撤权以回执为准，离线保持待核对。不可移植凭据列出重配项，禁止明文降级 |
| 临时进度、订阅、进程、模型草稿、下载缓存；客户端未发草稿和已发未确认号 | 过程随运行结束释放。未发内容保留在原客户端；未确认号按原身份核对至结清。已确认的任务跨窗输出只供同次接续 | 不恢复连接、进程和审批权，不把未知请求改成新单。清缓存不能清用户草稿或覆盖原件 |
| DSH 的本机设备簿、网页状态、插件与远端资料 | 过渡期原样隔离；达标退出时告知范围、处理进行中的操作，只清 Dalapp 内确认专属的状态 | 不把 DSH 的会话、文件、插件或授权导入 Dalapp；不清其他网页、系统浏览器或远端数据 |

**删除旧结构的顺序。** 先证明当前格式可独立新建并完成上述核对，再随原实现退役旧 Room 迁移和重置、[V5 导入分支](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/data/src/main/kotlin/com/henry/dalapp/storage/DalappBackupManager.kt#L34-L36)、服务器历史建表链和旧版专属样本。通用的损坏拒绝、清理中断恢复、授权不复活、外部协议和行为测试必须保留。删的是代码和仅服务旧版的仓库样本，不是设备上的数据库、备份或用户文件。
