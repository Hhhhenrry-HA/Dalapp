# 技术决定记录

按时间追加，新的在下面。每条写清：决定了什么、为什么、依据链接。被推翻时不删除，在原条目下注明「已被 #N 取代」。

## 1. 模型列表鉴权默认 Bearer，原生鉴权可选（2026-12）

- 拉模型列表时默认 `Authorization: Bearer`，因为主人主要用中转；Anthropic 和 Google 可以在供应商设置里切换为原生鉴权（`x-api-key` / `x-goog-api-key`）。
- 字段 `ModelListAuth`，随 `provider_profiles` 存入数据库，迁移是 3→4（尚未发布，见 STATUS）。
- **聊天请求**不跟随这个设置，仍按协议原生鉴权。主人说没遇到过需要 Bearer 的情况，暂不做。

## 2. Anthropic 模型列表分页（2026-12）

- 请求带 `limit=1000`；`has_more` 为 true 时用 `after_id` 翻页。游标优先取 `last_id`，没有就取本页最后一个 id，因为部分网关不返回 `last_id`。游标重复时报错，不死循环。
- 依据：官方默认每页 20 条（[List Models](https://platform.claude.com/docs/en/api/models/list)）。
- 只有返回 Anthropic 格式（含 `has_more`）的接口会翻页；中转返回 OpenAI 格式，仍一次请求。

## 3. Anthropic 缓存使用 4 个断点（2026-12）

- 工具末项、系统提示、本次请求末尾、**上一次请求末尾**（最后一条助手消息之前的最后一个可缓存块）。
- 原因：每个断点读缓存时只向前回溯 20 个位置；一轮新增内容超过 20 个位置（多图工具结果、长串思考与工具交替）时，只靠末尾断点会错过上次的写入。
- 依据：[Prompt caching](https://platform.claude.com/docs/en/build-with-claude/prompt-caching)，上限 4 个断点。
- 对话第一轮没有助手消息，只打末尾一个。

## 4. 工具结果里的图片暂不挪进 `tool_result`（2026-12）

- 现在放在同一条 user 消息里、`tool_result` 之后，API 不报错。
- 挪进 `tool_result` 内部更准确，但不确定各家中转都支持，暂不改。

## 5. 依赖注入选 Metro（2026-12-11，待验证）

- 选 Metro 而不是 Hilt。
- Hilt：Dagger 2.60 用 Kotlin 2.3.21 构建，读不了 Kotlin 2.4 元数据（[dagger#5177](https://github.com/google/dagger/issues/5177)），只能靠手动给 KSP 加 `kotlin-metadata-jvm:2.4.0` 绕过；2.61 的发布说明里没看到原生支持。Dalapp 用 Kotlin 2.4.21，选 Hilt 等于降版本或挂补丁。
- Metro 1.6.1（2026-12-02）：Kotlin 编译器插件，不走 KSP；兼容表写明 2.4.20 由 1.2.0 起支持（[compatibility](https://raw.githubusercontent.com/ZacSweers/metro/main/docs/compatibility.md)）；缺依赖编译期报错；有 `metrox-viewmodel-compose`。
- 不选原项目的 Koin：依赖错误到运行时才暴露。
- **状态：待验证。** 2.4.21 不在兼容表里，按文档会落到 2.4.20 的兼容实现，必须实际编译确认。验证内容见 STATUS「下一步」。验证不过再议 Hilt。
- **验证结果（2026-12-12，分支 `spike/metro`）：编译期部分通过。**
  - Kotlin 2.4.21 + AGP 9.4.0 + Metro 1.6.1 + `metrox-viewmodel-compose` 正常编译，68 个测试通过，release 打包通过。
  - 删掉 `WebToolsClient` 的提供方后，编译报 `[Metro/MissingBinding]`，并给出完整依赖链（`viewModelProviders → DalappViewModel → WebToolsClient`）。
  - 写法要点：图的创建用 `createGraphFactory<AppGraph.Factory>().create(app)`；Metro 会自己在 companion 上生成创建方法，手写同名 companion 方法会冲突。
  - 开 R8 能打出包（2.7 MB），但 R8 移除了 284 个 JSch 类；JSch 靠反射加载加密算法，SSH 很可能在运行时失败。这是 R8 本身的问题，与 Metro 无关，见 #7。
  - ~~未验证：真机运行。~~ 2026-12-12 主人真机确认能启动、能聊天，已合并进 `main`。

## 6. 先重做架构，再补功能（2026-12-11）

- 主人确认：先按 ARCHITECTURE 的目标结构重组，迁移期间不加功能、不改行为；之后在新结构里补 FEATURE_GAPS 里的功能。

## 7. 开 R8 需要先补 keep 规则（2026-12-12）

- 试开 `isMinifyEnabled = true` 时，R8 移除了 284 个 JSch 类，JSch 的 jar 里没有自带 keep 规则。
- 开 R8 时必须一起做：补 JSch（以及 BouncyCastle、kotlinx.serialization 等反射用法）的 keep 规则，并在真机上验证 SSH、备份、各家协议都能用。
- 目前 release 仍是 `isMinifyEnabled = false`。

## 8. 有子表的父表禁止用 `OnConflictStrategy.REPLACE`（2026-12-12）

- SQLite 的 REPLACE 是先删旧行再插入，会触发子表的 `ON DELETE CASCADE`。曾因此导致切换模型后整段聊天记录被删。
- 有外键子表的父表（`conversations`、`provider_profiles`，以及以后新增的）一律用 Room `@Upsert`。没有子表的表用 REPLACE 不受影响。
- 由 `ParentUpdateKeepsChildrenTest` 守护；新增父表时在该测试里加一条。
- 依据：[SQLite ON CONFLICT](https://www.sqlite.org/lang_conflict.html)。

## 9. 远程模式接入现有 DSH，不自研远程 Harness（2026-12-12）

- 本机模式用 Dalapp 自研的轻量 Agent；远程模式连接 VPS 或电脑上的 DSH（DeepSeek Harness），走 DSH Web 用的 Remote API，不用 DSH SDK、不用 WebView。
- 优先连官方 DSH，不强制装主人的 Fork；官方缺的能力再写可选增强插件。
- 依据、已验证项、待验证项、参考项目见 [DSH_REMOTE.md](DSH_REMOTE.md)。

## 10. 本机不运行完整 DSH（2026-12-12）

- 不走 DSH Go 那种「PRoot Ubuntu + Node + DSH」的本机路线：体积、启动、耗电和系统清理子进程的代价都压在日常聊天上，而长任务在手机上本来跑不稳。
- 以后需要时作为第三种运行位置加入，复用 `DshClient`。详见 [DSH_REMOTE.md](DSH_REMOTE.md) 第 1 节。

## 11. 原生客户端用启动令牌换浏览器 Cookie 登录 DSH（2026-12-12，已实测）

- 首选 `GET /?token=<启动令牌>`，从 303 响应拿 `dsh-auth-*` Cookie（30 天，Host 重启后仍有效），之后 RPC 走 `POST /api/<ns>/<method>`，流走 WS `/api/remote.mux`。
- 不用 `/connect`：它的 Cookie 绑定内存里的 Peer，WS 断开即失效，每个 Peer 只允许一条 WS。
- 备选：配对码 `/pairing/*`，不需要复制令牌。
- 依据见 [dsh-protocol-notes.md](dsh-protocol-notes.md) 第 1 节。
- **实测（2026-12-12，上游 v0.3.0-alpha.1）**：通过；DSH 重启后旧 Cookie 仍可用。见 [DSH_REMOTE.md](DSH_REMOTE.md) 第 3 节。

## 12. 远程模式只用官方 Remote API，暂不写增强插件（2026-12-12）

- DSH_REMOTE 第 3 节 7 项实测全部通过：登录、列表、流式、多端互见、审批与提问、断线恢复与不重复执行都由官方 API 完成。
- 原以为缺失的「远程创建定时任务」「切换权限模式」在上游 v0.3.0-alpha.1 已有。
- 确实缺的只有「推送通知」和「用户直接写文件」，做到对应功能时再决定是否写插件。
- `dsh-client` 先作为纯 Kotlin 模块（OkHttp + kotlinx.serialization），不依赖 Android，便于在 JVM 上直接连真实实例测试。

## 13. 架构迁移第一阶段的切法（2026-12-12）

- **模块**：`agent-core` 拆成 `:core:model`（领域模型、历史投影、模型能力）、`:core:llm`（四家协议、传输、SSE）、`:core:runtime`（Agent 循环、提示词、MCP、联网、生图、技能）；`environment`、`storage` 挪到 `core/` 下改名 `:core:environment`、`:core:data`；新增 `:core:designsystem`（主题、Markdown、附件组件）。包名不变，只挪文件，备份格式不受影响。
- 依赖方向：`model ← llm ← runtime ← environment ← data`；`designsystem` 只依赖 `model`，所以主题改为接收外观参数，不再接收 `AppSettings`；外观枚举挪进 `:core:model`。
- `:core:llm` 里按厂商分子包（ARCHITECTURE 写的 `openai/`、`anthropic/`、`google/`）**暂不做**：协议文件之间共享大量 `internal` 工具函数，分包要把它们改成 public，收益小。
- **导航**：Navigation 3（`navigation3-runtime/ui` 1.2.2），`Route` 密封接口 + `AppNavigator` 保持原返回栈规则（单元测试覆盖）。返回栈仍只在内存里，与改版前一致。
- **ViewModel**：拆成每页一个（聊天、外壳、供应商、记忆、技能、MCP、诊断、备份、外观、执行环境、终端、工作区）。跨页共享的状态放进 `:core:data` 的 `session` 包（`SettingsState`、`ChatSession`、`ExecutionEnvironments`、`SkillCatalog`、`McpToolbox`、`UiMessages`、`GenerationState`），由 Metro 依赖图按进程单例提供，挂在进程级协程作用域上。ViewModel 之间不互相依赖。
- ViewModel 仍是 Activity 作用域（不用 Navigation 3 的页面级 ViewModel 装饰器），所以终端离开页面不断开、聊天生成不受页面切换影响，与改版前一致。
- **功能模块（`:feature:*`）暂未拆成 Gradle 模块**：ViewModel 已按 `feature/<名字>` 包分好，页面文件仍在 `ui/screens`。下一步把页面和 ViewModel 一起挪进各自的 Gradle 模块；要先把 `UpdateChecker`、`MediaServices` 这类 app 专属依赖抽到合适位置。

## 14. 六个功能模块（`:feature:*`）的划分与边界（2026-12-12）

- 建 6 个独立 Android Library Gradle 模块：`:feature:chat`（聊天、消息搜索）、`:feature:providers`（供应商与模型预设）、`:feature:memory`（记忆与人设）、`:feature:extensions`（技能、MCP 服务）、`:feature:environment`（执行环境、终端、工作区）、`:feature:settings`（外观与交互、联网/生图/语音、备份与恢复、用量与日志）。
- **编译器强制边界**：每个 `:feature:*` 只依赖 `:core:data` 和 `:core:designsystem`，不依赖其他 `:feature:*` 或 `:app`。跨功能共享的 UI（`SubPageScaffold`、`SectionCard`、表单输入组件、`ModelCapabilityBadgesRow`）挪入 `:core:designsystem`；附件导入/相册保存/TTS 朗读（`MediaServices`）挪入 `:core:data`。
- **导航解耦**：`Route` 与 `NavDisplay` 留在 `:app`；`ChatScreen` 不再直接引用 `Route`，改收 `onOpenWorkspace` / `onOpenPresets` 两个回调。`:app` 只剩组装：Application、Metro `AppGraph`、`MainActivity`、路由、外壳（`ShellViewModel`、`DalappDrawer`、`SettingsHubScreen`）和版本更新（`UpdateChecker`/`UpdateDialog`）。
- 原来的合并文件 `SearchCapabilitiesBackupScreens.kt` 和 `SecondaryScreens.kt` 已拆回每页一文件。`ChatScreen.kt`（约 1850 行）和 `PresetsScreen.kt`（约 1200 行）暂保持整文件，避免与模块迁移混在一起改。
