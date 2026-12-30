# P3 Android 离线平台证据 · 2026-12-30

## 云端合批离线验证

2026-12-30，GitHub 托管 Windows，选择[候选合批目标](../../docs/dev/DECISIONS.md#300-候选合批离线测试2026-12-30)。以下均为独立测试目录，模型和外部服务使用本地样本；实际手机、真实连接、长期负载另验。

- [首轮](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52692825321)及[第二轮](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52693542411)定位数据库整数类型、并行工具引用、手机网络共享对象及分流规则指纹编码问题。[第三轮](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52694439154)四架构 Rust 库通过检查，编译与运行图均仅应用和设计系统；系统入口资源类和设备单选回调报错，未产出通过检查的 APK。
- [首次离线复测](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52696659663)通过空头像目录清理、命令禁止输入不启动子进程、委托续问只通知新轮次。审批用例取错历史问题，已改按最近一次提问核对；主聊短回执误触发摘要，按[决定 #301](../../docs/dev/DECISIONS.md#301-私聊本轮短回执保留原文2026-12-30)处理。
- [`ab631de` 离线复测](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52697864600)通过 Rust 工作区及 JVM 连接层。主聊原样收件、分身多段摘要每段保留交办和所选模型；未发送和已执行但输出超限分别向助手回传，重开核对底层动作仍失败。SSH 丢回执只续读原命令、撤权即停；中断、输入、审批、备份篡改和恢复检查通过。未单独执行大型私聊压力项，两个子进程入口仅由父用例拉起。
- [`0add49b` 安卓构建](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52697037300)完成页面编译，DEX 转换在设备 MCP 操作框的 `return@key` 失败。改为按所选动作显示对话框；云端使用 Gradle 的 `--continue` 保留独立任务的失败证据，任一失败仍阻止候选包上传。
- [`f075b22` 合批](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52700340463)内核、JVM、四架构库、DEX 与打包通过，编译图和运行图各 0 个受限旧模块。原页测试在未选模型的圆环、摘要正文、分身收件地址、群里被点名的消息四处失败，成品检查未执行。复测按实际入口和请求取值：核对单行样本的原文和真实派工地址，按群请求的 `self` 和 `respondTo` 核对被点名的成员和原帖，不改正式提示、权限或收件规则。
- [`6b7b249` 合批](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52705877377)从圆环选模型到主聊收件、手动整理、重开和跨会话定位通过，独立分身压缩后续问通过。群聊读技能并公开答复后，确认页显示了测试样本复制来的聊天模型别名；新话题用例在页面读回新回复前操作；另有[短派工单后收到超限读件](../../docs/dev/DECISIONS.md#302-超出输入上限的大块回执2026-12-30)失败。复测使用不同的模型显示名，等对应答复可见才切话题，核对实际收件地址。

- [`7d5a881` 合批完成](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52711464088)：Rust 默认工作区、JVM 连接层、原页面离线旅程和成品检查均成功。超限读件压缩后能收件，群成员按自己的模型摘要，连续开新话题可重开回看。[检查报告](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52711464088/artifacts/18226480625)的编译图和运行图受限模块均为 0，DEX 受检旧业务、独立面板与测试类无残留。[未签名 APK](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52711464088/artifacts/18224669594) 为 `com.henry.dalapp.localcandidate`，SHA-256 `efbe0c94c487064af6671e6fada690e0330566a0d79df4306593745ace54f588`。这是原四架构快照，不覆盖后续 [#303](../../docs/dev/DECISIONS.md#303-安卓仅支持-64-位2026-12-30) 及以下增量。

### 安卓本机收尾待验

本次仅静态核对。下列验收使用临时家和隔离服务，结果需与上述旧版快照分开。

- [手动终端](product/src/test/kotlin/com/henry/dalapp/mobile/TerminalJourneyTest.kt)：核对账号后重开，从设备页连接，输入已到达但回执丢失时，重新连接、返回、重开均不能自动发第二次，也不能授权好友（重复执行、越权）。实机另验局域网拒绝与恢复、指纹变化、切线路、中途离开、键盘和输出滚动。
- [失败后空闲压缩](../probe/tests/chat.rs)、[原聊天自动整理](product/src/test/kotlin/com/henry/dalapp/mobile/MemoryJourneyTest.kt)：后台整理后只继续原失败步骤，已执行工具不重做；费用待核对时重开仍暂停，确认后才能重新整理；私聊和分身各自按原文定位，[撤销](../kernel/src/chat/consolidation/tests.rs)不覆盖后来编辑，[精简](../kernel/src/chat/retention.rs)保住仍需留存的原件（重复扣费、丢失或串用历史）。
- [通知回复](product/src/test/kotlin/com/henry/dalapp/mobile/NotificationJourneyTest.kt)、[内核回执](../resident/tests/lifecycle.rs)：排队期间锁屏、撤权、卡片失效不得发送；原聊天手动接回一次，保留原草稿，重复投递和重开不再发（泄露、重复扣费）。实机另验系统唤醒失败与恢复、进程被回收和后台通知返回。
- [语音输入](product/src/test/kotlin/com/henry/dalapp/mobile/MicrophoneJourneyTest.kt)：申请麦克风后锁屏时不得开麦；在原聊天解锁授权后，取消录音、重开仍保留草稿，不能外发转写（隐私泄露、重复扣费）。
- [试画](product/src/test/kotlin/com/henry/dalapp/mobile/DrawingJourneyTest.kt)、[网站许可](product/src/test/kotlin/com/henry/dalapp/mobile/BrowserJourneyTest.kt)、[MCP](product/src/test/kotlin/com/henry/dalapp/mobile/SearchServiceJourneyTest.kt)：连续点击及坏回执不能再次购买；网页组件不可用仍能撤销单个好友，写入失败不伪报成功，旧页面不能覆盖新授权；改地址后原密钥和授权不随迁（重复扣费、泄露）。实机另验 WebView 退出、上传中换页、代理断开和麦克风授权后切换聊天。
- [云端核验](../../.github/workflows/verify.yml)：候选核对精确架构、对齐、两张依赖图、DEX 和原页面重开；原应用单验时比对 APK 实际架构和代理摘要（安装失败、旧执行器回流）。

## 原入口与共享内核

2026-12-29，本机临时家、Windows x64 桌面 JNI、Robolectric API 35。用[原页面旅程](product/src/test/kotlin/com/henry/dalapp/mobile/AndroidJourneyTest.kt)驱动生产入口 `Dalapp`，OkHttp 在联网前提供样本字节。只记录主机覆盖的路径。构建图由 [checkProductGraph](product/build.gradle.kts) 检查，编译、运行均只出现应用自身和设计系统。

- 消息 → 个人圆环选模型 → 发问、派分身、主聊收件 → 圆环用独立压缩模型整理 → 关库重开 → 顶栏进入原工作、补充 → 重开核对指令、答复与压缩点。分身请求含原目标，不混入主聊问题。
- 原聊天页分别核对写入与交付，交付获准前无法取件；重开读取原版本，再撤回，交付下载失效，写入历史仍可读。
- 从附件草稿发出，模型请求收到附件内容，逐段回传首段正文时点击停止。重开保留原文、部分正文和原件，按当次操作登记回执，再重开无重发，删除后原件不可取。相同附件对象字段次序不同时曾导致发件后草稿复活，按结构核对后已消除。
- [改问与插话](product/src/test/kotlin/com/henry/dalapp/mobile/EditJourneyTest.kt)：北京改天津、运行中补充、停止，重开显示新问题、插话和本次收到的内容，旧问答和旧工具记录退出检索及模型请求。
- [好友委托](product/src/test/kotlin/com/henry/dalapp/mobile/AndroidJourneyTest.kt)：双方顶栏进入同一条工作，原始指令、接手、续聊和交付在重开后可查。[内核](../probe/tests/channels/delegation.rs)另查原回执和删除。

- [群聊](product/src/test/kotlin/com/henry/dalapp/mobile/GroupJourneyTest.kt)：从消息页建群、填公告、静默发帖与 @ 所有人，按各自模型响应。核对请求带群公告和群内原文、私聊无串入，重开不重发；清空再重开保留成员和公告。
- [任务中心](product/src/test/kotlin/com/henry/dalapp/mobile/TaskJourneyTest.kt)：从「我」建助手计划，在同一助手的两个项目中选择其一，选与私聊不同的模型。批准前没有请求，批准后只在请求中带选定项目。改名、指令和工作区再重开，执行记录仍是原项目、旧标题、原指令与结果；私聊选择不变。撤权再重授，旧计划无法派发。
- [日历与中断](../probe/tests/channels/tasks.rs)：重复到点不重复领取，上一条通知不能清下一条。首次读版本建立基线，相同版本不提醒，变化才提示。查询途中重开保留中断结果，不重发。
- [群接力](product/src/test/kotlin/com/henry/dalapp/mobile/GroupJourneyTest.kt)：公开点名、主人批准后才接力、按成员自选模型回复，从圆环用选定的压缩模型整理，重开可查各自的摘要，私聊保持独立。
- 同一原群聊页点名，长历史由独立压缩模型整理，不带当前问题，正答使用摘要和新问题。从[图片生成设置页](product/src/test/kotlin/com/henry/dalapp/mobile/GroupJourneyTest.kt)配置服务，生成和附上原图分别核对；后续请求被明确拒绝，重开只发布已确认的文件，群里取件，再重开无重复派发、草稿和点名。由本机样本提供模型和图片字节。
- [资料与记忆](product/src/test/kotlin/com/henry/dalapp/mobile/MemoryJourneyTest.kt)：重开读取主人昵称、档案与同路径的共享、私有记忆，冲突不吞草稿，删共享不删私有。检查发送到模型的内容。
- [技能与资料核对](product/src/test/kotlin/com/henry/dalapp/mobile/SkillJourneyTest.kt)：生成只追加草稿；发出后逐次核对并启用，确认读取、重开与停用。大段转义原文编辑重开无截断。群内提议拒绝、过期及多字段冲突不写半份，审批内容不进入群聊。
- [工作区](product/src/test/kotlin/com/henry/dalapp/mobile/WorkspaceJourneyTest.kt)：好友资料新建文件夹、写入、编辑、引用，明确发送才发请求，助手读取同一版；重开由聊天菜单进入，旧页保存保留草稿和别人刚写的新版本。内容提供方读取中换目录、撤权再授权均拒绝，重名导入保留两份。
- [新增模型](product/src/test/kotlin/com/henry/dalapp/mobile/ModelDirectoryJourneyTest.kt)：我 → 设置 → 模型服务。手填 Pro 与别名，再从列表添加 Flash 和未知模型，重复项不加入，保存前目录不变。重开后识图建议区分 Pro 和 Flash，未知模型保持关闭，已选 GPT 的手动关闭项和原助手的选择不变。只发生一次被本机拦截的取列表请求。

### 安卓多批合并待验

2026-12-30。候选 Rust 改动已做格式与语法静态核对，四个 Android 目标完成锁定依赖元数据解析；已核候选 XML、字符串引用及差异空白。没有本次包、运行图、设备执行或新重开证据。与下方第 1 批一起从[原页入口](../../docs/dev/MOBILE_UX.md#安卓候选的设备备份与系统入口)合批验。以下为验收契约，非运行结果：

- [语音](product/src/test/kotlin/com/henry/dalapp/mobile/PhonePreferencesJourneyTest.kt)：交替开好友及群聊，切换音色、重开、排队回放时应跟随实际发言者，失焦和拔耳机应暂停，已生成文件不得重买，撤回内容不再朗读（串人、重复计费）。
- [文档预览和问答](product/src/test/kotlin/com/henry/dalapp/mobile/DocumentJourneyTest.kt)核对原件、重开及工具读件；[外部工作簿](../adapters/src/formats/office_text.rs)按实际关系和共享文字读取，[PDF](../adapters/src/formats/pdf_text.rs)按页读文字；撤权后翻页必须拒绝，损坏包不能进入编辑（误读、越权泄露）。
- [上下文](../probe/tests/channels.rs)：换模型和授权、改变点名或添加附件，按实际请求对照圆环，私聊工具不串入群，输入草稿不联网、32 位换算不回绕（上下文误判、泄露）。
- [分身和群压缩](product/src/test/kotlin/com/henry/dalapp/mobile/MemoryJourneyTest.kt)：用大块工具原文压缩，关库重开后原文、工作回执与成员摘要各归原会话，旧窗口不得重复付费（丢历史、串会话、重复计费）。
- [跨会话查找](product/src/test/kotlin/com/henry/dalapp/mobile/AndroidJourneyTest.kt)：重开后从全局结果进入原私聊、分身及[群](product/src/test/kotlin/com/henry/dalapp/mobile/GroupJourneyTest.kt)，返回继续搜索，重复选同一项仍应定位；不标错已读、不重发、不展示已改掉的正文（串会话、重复计费）。
- [备份](../probe/tests/backup.rs)只保留确认范围，未选附件不占限额，选择后新增好友不随包导出；本机日志重开可读，[恢复副本](product/src/test/kotlin/com/henry/dalapp/mobile/BackupJourneyTest.kt)不带日志和旧凭据。核对系统选件重建、空群、委托署名、附件另存，错密码、截断和移除副本不能损伤原家和其他副本（丢数据、泄露）。
- [系统文件](product/src/test/kotlin/com/henry/dalapp/mobile/WorkspaceJourneyTest.kt)：仅一个授权项目可见，分段读取重开仍为同一版；猜测私密路径、其他项目编号、撤销重授、替换文件或删除授权好友后，旧链接和已打开的代理续读均应拒绝。删除无关好友不能影响授权（越权取件、误撤权）。
- [分享和通知](../resident/tests/lifecycle.rs)取消分享不得清原草稿，失效通知和重复点击不得再次接单。后台、锁屏、权限撤销及多窗口切换后核对待审批、原会话、组件目标和系统分享（重复计费、泄露）。
- [远程文件](src/devices/files.rs)换指纹、换账号、过期版本必须拒写；[DSH](src/devices/dsh.rs)跨设备重登拒绝，登录令牌不进书签，后台提醒重连不重播，下载仅同源（误覆盖、泄露凭据）。

#### 模型报错与混合历史待验

按[决定 #297](../../docs/dev/DECISIONS.md#297-模型报错和-deepseek-工具历史2026-12-30)，本轮仅做 Rust 语法、数据库语句、资源引用及差异静态检查，以下为待运行契约：

- [服务拒绝或流中报错](../resident/src/connect.rs)时，页面与请求详情应显示本次状态码和[脱敏原话](../resident/src/connect/upstream.rs)，不得带出密钥、无关请求字段或上次错误（泄密、误判）。
- [补压失败而正常发送成功](../kernel/src/chat/scale/idle.rs)时，摘要报错仍能单独查看；清除日志后重新查询不再返回原报错（误重发、隐私残留）。
- 切换模型后，DeepSeek [Chat Completions](../probe/tests/protocol.rs) 与 [Messages](../probe/tests/anthropic.rs) 保留成对调用与结果，不借其他模型思考，不改本轮签名，不因缺失工具说明编造内容（请求被拒、丢上下文）。

#### 私聊压缩与记忆待验

按[压缩与话题 #294](../../docs/dev/DECISIONS.md#294-私聊压缩与新话题2026-12-30)、[后台调度 #295](../../docs/dev/DECISIONS.md#295-空闲压缩与发送前补压2026-12-30)、[记忆与精简 #296](../../docs/dev/DECISIONS.md#296-原文记忆与七天精简2026-12-30)核对[安卓原入口](../../docs/dev/MOBILE_UX.md#原页候选新话题与自动记忆)，以下是新用例和合批时要查的结果：

- [压缩](../probe/tests/context.rs)：手动或自动压缩后，重开须能读回原文，编辑末问后只沿用仍有效的摘要，已执行的工具不重跑，当前提问不交给[独立压缩账号](product/src/test/kotlin/com/henry/dalapp/mobile/ProviderJourneyTest.kt)（丢历史、泄露、重复执行）。
- [新话题](product/src/test/kotlin/com/henry/dalapp/mobile/MemoryJourneyTest.kt)：确认换话题再重开，分隔线前的对话和置顶内容不再自动带入新请求，但可翻页搜索，只有在好友资料确认删除才清除[对应聊天](../resident/tests/lifecycle.rs)，已整理记忆仍保留（丢数据、串话题）。
- [空闲及补压](../kernel/src/chat/scale/idle.rs)：未到期、历史已变或关闭自动压缩时不得按旧计划请求模型，错过唤醒且原请求仍放得下时，补压结果不明也要保留原文继续本次发送（重复计费、卡住聊天）。
- [后台与并发](product/src/main/kotlin/com/henry/dalapp/MaintenanceWorker.kt)：退后台、长回复结束、冷启动和重复唤醒时，同一份工作只领取一次，等待中的私聊不挡其他好友和关闭，通知暂存的原文可找回（重复计费、界面卡死、丢消息）。
- [自动整理](../kernel/src/chat/consolidation/tests.rs)：私聊和自派分身只从获准的原文整理，群聊和受托工作不写入，改动须能回到原话，部分完成或结果不明时重开仍暂停，确认费用风险后才可重试一次（越权写入、重复计费）。
- [逐条撤销](../kernel/src/chat/consolidation/changes.rs)：七天内撤销未再改过的自动记忆，新建项删除、修改项恢复原文，共享项先提示影响，过期和后续编辑均不得覆盖最新内容，重开结果一致（误删记忆、覆盖他人修改）。
- [七天精简](../kernel/src/chat/retention.rs)：超过七天且对应私聊或分身已整理、或群内发表内容已有该成员摘要时，只精简符合条件的大块只读结果和协议回放，置顶、待核对、普通问答和写入回执必须保留（不可逆丢失、误判操作结果）。
- [依赖归属](product/build.gradle.kts)：合批核对编译图、运行图与成品，Room 只能经 WorkManager 引入并保存系统调度，旧聊天业务不得重新打入安装包（数据分叉、旧执行链回流）。

#### 写代码长聊待验

[两组写代码负载](../kernel/src/chat/scale/coding.rs)均按每天 3,000 个可见事件计数，与下方已测的[短消息基线](#历史规模与原页接合)分列。[候选合批](../../.github/workflows/verify.yml)在 Rust 默认检查通过后核对目标卷剩余空间，单日两组各用独立进程，读取清理完成时写出的场景名和事件数，防止未选中用例也当通过。耗时和内存峰值留在对应步骤日志。本次仅静态核对，单日与十年规模均无实测数值。

- **独立私聊** `private_coding_window`：同一位助手每天 750 轮，每轮含提问、工具调用、回执、答复，带长代码、附件和多次压缩点，重开后应能翻页、查原话与工具结果、定位待压缩和待整理范围并继续发送，私有推理不可搜（卡死、漏记、泄露）。
- **混合长聊** `coding_history_window`：每天 300 组私聊、分身和群聊事件，每组 10 个，重开后首页、上翻、跨页检索与命中跳转不漏项不串线，工具结果可搜、私有推理不可搜，群发帖、分身续聊与私聊发送仍可用（丢记录、串会话、泄露）。

获准后先核准磁盘空间与耗时：混合十年原始数据约 100 GB，另需索引和写入空间，独立私聊单独估算。每组各用独立进程分别设置 `DALAPP_CODING_DAYS=1` 或 `DALAPP_CODING_DAYS=3650`；独立私聊须显式选中忽略用例，混合组未设置时仅跑多页短样本。各操作计时结束后、结果仍在内存时采当前值与进程峰值（Windows 工作集，Linux/Android 的 RSS 和 VmHWM）；峰值包括建库，发送只计本地受理。

### SSH 断线与工具循环待验

以下是[决定 #298](../../docs/dev/DECISIONS.md#298-ssh-断线续读与工具失败回传2026-12-30)的验收契约。静态核对，不计原页重开通过。

- [连接](src/devices/ssh.rs)：登录前抖动可重试；发出后掉线只查原号，续读保留同一路与字节位置，停止、撤权或指纹变化不再发送（重复执行、越权）。
- [循环](../probe/tests/resources/shell.rs)：并行读失败与已收到结果配对进入下一次模型请求，跨账号取件被拒，重复启动不得送审或执行，重开可看失败回执（停聊、串号、重复修改）。
- 真机从账号页授权、重开、发命令，切网期间远端命令继续、按号取输出；超时与非零退出分开显示，撤权和换凭据后旧记录不能用来读取（停聊、误报、越权）。
- MCP 明确拒绝或工具发送失败时助手看到失败结果；已发出但无回执的付费操作不因本次改动而自动重发（停聊、重复扣费）。

### 第一批返工

2026-12-30，当前[候选源码](product/build.gradle.kts)直接引用的仓库模块仅设计系统。以下合批结果早于线路、网页、绘图、MCP 返工以及用量日志改动。新代码只做静态检查。[Verify Dalapp](../../.github/workflows/verify.yml) 默认构建根应用；工作区新增的候选入口见下。

- 轻量检查：改动 Rust 文件格式、浏览器 DOM 脚本语法、设置和浏览器资源引用、跟踪文件空白差异。未启动本机编译、测试或模拟器，未触发云端任务。当前依赖源集见[候选模块映射](product/settings.gradle.kts)，新成品残留及运行图待查。
- 同批核对路径：切换线路后按当前节点首连；网页读多址、续读、关页和停止；文件选择器返回后更换网址不交文件；改变 MCP 地址或请求头后停用，重新启用后按协商版本读取回执；试画和聊天交付核对原文件格式。以上是待验证路径。
- [本次增量](../../docs/dev/DECISIONS.md#277-手机渠道切换绘图原件和页面调度2026-12-30)只核对源码。待合批验证：切换搜索渠道后密钥和授权不串用，撤权后旧页失效；绘图按名改图、混合地址与内嵌图片、坏图不拖掉好图、断流不重买、重开按次序交付。浏览器逐项审批后并发，不同意或取消不外发；同页保序、结束清页、系统代理失败不换出口、VPN 切换和跳转逐跳核对。网络版清单新增读取系统网络状态权限。

- [外貌图和截图](../../docs/dev/DECISIONS.md#278-安卓好友出镜与图片回执截图并行2026-12-30)仅做格式、资源、绑定和调用关系静态核对。合批验收用新建隔离家：换图或撤权后原审批不得发出；清聊天再重开应保留已选外貌图，删好友应清除；试画、私聊、委托与群聊核对多图、实际格式、透明和动画差异。不并发改同一文件；同项目不同截图互不阻塞，登录页与文件操作单独排队。对照 DNS、证书、超时、代理、跳转与真实 HTTP 状态。无此版包或真机结果。
- [设备 MCP 和头像](../../docs/dev/DECISIONS.md#279-手机设备工具和本机头像2026-12-30)只做源码、资源和脚本语法核对。合批验证：指纹变化或局域网拒绝时不发送凭据；核对内容变化不能沿用安装许可；中断后按原目录检查；测试启动前无权，指定好友私聊与群聊逐次确认，停用、换凭据、重开后旧操作均失效；只移除手机记录不删远端。主人、好友与群头像分别重开，清聊天保留，删除地址后移除，选作外貌图后独立保存。未连接设备、安装包或执行第三方程序。

- [网页接管与聊天取件](../../docs/dev/DECISIONS.md#280-网页接管与聊天取件2026-12-30)只核对源码。合批检查：未接管时预览不能输入；换页不能沿用批准或把文件交给新站点；拒绝、关页不能报已交还；按任务关页不影响另一位群成员。无项目时私聊、独立工作页并行截图、PDF 和下载按顺序取原件，中途停答再重开仍可取；重答后旧件失效、主人附件保留，群聊不能自动收到。需要当前候选构建、重开与手机系统证据。

- [云端验证入口](../../docs/dev/DECISIONS.md#281-安卓候选云端验证2026-12-30)：静态核对了工作流、脚本语法、NDK 各目标编译器名称及代理来源声明摘要。未运行工作流。四架构 ELF、实际编译和运行图、成品与重开均缺本版证据。

- [登录与许可](../../docs/dev/DECISIONS.md#282-手机网页登录与好友许可分开2026-12-30)：首个网站仅允许一次，重开后应保留手机登录但重新询问好友；临时登录期间结束进程，重开只回收失效空间；撤销单个好友不能清除其他好友的许可。这些是本批待运行的隔离场景。
- [任务空间与站点清除](../../docs/dev/DECISIONS.md#284-手机浏览器任务空间与按站点清除2026-12-30)：已对照原版任务分区与现用 AndroidX WebKit 接口签名，静态核对源码。待验证同任务临时登录跨页、不同助手与运行互隔、关单页不退出、打开中关闭全部不重现、挂起后停止即回收；公共后缀不能长期授权，单好友撤权不影响登录；清除时中断重开、过期回调、换域、其他站点和同名边界。

- [工具设置与绘图请求](../../docs/dev/DECISIONS.md#283-手机工具启停与绘图请求2026-12-30)：只核对源代码、格式与页面资源。合批在原设置入口核对：完整搜索保存后可调用，切换和重开不串密钥；单个坏槽不阻塞同类渠道；旧 MCP 开关不得重授、丢代理或换目的地；试画前撤权不发图。用隔离回执比对 Gemini 代理前缀、版本和查询，OpenAI 完整改图地址，Comfly 取件，NovelAI V3、V4、V5 的参数与传输。

- [切换与恢复](../../docs/dev/DECISIONS.md#285-手机线路切换与设置恢复2026-12-30)：仅核对格式、页面资源、绑定及直接项目依赖。[候选原页旅程](product/src/test/kotlin/com/henry/dalapp/mobile/RouteJourneyTest.kt)新增待运行场景：记录不可读时禁止外发，确认重置前恢复则保留原配置，移除选中来源再重开仍不直连。合批另核对：改名不打断首连，切换后旧测速和旧编辑失效，旧请求等待代理启动时不再发出；联网标签退场、离线页保留、设备回执中断不重发。

- [网页和设备分段建连](../../docs/dev/DECISIONS.md#286-手机网页和设备分段建连2026-12-30)待合批核对：系统代理或 VPN 换线，匿名子资源跳回登录源，错域名、断链与混合 DNS 回答；首地址不通而次地址可用时只登录一次，代理准备途中换线不交登录凭据。

### 返工前的原页候选包

2026-12-29，本机离线合批。Rust 工作区格式、Release 全目标 Clippy 拒警告、Release 回归按下述范围通过；按本机边界排除三项 TCP 监听场景，沿用子进程入口的忽略设置。[宿主交付](../host/tests/service/model.rs)合批时旧通用批准被拒；改由核对版本、摘要后按私聊专用意图提交，该目标定点复跑通过。桌面 [JNI](jvm.ps1) 验证原件按导入上限 20 MiB 保存，摘要一致，超一字节拒收，旧选择不覆盖新版本。模型请求和流式取消使用本机样本。

- [路由](product/src/test/kotlin/com/henry/dalapp/mobile/RouteJourneyTest.kt)从原页编辑后重开，发现模型和工具走同一条线路，失效不降级。[搜索和 MCP](product/src/test/kotlin/com/henry/dalapp/mobile/SearchServiceJourneyTest.kt)按好友选择、撤权后重开，已审批的调用在刷新与重开后不再发送。
- [答复与语音设置](product/src/test/kotlin/com/henry/dalapp/mobile/PhonePreferencesJourneyTest.kt)：设置页开启答复交付，重开后发送中文长文档，按 UTF-8 边界读取并提交正文，再重开后从通讯录删除好友，其他好友仍在、旧地址不能写回。原语音页开自动朗读并重开，样本合成重播不重复计费请求，过期更新和改服务地址复用旧凭据被拒。
- 第一批默认离线包：[`android.ps1 -Product -Tests`](android.ps1) 通过。启动入口 `com.henry.dalapp.MainActivity`，包名 `com.henry.dalapp.localcandidate`。DEX 受检旧业务和独立面板无残留，无 `INTERNET` 权限。两种 64 位库 16 KiB 对齐：arm64-v8a 12,497,720 字节，x86_64 12,700,840 字节。未签名 APK SHA-256 `d2a5dc586cd97f577a9509557ceffa77e5a450c7cf1b72972d6d35b8e7dab56c`。
- 前两批合并快照（联网构建开关、离线响应）：群接力后的手动压缩摘要刷新、[语音文件](product/src/test/kotlin/com/henry/dalapp/mobile/PhonePreferencesJourneyTest.kt)生成、单独交付和重开已通过。编译与运行图各 0 个受限模块，DEX 受检旧执行器、面板及夹具无残留。两种 64 位库 16 KiB 对齐，未签名 APK 144,804,034 字节，SHA-256 `ab73c291d8ad15461a816b3543d95cb5f619715c53068e93abb50262d614adc0`。手机系统、真实代理首连、WebView、麦克风与扬声器未实跑。

### 记忆整理与七天精简

以下为手动保存摘要时期的历史记录；现行自动整理与精简另按[合批契约](#私聊压缩与记忆待验)验收。

- [安卓原页](product/src/test/kotlin/com/henry/dalapp/mobile/MemoryJourneyTest.kt)：私聊工具读取 72,000 字节年报，保留最近一轮，独立整理模型生成摘要。重开后先尝试重名保存，失败仍可整理。在好友私有记忆页打开原摘要、编辑并保存，再次重开私有可查、共享不可查，旧来源不能重复提交。
- [内核时间与范围反例](../kernel/src/chat/retention.rs)：七天边界、待核对结果、读写同批次、索引更新及重建；同一好友的两份工作与群互不代替，退群撤掉未执行的群标记。工作和群的长记录尚缺原页完整整理旅程。未用手机长期运行或十年同强度数据量作结论。处理规则见[决定 #270](../../docs/dev/DECISIONS.md#270-整理记忆按原对话核对2026-12-29)。

---

**以下是此前各阶段存档**。旧 APK、旧页面数据源、耗时与截图仅供比较，已退出的候选适配文件可在本地存档 `7795f24` 查看。

## 历史规模与原页接合

2026-12-29，接入 Rust 分身前的合批基线：格式、Release 全工作区全目标 Clippy 拒警告通过；Rust 218 通过、2 忽略、0 过滤，JVM 3 组通过。原版候选 `android.ps1 -Product -Tests` 通过，原页测试 2、JNI 旅程 3、历史 1，全部通过。原页 3 轮回答收尾 116 / 88 / 66 ms，末次压缩响应至应用 108 / 142 / 136 ms。该页面当时调用 Kotlin AgentRunner、ContextCompactor、Room。主机 NDK 两种 ABI 宿主分别 9,575,936 和 9,636,656 字节；未签名 APK 46,033,933 字节，SHA-256 `39e2854cc02696a5308e5017313fe95dae01dc837aba82553dd83bf3821cf175`。后续 Rust 分身改动不在该包内。

Windows x64，本机 Release [短消息压力样本](../kernel/src/chat/scale.rs)，单一助手。用带真实写触发器的 SQLite 分批插入，预置距末尾 24 条的压缩点；生成后关闭，再重新打开家和最新 24 条。每项单次计时，单位毫秒。发送只到内核接收落盘，不含模型。大样本生成约 160 秒，末尾库大小 2,180,882,432 字节，建样时进程峰值工作集采样约 20 MiB，测试退出前删除合成库。

| 原文条数 | 重开并读首屏 | 上翻 | 跳到中间 | 发送 | 常见单字 | 稀有字串 | 无命中 |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 3,000 | 9.76 | 1.17 | 1.41 | 4.52 | 1.50 | 1.06 | 0.72 |
| 10,950,000 | 10.72 | 1.10 | 1.37 | 5.45 | 2.55 | 12.47 | 1.17 |

复现：默认运行 `cargo test --manifest-path native/Cargo.toml --release --offline --locked -p dalapp-kernel --lib cold_history_window -- --nocapture`；十年条数另设 `DALAPP_SCALE_DECADE=1`。仅比较私聊条数，样本没有实际写代码负载中的长回复、附件和大块工具输出；非清系统文件缓存、非 Android 实机、非群聊及工作压力结果。

## 单份回答

安卓最后一次合并构建按主人要求中止，没有本轮新包结论。下列原页结果来自此前分项检查；最后追加的片段过滤与继续后再中断场景不计入通过项。

按[当前要求](../../docs/dev/DECISIONS.md#254-私聊只留当前回答2026-12-29)，以下为隔离样本。现有安装、真实数据库及既有备份未读写。

- 共享内核：离线 Release 工作区 211 通过，0 失败，2 个子进程入口忽略，3 个本机监听用例过滤。格式、七个包全目标 Clippy 拒警告、桌面 JNI 三组通过。[私聊](../probe/tests/chat.rs)覆盖编辑后断流，按原请求号查当前尝试、拒绝原号重发，前一工具成功后一工具失败再重开；[导出与恢复](../probe/tests/portable.rs)检查旧问旧答消失、转达来源与独立文件仍在。[宿主](../resident/tests/k5_k9.rs)拒绝旧版选择操作。
- Android 原页：历史（存档 `HistoryJourneyTest`）核对改字先保存、旧答搜索消失、晚到摘要失效和中断恢复。聊天（存档 `OriginalProvidersTest`）复现前台服务拒绝后下一次重答被误判过期；修正未交接运行的清理后，同一操作可重答、停止，保留新问题、当前片段和输入框草稿。

## 共享执行链定向检查

以下是本地存档 `7795f24` 后的增量，和下方原页基线分开。

- 2026-12-29 13:56（Windows x64），`android.ps1 -Product -Tests` 结束码 0。Release 主机回归共 9 项，失败、跳过均 0：原页 2、历史 1、手机绑定 6。绑定测试改用 [回复观察](product/src/data/kotlin/com/henry/dalapp/storage/PrivateChat.kt) 等待主聊、工作续做和手动压缩结束。原页样本 3 轮收尾 101、135、62 ms，末次摘要返回至应用 105、139、142 ms，此处走原 Kotlin 执行器。未签名 APK 46,885,901 字节，SHA-256 `0feaf6e82fbbc68db70f1362d217b3d88f92ca2087b92524014f019dab6ca945`。arm64-v8a / x86_64 宿主分别 9,991,368 / 10,069,264 字节；16 KiB 对齐、资源、权限、原入口与 DEX 校验通过。新增四项 DEX 清单检查在本次构建启动后补入，另用同一包解出的 DEX 核到 PrivateChat、TurnRef、ReplyFrame、WorkPage。
- Rust：格式、Release 工作区全目标 Clippy 拒警告通过；未过滤的工作区测试 222 通过、2 个子进程入口忽略、0 失败。[运行流程](../resident/tests/lifecycle.rs)用同名工作交叉核对进度及发件；排队时保持等待，停后未消费才可重试，已消费后拒绝旧修订。等待审批期间补充不代替批准，结束后无可用的旧输入窗口、草稿或审批。
- 修正前，同一个长文件反例在 Rust 请求和 Android HTTP 请求上都发现：分身压缩服务收到的首条材料是文件工具记录，没有原目标。修正后，每段都有完整交办和选定账号，主聊私密内容没有串入。增加主聊与分身**同时**压缩的样本：摘要服务仅回一句结论，故意没有工作号。检查主助手实际发出的 `wait_agent` 参数与原工作、轮次相符，且收到原交付。另测在收件已落盘、手机未判定送达时重开，按原消息核对成功，调用次数不变。

- 2026-12-29，[手机绑定旅程](product/src/test/kotlin/com/henry/dalapp/mobile/ProviderJourneyTest.kt) 定向 6/6，桌面 JNI 三组通过。使用原设置页控制器为助手选模型，主聊和压缩用同名模型、不同地址和账号。在 Android HTTP 发出前截取请求，以本地 SSE 帧回复：主聊派工、等待、汇总；分身读约 29 KB 文件、分段整理、交付，重开后在原工作续做。三次主聊与三次分身请求走聊天服务，摘要走指定服务。另测关闭自动压缩后手动压缩、重复提交、原文与摘要边界重开。最小有效窗口为 4096，现用 8192 与 4096 及超过后者的材料实测分段。
- [执行与恢复](../resident/tests/lifecycle.rs)：四个主聊同时等待各自的分身；同名工作不串输入，插话、停止、排队、跨轮续取长结果、清空主聊、重开后搜回指定一轮、删除均验证。修正前续做第一条用户输入偏离原交办；[协议反例](../probe/tests/protocol.rs)中压缩工具批次后无请求发到传输端。修正后 Chat Completions、Responses、Messages 和 Gemini 均能带原目标与结果继续，单独的摘要不能发起请求。
- 以上经过共享 Rust 执行器和临时家，未连接外部 API。原版 Compose 的 `LocalChat` 入口与这条路径仍分开；原页截图、Room 耗时、设备调度和实机表现不能由上述结果推出。
- [桌面 JNI](tests/StreamingProbe.java) 三组通过，补充消息打断首字前读取，核对后续请求和调用次数。增加时间线后重新构建桌面 JNI，[ProviderJourneyTest](product/src/test/kotlin/com/henry/dalapp/mobile/ProviderJourneyTest.kt) 3/3：由私聊绑定发起、Android HTTP 传输下层拦截，核对同名助手隔离、原请求号、过期画面拒绝、重开后正文和用量。没有对外调用。
- 随后改了[摘要后的历史查询](../kernel/src/chat/context.rs)。本机内存 SQLite 用 100,000 条临时消息，摘要边界 99,980，截止编号 100,000（不含），旧区置顶一条。相同的 20 条结果，12 次读取，原条件约 153 ms，分开两个索引范围约 3 ms。只计查询，不能代替整次压缩或手机耗时。
- 删除旧回答前的离线 Release 定向回归：probe 的 chat 7、context 6、portable 9 及 resident 的 lifecycle 13，合计 35 项通过。覆盖 10,005 条历史分页与置顶、反复压缩、审批后的补充、排队、查回执、删除与重开。格式检查与 resident/mobile 全目标 Clippy 拒警告通过。重答行为以[单份回答](#单份回答)为准。

## 原版应用入口

以下为删除旧回答之前的原页存档。

Windows x64，按[原版入口](README.md#原版应用入口)构建，使用临时样本、桌面 JNI 和 Robolectric API 35。无设备、对外连接或真实密钥。测试 Application 与模型替身只在测试中；没有启动正式应用。结果为主机验证。

- `android.ps1 -Product -Tests` 通过，原版变体 6/6。Release 检查、未签名包、DEX、权限、16 KiB 对齐和逐项摘要均通过。入口 MainActivity；原聊天、圆环、服务、任务、发件、工作对话、循环控制及本机桥在包内，独立面板和测试替身不在包内，无 INTERNET。两种 ABI 各包括宿主、AndroidX graphics 和 DataStore 计数库。宿主 arm64-v8a 9,305,376 字节、x86_64 9,341,512 字节。APK 45,513,085 字节，SHA-256 `af69696426792eac198b1024efba89ac41cdb1aeecf276b30188b1985593154c`。
- [模型旅程](product/src/test/kotlin/com/henry/dalapp/mobile/ProviderJourneyTest.kt)：临时家、同名助手、两条 JNI 请求及重开，模型记录、请求名、档位、服务变更和删除。桌面 `jvm.ps1` 三组通过。Rust 工作区格式检查、Release Clippy 七个包全目标拒警告、锁定依赖离线 Release 测试通过：212 通过、0 失败、0 过滤、2 个子进程入口按设计忽略，含三个本机回环通信用例。
- 原聊天页旅程（存档 `OriginalProvidersTest`）：真实原页面、私聊圆环、草稿、跨助手和过时服务修订；前台服务与模型传输使用测试替身，原 AgentRunner、ContextCompactor、Room、LocalChat 连续三轮。每轮先显示半句，完整答复只落一条，退出运行状态，再手动压缩，原文仍可查。最终一次从模型返回至页面状态收到答复且运行结束为 162 / 161 / 105 ms；从末次摘要返回至应用摘要且运行结束为 172 / 133 / 104 ms。每轮摘要调用两次（整理旧内容、结合保留内容）；这是此样本调用数，不能当作每次固定次数。含测试调度和轮询，不是屏幕实际出帧耗时。测试驱动按帧推进呼吸灯。生成图在 `target/product/previews/`。

### 三项聊天优化贯通

使用原页测试（存档 `OriginalProvidersTest`）驱动 LocalChat、原聊天页和 Compose 按钮，Room、桌面 JNI 与设备库实际读写，模型、传输及前台服务为受控替身。[重开测试](product/src/test/kotlin/com/henry/dalapp/mobile/ProviderJourneyTest.kt)另用临时家关闭、重新打开，对照持久结果。验证范围按[交互路径](../../docs/dev/MOBILE_UX.md#原页候选发件后台任务与插话)：

1. **发件，防丢字、丢附件或重复请求。** 模拟前台服务拒绝，原先发件停在核对中；修复后确认收件表无记录，气泡可重试，点一次只发一笔。相同正文不同编号分开恢复；旧尝试的回执、跨地址冒领、回执未知时重试均拒绝。托管附件在新草稿与进程重开后仍可读原字节。未连 VPS。
2. **独立工作，防串人、越权和重复执行。** 主助手并行分派两件工作；从顶栏进入一件，输入补充后停止，另一件和私聊继续，主助手读回结果。甲委托乙时核对审批身份和工具回执先后，两方从原页进入同一对话，乙只执行一次。重开后原文、回执、草稿仍在，旧运行失效；助手只查自己的记录。修复了同毫秒时间戳重读变化、进度更新误挡并行工作。待发工作附件经清理仍可读，删除该工作后回收，其他工作保留。
3. **插话，防覆盖输入或重做工具。** 流式半句后从原输入框补充，旧请求退出，下一步带上原半句和补充；再长按排队，当前回复完成后才消费。首问、半句、补充和排队消息各一条，下一份草稿未被覆盖。等待审批时的补充保留原审批，错误身份无效，工具回执先入历史。

本机渲染图在 `target/product/previews/`：`worklist.png`、`worker.png`、`commission.png`、`steer.png`、`queue.png`。图来自测试中的原页面，未装机。

### 私聊追加对照

长聊旅程（存档 `HistoryJourneyTest`）先写入 128 轮中文问答，打开私聊后交替插入三条构造的摘要和三组新问答；以下从发起写入开始计时。前为原读取路径首次实跑，后为最终包同一段操作，单位 ms。列表收到指仓库观察流发出，包含写入；不含真实模型、网络、Compose 绘制或首次全量打开。

| 操作 | 写入返回（前 → 后） | 列表收到（前 → 后） | 重新构造的旧消息（条，前 → 后） |
|---|---|---|---|
| 摘要 | 124 / 114 / 106 → 63 / 38 / 11 | 279 / 217 / 213 → 98 / 45 / 18 | 256 / 259 / 262 → 0 / 0 / 0 |
| 回复 | 7 / 3 / 3 → 11 / 6 / 4 | 122 / 123 / 106 → 22 / 27 / 10 | 258 / 261 / 264 → 0 / 0 / 0 |

原读取路径第二次复测（只改界面）六次同样全量重建。按对象引用变化统计，每次约 11,012,000 字节旧正文，非磁盘物理读取量。原回复已单行插入，改善集中在省去重读和运行等待。另测首轮退出上下文仍可搜索、重答与过时摘要、翻译、删除、清空、跨助手隔离、列表和晚到交付回执。首次打开、早期记录变更、单助手工具回执重新匹配等仍有整段读取；未复现手机分钟级停顿。无真机、模拟器或多年历史性能结果。

## 独立面板历史记录（2026-12-28）

Windows x64；缓存 Rust 1.101.0、JBR 21.0.10、NDK 28.2.13676358、Android SDK 37.2、Build Tools 36.0.0。以现有 Cargo.lock `--offline --locked --release` 验证；含 Resident 的可取消模型传输。以下不代表已在 Android 运行。

| 检查 | 结果 |
|---|---|
| `arm64-v8a` Resident ELF | AArch64，6,660,504 字节，四个 LOAD 的 `p_align` 为 `0x4000`，12 个 JNI 导出齐全。SHA-256 `a2da26024f6ef146e316d82cede48d72a4f17fdb737dbb34e3a9697087be4ef7` |
| `x86_64` Resident ELF | x86-64，6,627,368 字节，同样四个 16 KiB LOAD、12 个 JNI 导出。SHA-256 `11ca4300f023ddbe5d00d501adfbc5f9b16e16a22e6d77ffa262cde37bec4ca0` |
| 未签名 Release APK | Gradle 9.6.0 `--offline`、Kotlin/Compose、javac `-Werror`、`lintVitalRelease` 和打包成功。每个 ABI 一份 Resident 与一份 AndroidX graphics，四个 `.so` 不压缩，ELF 机器类型、16 KiB LOAD、`zipalign -c -P 16 -v 4` 和包内逐字节摘要检查通过。DEX 有启动面板、Worker、快捷回复接收器和两个桥，无 JVM/Robolectric 测试替身。 |
| 合并清单 | minSdk 26、targetSdk 37；`PanelActivity` 为启动页，`NotificationReply` 与可授予临时 URI 的 `CameraOutputProvider` 均非导出，Startup 元数据包含 WorkManager 初始化器。声明通知和录音权限，麦克风和相机可选；仅查询系统朗读和识别服务。合并唤醒锁、网络状态、开机广播、前台服务和应用签名保护的动态接收器权限；没有 `INTERNET`、`CAMERA` 或外部存储、照片库读写权限。 |
| [系统朗读](tests/android/PanelReaderTest.kt) | API 35 沙箱 4/4。用 Android TTS 替身记录逐段收到的文字，核对仅答复、代理对不拆分、暂停后只重读当前段，以及换答复、失焦、锁定、迟到回调和超时。网络音色、未安装或缺少音色均未收到文本，中途变更音色不能拿到下一段。 |
| [本机听写](tests/android/PanelDictationTest.kt) | API 35 沙箱 4/4。用系统识别替身核对无设备内能力不申请麦克风、授权后不自行启动、听写抢占朗读、仅首个最终候选追加一次。中间结果、撤权、锁定、失焦、暂停、原稿变化、旧监听器和超时不能改草稿。未使用真实麦克风、系统语音服务、扬声器或云端模型。 |
| [Robolectric 框架测试](tests/android/MobilePlatformTest.kt) | API 35 主机沙箱 8/8。核对通知可见性、锁定与权限变化、单次可变回复意图、旧卡与进程内目标丢失、外来启动参数、窗口票失效、文档本地选择意图与读取中/结束撤权和超限。另存区分取消、无文档和缺写权限；96 KiB 样本逐字节相符，第一块后撤权即停。相机启动失败或取消后地址作废，锁定时不能打开，读取的临时文件在返回时已删除。使用 WorkManager 初始化器及实际工作记录核对去重、撤销后旧编号失效；不是系统真实调度。 |
| [面板到内核](tests/android/PanelJourneyTest.kt) | 2/2。API 35 沙箱用随机进程内 owner 代替 AndroidKeyStore、可计数 SSE 代替推理；实际调用 Application 串行队列、Windows JNI、Resident、临时 SQLite。其中快捷回复旅程：旧窗口不能导入；原家重开后查到同一版本；选择模型、读聊天、过期修订不清通知、前台抑制和后台卡片通过。两次递交同一回复只新增一问一答，总共三次模型调用；换窗口仍是原助手，导出、停机、旧作业失效并无绑定重开。 |
| [其中：转达、交付与核对](tests/android/PanelJourneyTest.kt#L65) | 原窗口失效、拒绝、重复同意及项目重名都不能写入。撤销入口后转达方不能再提交；主人仍能写入第 2 版，再单独批准按「文字、该版文件、文字」交付。用写入批准代替交付被拒；发布前不可取件，重开宿主后可按原回执下载，撤回后旧回执被拒、历史入口消失。模拟断流后旧窗口不能核对，新窗口按原操作记录回执，不产生答复，六次调用无重发。通过窗口协议操作，未模拟 Android 杀进程。 |
| [Compose 听写到写入](tests/android/PanelScreenTest.kt#L692) | API 35、411×915 mdpi 主机沙箱。测试用临时家、新窗口及键库、语音、推理替身，按语义标识定位按钮，向 Compose 视图发送按下和抬起事件；文本编辑用语义输入，不模拟系统键盘。点开助手、听写期间发送禁用；文字入草稿后模型调用和历史新增均为零。编辑再点发送，从原聊天看见文件名和待写正文，失焦时不能同意，批准前没有文件。重新聚焦点同意，实际 JNI / SQLite 只有一问一答和第 1 版文件，摘要符合预览，朗读只收到答复，模型恰好调用两次（请求写入、回答）。最初沙箱漏布局，按钮虽在语义树却是空矩形；每帧先完成布局再命中非空区域，增加失焦检查后单项连续 3 轮通过。不曾驱动真实前台或触屏。 |
| [Compose 拍照到项目](tests/android/PanelScreenTest.kt#L128) | API 35 沙箱打开原私聊工作文件，实际进入暂停、停止和返回流程。用系统相机意图的输出地址经 ContentResolver 写入合成的 1600×800 JPEG；仅写、不可读、不可重开，不接受其他地址。取消、无输出、截断、放弃预览、暂停确认均无文件；失焦不能保存。确认后首版文件与输入原图的长度和 SHA-256 一致，聊天无新增；相机遮挡期间熄屏，解锁后旧地址也不能打开。使用 Android 图形原生后端，不是真机相机、相册、授权代理或跨应用实测。 |
| [静态网页文档](tests/android/StaticHtmlTest.kt) | 纯 JVM 2/2。解析生成文档，核对基本排版和已转义文本、无来源属性和活动元素、策略只允许固定样式。空白、无可见内容、按 UTF-8 超限、过深、过多节点、实体转义后超限均无截断预览。 |
| [Compose 网页核对](tests/android/PanelScreenTest.kt#L397) | API 35 沙箱 3/3。列表打开后另一所有者视图才提交请求，点原助手仍查到该项。预览中没有批准/拒绝控件，直接调用原核对对象也不能批准。核对交给 WebView 的重建文档、脚本及存储设置；直接调用导航和请求拦截器验证 HTTPS、file、content、intent 被拒。失焦、暂停、系统返回、点返回和另一视图停止工作均验证销毁。换窗口、返回列表找回后须再次核对；项目新增同名时只能拒绝，停止及拒绝均无文件、一次模型调用。单独同意后仅有第 1 版，SHA-256 与含脚本的原文一致，模型恰好调用两次。WebView 是 Robolectric 替身，未验证 Chromium 实际绘制、网络拦截或系统返回手势。 |
| [Compose 前台网页交接](tests/android/PanelScreenTest.kt#L516) | 4/4。测试保持一次模型调用进行中，另从可信入口提议离线页面。错误的家、同名助手、工作、操作或没有原聊天时不打开。跳过、忙碌、失焦、旧回调、关闭、撤回、停止和页面未显示超时均不算交回。仅可见页明确交回得到成功。沙箱按实测容器尺寸为 WebView 布局，手动通知页面可见；未跑 Chromium 或由助手工具发起。 |
| [Compose 交付到另存](tests/android/PanelScreenTest.kt#L278) | 1/1。分别点同意写入和允许发送，再从原回答打开交付。系统选择器由沙箱回传，写入目标是内存流。取消、只读授权、返回未聚焦均未打开输出。只写一个字节就抛出异常时显示错误；手动重选后，中文、CRLF 和表情逐字节相同。核对成功与错误提示的无障碍状态，三次模型调用无增加。未实测系统文件提供器、权限代理或读屏服务。 |
| Windows JVM JNI | JBR `-Xcheck:jni` 通过。真实 DLL / SQLite：关闭视图不关家、重开保留身份与联系人、错 owner/缺家拒绝、无模型不接单、两类导出、并发启停和无效句柄。另验转达成功只返回空确认、撤销后拒绝，销毁和停机使旧句柄失效，不影响其他入口。 |
| Windows JVM 模型传输 | 用 [ModelProbe](tests/ModelProbe.java) 的 Chat Completions SSE 真实帧格式验证：错 owner、家、服务修订及意图端点被拒；登记不等于可用；明确绑定后选择模型，通过原回执保存完成答复。Java 异常、截断、超时记为未确认；Stop 与 close 在传输截止前中断等待，故意忽略中断的回调不与后续会话重叠。默认重开无传输，明确重绑后按原请求号核对已答/未确认均不重发。仅临时随机样本，已清理。 |
| Rust 工作区 | [Windows 离线 Release、格式、Clippy 和分项结果](../README.md#windows-离线工作区检查)，另计于 Android 主机套件之外。 |

本轮 Release 主机测试 **30 通过、0 失败、0 跳过**（28 个 API 35 沙箱用例、2 个纯 JVM 用例）。本机[未签名对齐 APK](target/android-package/a499cf5b3a84436cb278a2d683baafc7/dalapp-mobile-unsigned-aligned.apk)为 23,189,288 字节，SHA-256 `e11217cacd3e43675521600c200ed21462924dbd49fd0f3d46dec6df8d6dd092`，无 Linux 内包。[打包检查](android.ps1#L217)要求 DEX 含前台网页、`PrivateReply`、`SaveLocalDocument` 和 `Recovery` 等入口，排除测试类，并从合并清单检查权限。[主机测试报告](target/gradle/build/reports/tests/testReleaseUnitTest/index.html)和包均忽略，不作为源码交付。未联网、签名、安装或启动 Android。两种 64 位 ABI 都仅有构建证据；[复现、现有 ABI 对照与设备缺口](README.md#离线复现windows)。

**另存复验。** 先复跑交接版本，原有 28 项全部通过。新增用例在原实现上复现：系统返回成功但只给读权限，与主动取消都得到空结果，用户没有提示。改为只有主动取消静默返回。定向复验后重新打包，完整结果见上。

**焦点复验。** 核对对象开始独立检查焦点后，旅程测试改用挂载的窗口；首次合跑时接下来的听写用例未找到启动按钮。挂载者退出后排空末帧，再交还沙箱时钟；定向 8 项通过，增加外部停止后再跑完整套件。未改动启动按钮的判断条件或测试等待时限。

**拍照复验中发现的差异。** AndroidX 1.13 的 `TakePicture` 默认读写皆授予，实际意图断言首次得到 `3`，现显式只给写入 `2`，并在提供器独立拒绝读模式。旧图形替身没通过 JPEG 边界检查，改用原生图形而非放宽检查。混用两套图形模式会让不同类加载器重复加载同一 JNI DLL，因此整个测试进程[统一图形模式](android/build.gradle.kts#L82)。相机未返回时进度动画会让沙箱自动派帧不退出，改在窗口挂载后按虚拟时钟推进，结束时排空末帧；JNI 队列另按真实时限等可见状态。两项触控用例合跑连续 3 轮通过，再增加熄屏中断，定向复验通过。

## Linux 可选供包切片

- JBR 21.0.10 的纯 JVM [LinuxPackageProbe](tests/LinuxPackageProbe.java) 通过：两种 Linux 架构的四个别名，仅打开清单和已选固定条目，读取分块不超过 32 KiB；缺包、非 Linux/非法机器名、错 pin、清单替换/增长、串架构、二进制篡改/长短/缺失及超限均拒绝。样本为纯测试字节，不是 ELF，也没有入 APK。
- PowerShell 7 + 缓存 Python 3.13.5 的 [Android 打包负向探针](tests/android-assets-negative.ps1) 通过：两个缺成对参数的请求、错误清单 pin、有效 pin 对应的非 ELF、树内额外文件，均在 Android 构建前拒绝。`android.ps1` 已通过 PowerShell 语法解析。
- 默认 APK 的 Java 包装器已入 DEX，不含 Linux 候选资源。未提供真实 Linux `amd64`/`arm64` 双架构候选，因此**未验证正向入包或真实 APK 内 Linux 字节的读回**。没有人为伪造 ELF 入包，未连接或读取目标设备、执行提取程序、部署或验证 SSH。[调用和复现](README.md#可选-linux-供包)。
