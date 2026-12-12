# 远程模式：接入 DSH

最后更新：2026-12-12。本文件是远程模式的唯一事实来源；决定的摘要在 [DECISIONS.md](DECISIONS.md) #9、#10。

## 1. 设定

### 两种运行位置

| | 本机模式 | 远程模式 |
|---|---|---|
| 运行在 | 手机 | VPS 或电脑上的 DSH |
| Agent | Dalapp 自研的轻量 Kotlin Agent（`agent-core`） | DSH 本身 |
| 用途 | 日常聊天、轻量任务（产品形态参照 RikkaHub） | 长任务、开发、自动化、定时任务、子 Agent |
| 手机离开后 | 停止 | DSH 继续执行，手机回来后恢复结果 |

- **不自研远程 Harness / Agent Server。** 远程能力全部由 DSH 提供。
- **本机不跑完整 DSH**（即 DSH Go 的路线：PRoot Ubuntu + Node + DSH）。原因：体积几百 MB、启动慢、常驻耗电耗内存、Android 12+ 会清理派生子进程、每次 DSH 升级都要在手机环境里重新验证。手机上本来也跑不稳长任务，这类任务交给 VPS。以后真有需要，可作为第三种运行位置加入，仍走同一个 `DshClient`，地址换成 `127.0.0.1`。
- 两种模式**统一的是展示和用户操作，不是 Agent 内部实现**。不把 DSH 的消息塞进本地 Room 消息表，也不让 DSH 的工具调用走本地 Agent。

### 身份与署名

