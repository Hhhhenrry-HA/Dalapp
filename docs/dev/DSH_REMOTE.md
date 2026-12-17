# 远程模式：接入 DSH

最后更新：2026-12-17。本文件记录远程模式第一版（原生协议直连）的实测事实、协议笔记与边界；2026-12-13 确定的长期产品与技术蓝图（远程改以复用官方 DSH Web + Dalapp Mobile UI 插件 + Android 原生外壳为主）见 [BLUEPRINT.md](BLUEPRINT.md) 与 [DECISIONS.md](DECISIONS.md) #16。旧决定的摘要在 [DECISIONS.md](DECISIONS.md) #9、#10、#15。

## 登录与设备切换（2026-12-17）

当前入口见[移动交互规范](MOBILE_UX.md#功能入口与返回)。Android 35 只读模拟器通过临时回环网页验证了新建本机草稿、添加设备、返回本机、重开设备和切回本机的路径。新装调试版在「执行环境」页可直接添加 SSH 服务器或登录 DSH。带有 SSH 配置的签名预览实测取消登录回到执行环境，从远程切回本机后原 SSH 选择和未发送草稿均保留。只验证了入口和设备留存，未用真实令牌或执行配对。下文第一版的模式切换属于早期原生协议界面。

## 任务提醒与文件交付（2026-12-17）

- 只在启用通知并授予 Android 权限后，跟随保留的官方 WebView 同源连接。`sessionStatus/follow` 用 `completedTurn` 推进识别新结束的轮次，初始及重连基线不提醒。结束不代表成功，`failed` 为真时显示错误。缺少接口时不会根据运行状态推断结束。
- 每 8 秒通过 `session/list` 发现运行中的会话，用 `session/observeState` 读取 `pendingInput` 的审批或输入状态。相同会话中同时存在的同类请求合并提醒，短暂请求可能漏报。未订阅会登记审批答复方的 `$events`。模拟流验证了首次连接、结束、撤销观察及关闭页面。后台暂停或进程退出后无法保证提醒。
- 点击通知只打开匹配的已保存设备。当前未核实到官方 Web 直接打开指定会话的接口，页面提示手动选择。文件菜单下载边界见[决策 #43](DECISIONS.md#43-本机对话与文件交付2026-12-17)。
- API 35 模拟器的 Debug 版连接隔离 DSH Web 和本地模拟模型。发起任务、结束任务和触发已有待输入请求后，核对 Android 通知数量增加。在已配对的主文档通过同源 Blob 模拟下载，Android 原生预览保留了中文文件名及正文。未逐项手测官方文件菜单或真机后台送达。

## 局域网直连

手机与电脑网络互通、DSH 监听电脑的局域网地址时，可用 10/8、172.16/12、192.168/16 的 IPv4 地址。裸内网 IP 加端口默认 HTTP，显式 HTTPS 保留。首次登录可粘贴完整链接，设备只保存根地址。HTTP 未加密，仅适合可信局域网。其他地址默认 HTTPS，调试专用回环入口规则不变。

2026-12-16 在 API 35 模拟器正式包中输入 `10.0.2.2:49531`，宿主机临时页面收到 GET / 并返回 200。未实测家用网络的 DSH 登录。

## 设备首页自动重连（2026-12-17）

[决策 #50](DECISIONS.md#50-本机模型重试与设备首次连接2026-12-17) 限定了可自动重连的场景。API 35 只读模拟器通过 `10.0.2.2:47900` 访问临时根页。前两次 GET 均返回 503 并要求等待 3 秒。首次等待期间切到桌面，没有新增请求。返回后重试，第二次与第三次间隔约 3.06 秒，第三次返回 200 并正常显示。实测范围为 Android 外壳的首页加载，未向 DSH 宿主发消息。

## 设备页恢复（2026-12-16）

API 35 只读模拟器、Android WebView 124.0.6367.219、Dalapp Debug。页面留存策略见[决策 #38](DECISIONS.md#38-设备页留存和断线2026-12-16)。

- 临时 HTTP 页面按 401、403、503、200 依次返回。普通 401 优先重新登录，403 和 503 提供重新连接。每次重连各产生一个请求。飞行模式保留页面并显示离线，恢复网络后提示核对发送状态。取消重开没有新增 GET。两页切换没有额外加载，第三页取消保留原两页，确认后仅新页加载一次。终止两页共用的 WebView 渲染进程后，用户手动重开恢复，应用主进程未变，原本机历史仍在。
- 隔离的官方 DSH 0.3.0-rc.1 与临时模型。桌面批准配对前仍为 401，通过后自动登录并经冷启动复核。Android 允许一次，宿主仅写入一次。第二次请求时让手机休眠，桌面拒绝，唤醒后旧审批消失，没有第二次写入。
- `--regression --dual --files` 通过。输入后断线再恢复，未点发送前宿主条数不变。流式中途切断手机链路，电脑继续完成 40 段，恢复后手机仅显示一份完整回复。单独暂停宿主到手机的响应，待宿主完成再断开，重连后只有一问一答。系统选择两个文件时保留输入，明确发送一次，宿主的两个文件名、字节数和 SHA-256 与原件相同。均未连接用户电脑的 DSH 或真实模型。
- `--layout --landscape-ime` 通过。360 dp、700 dp、960 dp 和 800×360 横屏均能编辑，键盘上方可点发送。调节与加号不主动唤起键盘，输入时点加号可打开附件菜单。从工作区连续两次边缘返回仍在原会话，草稿不变。
- `--reply-menu --rich-markdown` 通过。字号 16 → 20 → 16，长按和更多打开回复菜单。切模型、关闭抽屉及短时切本机保留输入，冷启动恢复设备和会话。中文正文换行，宽表和关闭换行后的代码块各自可横滑，整页无横向滚动。富文本会话弹出键盘时输入框和发送按钮均可点。
- 在两个独立的 DSH 宿主上各建一段名为 `TwinThread` 的会话，输入不同草稿。A 收到审批时，来回切换两次，B 始终只显示自己的正文和草稿。A 拒绝后原草稿恢复。A、B 各有 2 条和 1 条预期提问，均未发送草稿或写入测试文件。
- 360 × 800 dp、深色、系统字号 200%、动画时长缩放为 0 时复测 `--regression --dual`。滚动设备表单和欢迎弹窗后可进入原会话。修复白底浅字及按钮裁切后，拒绝、允许一次两个按钮的上下左右边缘均能命中。审批、锁屏、未发送草稿、流式断线、丢失确认均通过。实现见[决策 #40](DECISIONS.md#40-设备页的主题和大字适配2026-12-16)。
- 压力复测出现过系统焦点事件超时，采样时主线程正在附加 Compose 语义节点，主机可用内存一度不足 300 MB。分开执行后双端用例通过。单次采样不足以判断根因，真机流畅度仍待实测。

## 插件清单参数（2026-12-16）

[0.2.2-rc.5 的 listBundles](https://github.com/deepseek-ai/deepseek-harness/blob/dsh-v0.2.2-rc.5/packages/boot/plugin-manager/src/index.ts#L499-L504) 无参数，[网关](https://github.com/deepseek-ai/deepseek-harness/blob/dsh-v0.2.2-rc.5/packages/api/gateway/src/index.ts#L1639-L1655) 会将多传的 options 判为 gateway/arguments-invalid。[0.3.0-rc.1](https://github.com/deepseek-ai/deepseek-harness/blob/dsh-v0.3.0-rc.1/packages/boot/plugin-manager/src/index.ts#L526) 的 options 可省略。统一发送空参数对象，由 Dalapp 按名称筛选。已核对两版源码，未连接用户 VPS。403、404 和 RPC 失败分开提示。

## 首次连接与增强功能

本地修订（尚未发布）在成功读取目录与设备清单、但所有核心项均未列出当前版本时，首次进入会自动说明当前版本和目录所列版本。可返回对话或重新检查，不显示无效的授权按钮。已装项保留启停和异常信息。关闭说明不会改变维护授权。网络失败时先检查来源和远程连接。

首次登录或从已有设备升级后，兼容的远程设备会询问是否允许 Dalapp 维护服务。无需删除旧设备或重新配对。点「准备并进入」后，自动安装缺失的移动端体验、工作区、编辑重发与重新生成、上下文压缩模型。选择「稍后再说」仍能聊天；需要时从右上角「更多操作」→「Dalapp 服务」→「授权维护」。Exa 和回复交付在「可选功能」里单独选择。服务设置中可更换来源或停止维护，停止维护不卸载组件。

连接、重新加载页面和切回设备时以真实清单为准。已停用项只在管理菜单中手动启用；主动从 Dalapp 卸载的核心项可以用「修复服务」补回。仅对授权来源中启用且可管理的归档按更高兼容版本更新，其他安装来源不自动接管。服务需处理时，点设备名旁独立的「Dalapp 服务」按钮可直接检查。安装工作区后若原页面尚未读到新配置，先保存草稿，再刷新页面即可在「添加工作区」中创建项目或打开已有目录。详见 [决策 #30](DECISIONS.md#30-远程服务按设备持续维护2026-12-15)。

应用已预置 [dsh-plugins 公开目录](https://raw.githubusercontent.com/Hhhhenrry-HA/dsh-plugins/main/catalog.json)，手机与远程 DSH 都需要能直接访问该来源。需要镜像时可按设备设置来源，构建时也可用 `-PdalappCatalog` 覆盖。新版在同一目录优先读取 `catalog-v2.json`，仅 404 回退 `catalog.json`。授权地址仍为原地址。旧版只读取 `catalog.json`，仅识别列出的版本。两个目录共用归档，部署时先放新归档，保留历史包，再同步两份目录。随包快照来自 v2，下载失败时不依据快照安装。

本次从线上原始 v1 目录及所引用的六份归档构建，运行 `python tools/dsh-verify/build-range-feed.py <原始目录> build/range-feed`。脚本核对原包摘要及清单，对三项锁定 rc.1 的插件递增版本并修改引擎范围，其他三包保持原样。后续从插件源码重新构建时须在源清单保留对应引擎范围。

本地复测使用全新只读 `dalapp_test`，指定 `ADB` 和 `DALAPP_CATALOG_DIR`（指向上述构建目录），`DALAPP_PREVIOUS_APK` 指向上次带增强功能引导的 `addons-7069931` Debug 包，清除环境变量 `DALAPP_MOBILE_PLUGIN`，运行 `node tools/dsh-verify/webview-fixture.mjs <官方 bin.js> <模拟器序列号> --regression --addons`。仅在测试期间把回环 47811 和 47812 转发给这台模拟器。使用临时 DSH_HOME、服务用户目录、模拟模型与本机静态目录。

## Android 体验版与尺寸验证

安装 Debug 后从左上角菜单进入「本机 · 切换设备」→「添加设备」，粘贴手机可访问的 DSH 根地址或登录链接，点「保存并连接」。根地址首次连接时在电脑上核对配对码并批准。连接已有 DSH 无需配置本机模型。基础样式与可选插件职责见 [决策 #26](DECISIONS.md#26-调试包自带远程触控样式2026-12-15)。

底部操作与返回规则见 [决策 #27](DECISIONS.md#27-手机输入栏按需展开系统返回不切设备2026-12-15)。要回本机，点设备名所在行右侧的「更多操作」→「本机」。

在下述隔离环境中启用 Android 手势导航，设置 `DALAPP_ZH=1`，不设置 `DALAPP_MOBILE_PLUGIN`，单独运行 `--regression --layout --landscape-ime`。Android 35、WebView 124、浅色中文界面使用长模型名和推理选项。360、701、960、800 CSS px 宽度下，从单行输入卡上沿到 WebView 底部均为 60 CSS px，页面没有横向溢出。360 × 800 的手机占整屏 7.5%，系统手势栏另计。系统键盘弹出后，竖屏和横屏的可视高度分别约 396 和 82 px，编辑器和发送键均可点。手机进入工作区文件列表后，左边缘右划回原会话，再划一次保留远程页面与草稿。测试结束还原窗口尺寸。折叠屏只模拟展开宽度。

浅色模式下无插件的 `--dual --files` 通过。另设置 `DALAPP_MOBILE_PLUGIN` 后以 `--regression --reply-menu --rich-markdown` 验证插件与内置样式共存，字号、长按、模型选择、返回、设备切换、冷启动、表格和代码横滑均通过。

## Android 远程交互性能回归

沿用下节的隔离测试条件，设置 `DALAPP_MOBILE_PLUGIN`，通过 `DALAPP_CURRENT_APK` 指定被测包，分别设置独立 `DALAPP_WEBVIEW_ARTIFACTS`。运行 `node tools/dsh-verify/webview-fixture.mjs <官方 bin.js 路径> <只读模拟器序列号> --regression --perf`。对比时同一 AVD、相同分辨率/密度、相同插件，避免同时构建。只对已进入会话的手机链路按方向各增加一半延迟；不是公网丢包、限速或真实 VPS。每个 0/150/300 ms 附加 RTT 档各开关两个菜单 3 次、发送 1 次，最后查宿主记录。结果在 `measure.json`。

`dom` 是从 WebView 抬手事件时间戳到观察到菜单展开或官方提交状态的毫秒数，`nextFrame` 是此后首个绘制前回调，`bubble` 是用户气泡进入 DOM；不等于物理呈现时间、真实网络 RTT 或模型首字。`heights` 是键盘期间可见视口高度序列，`tasks` 是长任务耗时。长动画帧观察仅在 WebView 支持时有效。失去响应时先查 `dumpsys activity lastanr` 和 `dumpsys dropbox --print data_app_anr`，不要将超时样本当成成功操作。

2026-12-15：Android 35、WebView 124、SwiftShader 软件渲染、720×1600 @ 320 dpi、移动插件与临时官方 DSH 0.3.0-rc.1。被动长帧观察法两轮同条件对照，合并各档取中位数（基线 `original360`/`repeatOld`，本次 `check360`/`repeatNew`）。每版加号和调节分别 18 次、发送 6 次：

| 从抬手到 | 基线 ms | 本次 ms |
|---|---:|---:|
| 加号 click / 菜单 DOM / 随后帧回调 | 61.5 / 173 / 347.5 | 29.5 / 144.5 / 319 |
| 调节菜单 DOM / 随后帧回调 | 151 / 286.5 | 84 / 265.5 |
| 提交状态 / 用户气泡 | 914 / 2876 | 690.5 / 2543 |

键盘一开一关的可见高度变化由 3–4 次减为 2 次。加号 DOM 和发送的两轮结果方向不一致，不能据此认定整体渲染或网络稳定提速。早期持续请求帧的探针下两次返回键触发 ANR，主线程采样在 `DrawFrameTask::drawFrame`；改用被动长帧观察并等菜单渲染两帧再返回之后的成对回归未再现，不能证明根因已消除。下一轮需真机 Perfetto 分析 UI / RenderThread / WebView，并单测长会话滚动与流式代码高亮。

第二轮（2026-12-16，`-gpu host`，1080×2400 @ 420 dpi，其余同上）：

- **ANR**：两次 ANR 都出在 SwiftShader 软件渲染下，主线程阻塞在 `DrawFrameTask::drawFrame`。改用主机 GPU 后，新旧版共跑 17 次，`dumpsys activity lastanr` 均为空。判断为软件渲染导致，不是应用卡死。
- **发送丢失（第一轮改动引入，已修复）**：第一轮原生单击判定扩大到整组工具按钮，包括发送。WebView 的兼容 click 比抬手晚约 600 ms，而 Dalapp 先收起键盘，发送键随之下移，click 落到编辑区，消息没有发出。此时宿主收不到请求，草稿保留。修复后提前收键盘只限加号和调节，这两个由 Dalapp 在抬手时直接点击。修复版连续 5 次全部通过。
- **中位数**：基线 12 组，修复版 15 组。从抬手算起，加号 click 46 → 27 ms，调节菜单 123 → 90 ms，发送进入提交状态 526 → 358 ms，用户气泡 2152 → 1781 ms。键盘一开一关的视口变化从 5 次降到 2 次。加号菜单 DOM 无变化（126 / 128 ms）。
- **发送时间线**：送出前约 150 ms 的长帧来自官方编辑器 `onbeforeinput`。抬手后最大块是官方 `#root.onclick`（提交）和随后 `WebSocket.onmessage` 的投影更新，每次 150–450 ms，都在官方脚本内。
- **长会话**：`--long` 预置 40 轮。每轮含 30 个函数的 Python 代码块和表格，最终 100 行、约 4 700 个节点。之后测 14 次上滑、18 次下滑、调节菜单开合，再发一条 160 行流式代码。上滑时 `scroll` 事件间隔中位 82 ms，p95 213 ms；最大长帧 1.4 s，出在官方 `DIV.onscroll` 加载历史时。调节菜单状态在 15–35 ms 内变化，但其后的首帧需 500–700 ms，主要是全页样式与布局。流式长代码阶段长帧总计约 15 s，单帧最长 2.6 s。
- **对照**：同一长会话下禁用 Dalapp 全部注入样式，上滑间隔中位反而为 115 ms，流式阶段长帧总计 16.7 s，说明主要成本不在 Dalapp 样式。给聊天行加 `contain: layout style`，上滑最大长帧从 1.4 s 降到 0.77 s，p95 从 213 ms 降到 142 ms。但流式阶段几乎不变，而且这会改变官方滚动锚定所依赖的几何，单次对照不足以支持上线，暂不采用。

第三轮（2026-12-16，同上 GPU 配置，各 1 次）：区分“会话长”和“内容重”。`DALAPP_LONG_KIND=work` 每轮先做 4 次只读工具调用（完成后由官方折叠），再给一段普通回答和 6 行代码；默认 `code` 每轮只有一段长回答（30 函数代码块与表格），官方折叠收不掉。`DALAPP_LONG_TURNS` 控制轮数。

| 会话 | 已载入行 / 节点 | 调节菜单首帧 | 首次上滑最大长帧 | 二次上滑最大长帧 | 流式 160 行代码：长帧总计 / 最大 |
|---|---|---:|---:|---:|---:|
| 工作型 5 轮 | 39 / 1 230 | 约 160 ms | 288 ms | 196 ms | 10.5 s / 1.5 s |
| 工作型 40 轮 | 72 / 2 208 | 约 230 ms | 506 ms | 484 ms | 15.1 s / 3.6 s |
| 纯代码 40 轮 | 100 / 4 670 | 约 550–620 ms | 843 ms | 804 ms | 17.6 s / 2.7 s |

- 官方分页只载入一部分：工作型 40 轮实际只渲染 72 行。折叠后的过程行设为 `hidden="until-found"`，不参与排版。
- 同等轮数下，代码与表格多的会话，点按首帧慢 2–3 倍，滚动峰值高约 1.7 倍。同类工作会话从 5 轮到 40 轮，各项增长 1.4–2 倍。
- 二次滚动与首次相差不大，长帧主要是全页样式与布局（`style` 占长帧大部），不是代码首次进屏的高亮。第二轮“首次高亮导致”的推测不成立。
- 无论历史长短，流式长代码都是最重的场景。

### 屏幕外回复渲染对照（2026-12-16）

Android 15 只读模拟器，WebView 124，主机 GPU，同一 Debug 包和移动插件。两次独立会话各预置一轮起始消息、50 轮纯文字答复和 200 次只读工具调用。上翻后有 18 条未折叠助手回复。对这些行临时应用 `content-visibility: auto` 和 `contain-intrinsic-size: auto 200px`，按关开开关、开关关开顺序测量。首次启用时浏览器的 `contentvisibilityautostatechange` 分别报告跳过 11、12 条。移除规则时恢复事件不完整，重新开关后的事件数不能当作跳过总量。第二次运行另核对了计算样式。

| 观测量（毫秒） | 关闭 | 开启 |
|---|---:|---:|
| 空闲时点调节至下一次 rAF 中位数，各 16 次 | 345.5 | 365.5 |
| 连续 20 次工具调用任务期间同一指标，各 6 次 | 761 | 698 |
| 任务期间最慢一次 | 1063 | 1786 |
| 上翻每组四次滑动的最大长帧取中位数，各 4 组 | 189 | 170.5 |
| 回滑同一指标 | 143.5 | 133 |

rAF 在绘制前触发，长帧峰值有波动。任务期间按相反顺序测试，后测会多一轮历史。四次任务前后，首条阅读锚点标识和纵坐标一致。第二轮底部追加回复后距底部为 0 / 1 CSS 像素。动态撤掉规则一次使同一锚点移动 299 CSS 像素，无法推断固定开启时会跳动。未测冷启动即启用、启用时翻页、横竖屏、文字选择及折叠切换。原始样本在本地 `.uitest/perf-vps/{cvTrial,cvReverse}/cv.json`。

### 小白盒助手同环境对照（2026-12-16）

同一只读模拟器、WebView 124、主机 GPU。SillyTavern 1.18.0 用临时数据目录启动，LittleWhiteBox 助手在 WebView Shell 中打开，接本地模拟模型（同样每轮 4 次只读工具 + 纯文字答复，原生 tool calling）。预置 50 轮，助手在第 30 轮自动压缩历史一次。小白盒的模型循环与工具执行都在浏览器内运行，DSH 在服务端。

| 观测量（毫秒） | DSH + Dalapp | 小白盒 |
|---|---:|---:|
| 空闲点按至下一次 rAF 中位数（各 16 次） | 345.5 | 20 |
| 连续 20 次工具调用期间点按（各 12 / 6 次）中位数 | 约 700–760 | 101 |
| 上下翻历史时 >50 ms 长帧 | 每组最大 130–190 | 0 |
| 初始渲染元素数 | 约 2 200 | 801（最近 5 轮） |

小白盒折叠后卸载经过行，只渲染最近 5 轮，上滑按 20 轮扩展；更新直接改 DOM，不经框架。原始样本：本地 `.uitest/perf-vps/lwb.json`。

### DSH 主线程归因（2026-12-16）

同上环境，50 轮工具会话，停在底部，V8 采样（200 µs）加长帧脚本归因。

- **空闲点按 16 次**：抬手至下一次 rAF 中位约 140 ms。长帧约 150 ms，其中脚本约 5 ms，渲染约 20 ms，余下是脚本之外的原生开销（采样记为 `(program)`）。插件与 React 合计不到 200 ms / 10 s。
- **连续 20 次工具调用（36 s）**：长帧合计 32 s，最长 1.5 s。脚本 16.1 s，其中脚本内强制布局 12.3 s，脚本后样式布局 11.4 s。自耗时最大的是官方聊天视口：`scrollMetrics` 8.1 s（读 `scrollHeight` 触发整页布局）、`onScroll` 2.7 s、`getBoundingClientRect` 1.6 s；React 渲染约 1.3 s。入口为 `WebSocket.onmessage` 12.2 s、`DIV.onscroll` 2.7 s。
- 页面约 3 000 个元素，已折叠隐藏的行 36–40 个。

结论：卡顿主要是官方聊天视口在每次推送后同步读取滚动几何引发的整页布局，以及随后的样式布局；工具行的 React 渲染占比很小。只替换 `tool-call` 渲染器不触及这条路径。原始样本：本地 `.uitest/perf-vps/prof1/prof.json`。

## 官方 Web 隔离回归（2026-12-15）

从 Dalapp 根目录运行。`DALAPP_MOBILE_PLUGIN` 指向解包的 Alpha 3，`MOBILE_PLAYWRIGHT` 指向本地 playwright-core，浏览器使用 Edge。两个入口各自启动回环上的官方 DSH 0.3.0-rc.1 和临时配置。

- `node tools/dsh-verify/browser-pairing.mjs <官方 bin.js 路径>` 使用两个独立的 Edge 上下文。仅桌面通过启动链接登录。模拟 Pixel 7 的触屏端请求配对，双方展示同一码，批准前访问根地址仍返回 401。电脑批准后触屏端获得 HttpOnly 登录凭据，刷新根地址返回 200，移动插件生效。在命令末尾追加未安装调试包的只读 `dalapp_test` 序列号，可继续验证 Android 35。手机只输入根地址请求配对，电脑核对两端配对码并批准，手机自动进入应用。复现并修复首次登录后立即强停再开丢失登录的问题，复测冷启动仍保持登录。见 [决策 #25](DECISIONS.md#25-android-保留官方配对页与登录状态2026-12-15)。未测扫码。
- 构建当前 Debug，设置 `ADB`，使用未安装调试包的只读 `dalapp_test`（Android 35，英文系统）。`node tools/dsh-verify/webview-fixture.mjs <官方 bin.js 路径> <模拟器序列号> --regression --dual --files` 使用本地模拟模型，和保留草稿的导航回归分开运行。以下两项可单独执行，本次在同一会话连续通过。
  - `--dual` 让桌面与 WebView 打开同一预置会话。手机允许一次后标记文件只增加一行，电脑拒绝第二次请求后不再写入。两端审批卡同步关闭，宿主记录两次请求、两次决定和两次工具结果。手机发送流式任务后仅切断其回环转发，电脑收全 40 段，恢复后手机自动补齐，宿主只收到一次该请求。
  - `--files` 通过系统文件选择器多选两份临时 TXT。返回后保留文字且没有自动发送。点一次发送后原会话新增一条用户消息，文字和两份附件的文件名、字节数及 SHA-256 均匹配。合并运行最终只有原会话，含预置消息共五条用户消息。实现依据见 [决策 #24](DECISIONS.md#24-android-远程附件选择2026-12-15)。

## 1. 设定

### 两种运行位置

| | 本机模式 | 远程模式 |
|---|---|---|
| 运行在 | 手机 | VPS 或电脑上的 DSH |
| Agent | Dalapp 自研的轻量 Kotlin Agent（`:core:runtime`） | DSH 本身 |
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
app              组装：依赖图注册、导航、侧栏
feature/remote   远程模式：连接保存、运行时（RemoteHub）、页面
core/designsystem  两种模式共用的聊天展示组件（ui/chat）
dsh-client       DSH 协议：DshRpc（HTTP RPC）、DshLink（自动重连的多路复用流）、
                 DshTranscript（会话记录归并）、DshInteractions（审批/提问归并）
```

- 所有 DSH 协议差异只在 `dsh-client` 里处理，页面不直接依赖 DSH 的原始帧。
- 实例之间协议版本可能不同（App、Fork、官方各自升级），`dsh-client` 要做能力识别和版本判断，不支持的功能明确提示。
- 远程会话身份 = **运行位置 + sessionId**，不能只用 `sessionId`。切换运行位置后，旧实例迟到的响应（例如审批结果）不能作用到新实例上。

### 已实现：第一版（2026-12-12，`:feature:remote`）

- **用户叫法**：侧栏顶部的模式切换只有「本机」和各台远程 AI（用户起的名字）。「本机」= AI 在手机上运行；它在哪执行命令（本机 / SSH 服务器）是侧栏底部「执行环境」卡片的事，只在本机模式显示。远程模式里 SSH 不出现。产品名 DeepSeek Harness 只出现在「连接远程 AI」页的说明里。
- **添加连接**：粘贴 `dsh web` 显示的登录地址（带 `?token=`）+ 起名 → 登录换 Cookie → 保存并切换过去。同一地址再次粘贴视为重新登录（更新 Cookie 与名字，不新增）。登录失效时聊天页顶部提示「重新登录」，进同一页粘贴新地址即可。
- **持久化**（`RemoteConnectionStore`，独立 DataStore 文件 `remote_connections`）：连接列表（名字、地址、Cookie 名、Cookie 值用 Android Keystore 加密）、当前模式、每台上次打开的会话。理由：连接是用户手动添加的长期事实，模式与上次会话是用户选择，重启须恢复。**不存远程会话内容**，它们的唯一事实来源是远程电脑。删除路径：删连接只删本机登录信息；删功能 = 删模块 + `AppGraph` 两项注册 + 该 DataStore 文件。Keystore 被清导致解密失败时服务端会拒绝，按登录失效处理。
- **运行时所有者**（`RemoteHub`，进程级单例）：只连当前选中的一台；连接期间常驻订阅 `$events`（审批、提问、会话运行状态），只跟随当前打开的会话。切换会话或离开 App 只停止跟随，**只有「停止」按钮会 `session/cancel`**。
- **发送**：本地先显示「发送中」，`requestId` 在重试时不变，所以网络抖动重发不会让 DSH 执行两次；失败显示原因，可重试或放弃。
- **重连**：链路断开自动重连；重连后重新 follow（以服务端快照为准，按 `seq` 去重，恢复进行中的流）。`$events` 的运行状态在新 `ready` 时清空，以重新拉取的 `session/list` 为准——断线期间的状态变化不会补发（实测发现：沿用旧值会让「停止」按钮残留）。
- **界面**：聊天元素（用户气泡、思考卡片、工具胶囊、审批卡片、提示条、生成中指示）抽到 `:core:designsystem` 的 `ui/chat`，本机和远程各自把自己的领域数据适配进去，不共用消息模型。
- **版本兼容（DSH 0.2.20 与 0.3.0-alpha.1）**：历史翻页统一走两版都有的 `session/page`（`throughSeq = beforeSeq - 1`）；模型目录优先调 `models/catalog`，404 时回退到 0.2.x 的 `session/modelCatalog`。两个版本上 8 项真实实例测试均全通过。
- **暂不做**：扫码登录、附件、远程文件浏览与终端、后台通知、远程会话改名/删除。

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
| 定时任务 | 查看、历史、修改、删除。Fork 里没找到远程创建；**上游 v0.3.0-alpha.1 有 `schedule/create`**（见第 3 节） | `packages/schedule/schedule/src/index.ts` |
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

## 3. 实测结果（2026-12-12，上游 v0.3.0-alpha.1）

**环境**：本机单独起一个上游 `@deepseek-ai/dsh@0.3.0-alpha.1` 的 `dsh web`（Node 24.24，`DSH_HOME=E:\dalapp-dshtest\home`，与日常 DSH 数据隔离），监听局域网 IP `192.168.1.6:47811`，模拟手机从非回环地址访问。模型用本地假模型 [mock-llm.mjs](../../tools/dsh-verify/mock-llm.mjs)（OpenAI Chat Completions 流式，关键词触发慢速输出 / 提权审批 / 提问）。没有装任何插件。启动脚本 [start-dsh.ps1](../../tools/dsh-verify/start-dsh.ps1)。

**验证代码**：`dsh-client` 模块的 [LiveDshVerificationTest.kt](../../dsh-client/src/test/kotlin/com/henry/dalapp/dsh/LiveDshVerificationTest.kt)，纯 Kotlin + OkHttp，不经浏览器。默认跳过；设置 `DSH_VERIFY_URL`（`dsh web` 打印的登录地址）后运行：

```powershell
$env:DSH_VERIFY_URL='http://192.168.1.6:47811/?token=...'; $env:DSH_VERIFY_MODEL='mock/mock-1'
.\gradlew.bat :dsh-client:test --tests '*LiveDshVerificationTest*'
```

协议细节（端点、帧格式、参数名、源码行号）见 [dsh-protocol-notes.md](dsh-protocol-notes.md)。

| # | 项 | 结果 | 用的接口与观察 |
|---|---|---|---|
| 1 | 原生客户端拿凭据 | **通过** | `GET /?token=<启动令牌>`，关自动重定向，拿 303 的 `Set-Cookie: dsh-auth-*`（30 天，HttpOnly）。带 `Sec-CH-UA-Platform/Mobile/Model` 后设备列表显示 `kind=phone`。**DSH 重启后令牌变了，旧 Cookie 仍可用。** 不带 Cookie 返回 401；`Host` 不受信任返回 403。浏览器专用不是问题 |
| 2 | 不装插件读工作区和会话列表 | **通过** | `session/list`（参数名 `_request`）；工作区没有一元 list，用流 `workspace/follow`，首帧 `baseline` |
| 3 | 发消息 + 实时流式回复 | **通过** | `session/prompt` + mux 上 `session/follow`（`assistantStream:true`）：先 `snapshot`，之后 `event` 帧与 `assistant-stream` 帧（start / chunk / end，chunk 是 `block-start` / delta 等结构），最后 `assistant/message`、`turn/end` 事件 |
| 4 | 两个客户端互相可见 | **通过** | 两条独立连接 follow 同一会话，各自发的用户消息与回复对方都实时收到 |
| 5 | 手机回答审批和提问 | **通过** | Cookie 登录即 owner。mux 上开 `$events`，收 `waterfall`（`approval/request`、`user-questions/request`），用 `POST /api/$events/result` 回答。同一请求同时投给两个客户端（eventId 相同），一个答完另一个收到 `cancel`；迟到回答被接受但不生效，不报错。审批通过后工具确实执行 |
| 6 | 断网 / App 被杀后继续执行并恢复，不重复执行 | **通过** | 慢速回复进行中直接关掉 WebSocket：8 秒后 DSH 仍在执行。用**同一 requestId** 重发 prompt，只产生一条用户消息。重连后重新 follow，快照里带进行中流的已有片段，最终拿到完整 40 段回复 |
| 7 | 缺失能力 | 见下 | 逐个探测：404 = 没有该接口；`gateway/arguments-invalid` = 有接口、参数不对 |

**第 7 项：上游 v0.3.0-alpha.1 已有，第 2 节（Fork 源码）里写的「缺失」需更正**：

- `schedule/create`（远程创建定时任务）：**有**。
- `goals/create`：有。`fileUploads/upload`（上传附件）：有。`permissionPresets/set`（切换权限模式）：有，社区项目说的「只能读不能改」在新版不成立。
- `remoteConnection/create`（生成扫码登录）、`deviceHub/list`：有。

**确实缺失（候选增强插件）**：

- 用户直接写文件：`workspaceFiles/write` 404。只能让 Agent 写，或以后写插件。
- 推送通知：没有注册推送的接口（`notifications/register` 404）。宿主 → 手机的系统通知需要插件，或 App 在前台服务里保持 `$events` / `session/control` 连接。
- DSH 重启后仍在的待处理审批：未测，按源码待处理请求只在内存（见第 2 节）。
- 列出待审批：没有一元 `approval/list`；新连接打开 `$events` 时会补发仍在等待的请求，够用。

**实测中发现的协议要点**（写 `dsh-client` 时必须遵守）：

- 会话里系统提醒也是 `user/message` 事件，区分真实用户消息要看 `data.source.kind == "user"`。
- 回合结束看 `turn/end` 事件；`session/state` 的 `running` 在回合间隙会短暂为 false，不能作为结束判断。
- 审批只在需要时出现：`workspace-write` 下在工作区外写文件**不一定**触发审批（实测直接执行了）；带 `sandbox_permissions` 申请提权的工具调用一定走审批。

**结论**：官方 Remote API 足够支撑远程模式，不需要 Fork，不需要插件。按官方协议继续开发 `dsh-client`；增强插件只考虑「推送通知」和「用户直接写文件」两项，等做到时再定。

尚未做：Android 模拟器 / 真机上跑（本次在 JVM 上跑同一份 OkHttp 代码）；HTTPS / 反向代理；配对码与扫码登录的原生流程。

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