- DSH = DeepSeek Harness，MIT。主人维护的 Fork：[Hhhhenrry-HA/deepseek-harness](https://github.com/Hhhhenrry-HA/deepseek-harness)，上游 [deepseek-ai/deepseek-harness](https://github.com/deepseek-ai/deepseek-harness)。
- Dalapp 是主人的独立产品（Koma-BY-NC-1.0），不把 DSH 说成自己的技术。对外表述用「兼容 DeepSeek Harness」，符合 DSH 的 `BRAND_GUIDELINES.zh.md`；不把 “DeepSeek Harness” 用作产品名。
- **目标：Dalapp 能连官方 DSH，不强制装主人的 Fork**；Fork 只提供额外增强。

### 接入方式

- 走 DSH Web 使用的 **Remote API**：HTTP RPC + WebSocket 多路复用流。
- **不用 DSH SDK**（`packages/sdk`）：它通过 stdio JSON-RPC 启动并持有一个 DSH 子进程，连不上已在运行的 VPS 实例。
- **不用 WebView。**
- 优先级：① 官方已有能力直接用 → ② 官方缺、确实值得做的移动端能力，写**可选**增强插件 → ③ 插件解决不了才改 Fork 核心。
- 不依赖社区移动 App 的私有后端插件，不移植它们的 UI 或代码。

### 目标工程结构

```text
app            原生 UI（聊天、设置、任务、文件、连接管理）
agent-core     本机 Agent
environment    本机执行环境、SSH
storage        本机数据与必要的客户端缓存
dsh-client     新增：DSH 连接、协议适配、会话观察、消息恢复、审批、能力识别
```

- 所有 DSH 协议差异只在 `dsh-client` 里处理，页面不直接依赖 DSH 的数据结构。
- 实例之间协议版本可能不同（App、Fork、官方各自升级），`dsh-client` 要做能力识别和版本判断，不支持的功能明确提示。
- 远程会话身份 = **运行位置 + sessionId**，不能只用 `sessionId`。切换运行位置后，旧实例迟到的响应（例如审批结果）不能作用到新实例上。

### Dalapp 现有代码需要改的地方

- [DalappViewModel.kt](../../app/src/main/kotlin/com/henry/dalapp/ui/DalappViewModel.kt) 的 `selectConversation` / `startNewConversation` 在切走时调用 `stopGeneration()`。远程模式下必须把「切走」和「停止」分开，切走只停止观察。
- `ChatUiState` 直接依赖本机 `AgentMessage` 和单个 `streamingMessage`，需要换成两种模式共用的展示模型。

### 连接状态要分清

正在连接 / 正在同步 / 已连接 / 连接中断 / 需要重新配对 / 版本不兼容。「已连接」以第一次成功读到已授权的会话列表为准，不以 socket 连上为准（参考 DSH Mobile）。

## 2. 已验证

### 版本（2026-12-12 核对）

- 主人的 Fork：`fork-v0.2.20`（`831244d075`，12-09）。与上游共同基线是 `v0.2.1-rc.2`（`687f282e86`，10-17）。
- 上游 `master`：`v0.3.0-alpha.1`（`741a7ae1a5`，12-11）。上游有 9208 个 Fork 当前分支没有的提交（含合并提交），Fork 有 54 个上游没有的提交。
- 上游从 [v0.2.3-alpha.1](https://github.com/deepseek-ai/deepseek-harness/releases/tag/dsh-v0.2.3-alpha.1)（11-22）起有**远程登录与设备配对**，[v0.3.0-alpha.1](https://github.com/deepseek-ai/deepseek-harness/releases/tag/dsh-v0.3.0-alpha.1)（12-11）起有**已登录设备管理与在线状态**。主人的 Fork 不含这两项。
- 上游远程连接说明：[packages/client/remote-connection/README.zh.md](https://github.com/deepseek-ai/deepseek-harness/blob/master/packages/client/remote-connection/README.zh.md)。要点：
  - 面向**浏览器**：一次性二维码（含 256 位凭据，默认 2 分钟有效）兑换 owner 浏览器 cookie；或带进程启动 token 的登录链接；或配对申请，由已登录设备批准。
  - 二维码要求公布地址是手机能访问的非回环地址，并通过可信 Host 检查。插件不改监听地址、不提供隧道或远程唤醒。
  - cookie 默认 30 天，绑定协议、Host 和到期时间。
  - Desktop 窗口隐藏此入口，只在 `dsh web` 下可用。
- 没找到官方原生 Android / iOS 客户端。

### Remote API 能力（读 Fork 源码确认，Android 侧均未接入）

| 领域 | 已有 | 源码 |
|---|---|---|
| 会话 | 列表、搜索、创建、改名、分支、发送、取消、重新生成、排队、附件、模型目录与切换、历史分页、跟随流 | `packages/api/session-controller/src/index.ts` |
| 工作区 | 创建、改名、删除、排序、置顶、归档 | `packages/api/workspace-controller/src/index.ts` |
| 文件 | 读、读二进制、stat、列目录、变更观察。**没有用户直接写文件的接口** | `packages/api/workspace-files/src/index.ts` |
| 终端 | 环境、shell 列表、创建、附着、重命名、关闭 | `packages/api/terminal-controller/src/index.ts` |
| 后台任务 | 列表、跟随输出、停止 | `packages/api/job-controller/src/index.ts` |
| 定时任务 | 查看、历史、修改、删除。**没找到直接的远程创建方法** | `packages/schedule/schedule/src/index.ts` |
| 长期目标 | 查看、暂停、恢复、修改 | `packages/goal/goal/src/index.ts` |
| 子 Agent | 会话、发消息、中断 | `packages/subagent/subagent/src/index.ts` |
| 用户提问 | 回答、等待 | `packages/interaction/user-questions/src/index.ts` |
| 审批 | `approval/request` 以 waterfall 转发给客户端 | `packages/api/remotes/src/remote-events.ts` |

### 行为（读源码 + 跑 Fork 自带测试）

- **发送去重**：`prompt` 带 `requestId`，宿主检查 Agent 收件箱和持久日志里是否已有同一请求，重试不会执行两次（`session-controller/src/commands.ts`）。网络中断导致结果未知时，客户端应复用原 `requestId` 重试。
- **断线恢复**：物理 WebSocket 重连后，逻辑流重新订阅；会话流先发完整替换快照（baseline），再发后续增量；序号有缺口时分页补齐（`docs/subsystems/web-client.md`、`session-controller/README.md`）。客户端**不能**把收到的文本简单拼到最后一条消息上。
- **多客户端审批**：一个待处理 waterfall 同时投递给所有 owner 客户端，采用第一个有效结果；重复或迟到的结果被忽略；新连上的 owner 客户端会收到仍在等待的请求（`packages/api/gateway/src/index.ts` 约 559–720 行）。
  - 只有 `owner` 身份的 Peer 能收到和回答，非 owner 只收广播。
  - 待处理请求只活在宿主进程里，DSH 进程重启后不保留。
- **发送与执行解耦**：消息被接收后交给宿主 Agent 执行，不依赖手机保持请求；停止是单独的 `cancel` 操作。
- **定时任务不发外部通知**（`docs/subsystems/schedule.md`）。Android 系统通知需要另做。
- **测试**：在 Fork 上跑 gateway 流、session-controller、job-controller、user-questions 四组，53 个文件、1166 个用例：1164 过、1 跳过、1 失败。失败项是 `media-references.host.spec.ts` 在本机 Windows 上创建符号链接被拒（`EPERM`），与协议无关。第一次跑时并发过高导致 3 个超时，改用 `--maxWorkers=4 --testTimeout=30000` 后消失。

```powershell
pnpm exec vitest run packages/api/gateway/tests/gateway-stream.host.spec.ts packages/api/session-controller/tests packages/api/job-controller/tests packages/interaction/user-questions/tests --testTimeout=30000 --maxWorkers=4
```

## 3. 待验证

**环境**：在一台电脑上单独起一个上游 `v0.3.0-alpha.1` 的 `dsh web` 测试实例，与日常使用的 Fork 分开，不碰正式会话。用 Android 模拟器或真机连接。先写一个最小的 Kotlin 连接验证，不做 UI。

逐项记录结果（通过 / 不通过 + 原因 + 用的接口）：

1. 原生客户端能否用官方远程登录或设备配对拿到凭据。**最大的未知**：官方方案面向浏览器 cookie，原生 App 能否正常走这条路、是否需要额外插件。
2. 不装任何第三方插件，能否读取工作区和会话列表。
3. 发消息，实时收到流式回复。
4. Web 和手机同时打开同一会话，两边发的消息互相可见。
5. 手机能否收到并回答审批和提问（取决于手机拿到的是不是 owner 身份）。
6. 手机断网、App 被杀后，DSH 继续执行；重新打开能恢复完整过程和结果，且不重复执行。
7. 哪些能力确实缺失、必须写增强插件。目前已知的候选：用户直接写文件、远程创建定时任务、Android 系统通知（宿主 → 手机推送）、DSH 重启后仍在的待处理审批。

另需确认：上游 `v0.3.0-alpha.1` 的 Remote API 与第 2 节（Fork 源码）是否一致。

验证通过 → 按官方协议开发 `dsh-client`。不通过的部分 → 只为明确缺失的能力设计增强插件。

## 4. 可参考项目

全部是社区项目，非官方。功能描述以各项目 README 为准，除特别注明外未实际运行。只参考思路与产品取舍，**不搬代码**。

| 项目 | 技术 | 许可 | 看什么 |
|---|---|---|---|
| [DSH Go](https://github.com/ccch1mneyyy/dsh-go) | Flutter + 原生宿主；本机跑完整 DSH，也连远程 | AGPL-3.0（`sdk/`、`examples/` 为 MIT）；名称与形象另有限制 | 本机 + 远程双形态的架构（[architecture.md](https://github.com/ccch1mneyyy/dsh-go/blob/main/docs/architecture.md)）；[跨宿主审批测试](https://github.com/ccch1mneyyy/dsh-go/blob/main/app/test/chat/chat_host_approval_test.dart)；[停止与重连测试](https://github.com/ccch1mneyyy/dsh-go/blob/main/app/test/chat/stop_reconnect_test.dart)（迟到的旧列表不能把已停止的任务改回运行中） |
| [DSH Mobile](https://github.com/pavel-logachev/dsh-mobile) | Kotlin + Compose + 宿主插件；0.9.3（11-08） | MIT | 移动端可靠性：发送结果未知时不盲目重发；在线以首个授权列表为准；按手机发起的任务跟踪结果并通知（`prompt-outcomes`）。已读过它的 [PromptOutcomesIntegrationTest.kt](https://github.com/pavel-logachev/dsh-mobile/blob/main/android/app/src/test/java/dev/dshmobile/app/data/PromptOutcomesIntegrationTest.kt)：覆盖重复轮询只提醒一次、服务器重启后重新同步、进程重建后恢复观察、宿主无此能力时停止观察 |
| [AI-HUB](https://github.com/WNLUO/dsh-mobile-plugin) | 独立 App + DSH 插件，Android / iOS / 鸿蒙 | 插件 MIT | 远程工作台的功能深度（Git、文件、定时任务、子 Agent、插件市场）；[移动端接口契约](https://github.com/WNLUO/dsh-mobile-plugin/blob/main/docs/mobile-api-contract.md)（配对加密、端点清单，部分字段待补）。私有协议，不作底座 |
| [DSH for Android](https://github.com/bekov001/dsh-android) | Kotlin + Compose，2.8 MB | MIT | 交互：把常用会话固定成「联系人」，优先展示需要处理的事；问题卡片在输入框上方；内置演示模式。自述未完成：手机审批、官方新版远程连接、宿主会话增删 |
| [DSH Remote](https://github.com/liaoguogang-hub/dsh-remote-public) | Kotlin + Compose，直连 DSH HTTP + WebSocket 网关，配插件 `dsh-remote-hub` | MIT | 直连 DSH 自带网关的实现方式；自述权限模式只能读不能改（DSH 未开放远程切换） |
| DSH Mobile Bridge（[介绍](https://github.com/deepseek-ai/deepseek-harness/discussions/10995)） | Android App + 微信小程序 + 中转 | 插件与中转 MIT | Noise_IK 端到端加密中转的安全设计。2026-12-12 时原仓库返回 404 |

IM 渠道（与 Dalapp 是互补关系，不在本项目范围）：主人 VPS 上已有 QQ 控制 DSH 的方案；第三方 [xmanrui/dsh-im](https://github.com/xmanrui/dsh-im)；上游实验性的 `packages/experimental/im`、`im-connector-qq`。
