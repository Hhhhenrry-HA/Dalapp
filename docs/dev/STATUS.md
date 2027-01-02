# 当前状态

最后更新于 2027-01-02

## 当前交接

### 0.0.44 正式发布交接

- 主人授权发布供实机测试。[升级说明](../releases/v0.0.44.md)。以下为本地验收记录，签名及发布结果以本次 main 的 Release Dalapp 运行和发布页为准。

### 0.43 后 · 第二阶段本地验收（未发布）

- 按[终态](ANDROID_END_STATE.md)七项核对。Release Robolectric 原页面接 Windows Release JNI 和 Rust 临时库：消息页派工、分身交付与重开；模型选择、流中止及重开核对原回执；压缩选择与内核重开后保留原文；私聊编辑、话题和历史重开；工具分次审批与重开不重放；群点名、转交与成员摘要重开；计划日历、审批、修改与历史重开。修复前本机消息已入库却不唤醒，修复后按原时限复验通过。见[决定 #355](DECISIONS.md#355-接收本机消息后唤醒执行器计划回显所选工作区2027-01-02)。
- 候选编译图、运行图旧业务项目分别 0、0，仅 `:app`、`:design`。联网未签名 0.0.44（44），94,156,173 字节，SHA-256 `c7c400fc42575ac632826a6cb2f93b4ba6a42dc7454c40c9efbf7f2eaa0ae15a`。原入口、JNI、两架构 ELF、对齐、权限及 Linux 内嵌字节通过打包检查；DEX 门禁未见旧执行、存储、面板或测试夹具。WSL 同源 amd64、arm64 两轮干净构建逐字节一致，清单 `e66341e1d601d16615e3a388d0dfa9cfd9e4573cee9e957dc05291b5fcc4a59e`。不使用预检包。
- Rust 工作区串行、群稿分享交错、单日长聊样本、JVM 探针、生成一致性、Web 类型与生产构建通过。Windows Release 宿主启动、关闭、再启动身份一致。Chrome 实测存储失败、重开查回执、审批材料损坏与切换拒绝；使用模拟宿主端口，不代表线上计费。未跑安装升级、真实 VPS 部署或真实模型；未签名、未发布。

### 0.43 后 · 正式工程收拢（在建，未发布）

- 1 月 2 日反审四项源码收拢：[群草稿与网页待发、审批](DECISIONS.md#353-群草稿按已存版本派送网页先保存再发送2027-01-02)、[本机/VPS 任务和模型编辑](DECISIONS.md#354-任务与模型表单只提交-rust-生成的配置2027-01-02)。删除 Kotlin 重复计划组装、模型协议和预设拼装、群草稿请求号生成；Web 首次待发保存失败不发送，材料缺失或校验失败只可拒绝或重读。未增加持久层和旧工程依赖。仅核对契约、Web 无输出类型、Rust 源码解析、JNI 脚本语法和差异；未构建、未运行或发布。待验旧服务重开及发现、周计划与权限变动、群分享与发送交错、断线重开、浏览器存储失败、材料重读/切换/拒绝，以及候选双图和成品。七项原入口无新增验收。
- 1 月 2 日全局反审（修复前记录）：原始“11 项”原文不在仓库，不能冒充按原序复原；本次按源码归类核对 11 个面。Rust 继续拥有私聊、历史、审批、群聊、任务、恢复与通知决定；Kotlin 残留首要是任务编辑业务校验/组装、ProviderCodec 模型语义重组、EditorDraft 请求身份和若干分页常量，均列为后续批次，不以静态审计宣称已清零。跨平台源码接线符合终态：根工程仅 `:app`/`:design`，候选图门禁拒绝旧 core 项目，JNI、Linux 资产、Web 同源入口均有脚本/源码门禁；实际候选编译图、运行图、APK/DEX/资产和 Windows/Linux 成品仍未测。好友待发本批改由 Rust 返回 `MailRecovery`，Kotlin 不再按队首和错误字符串自判动作；成员密钥改用生成 `WireMemberKey`，不再由 Kotlin 拼内部密钥 JSON。契约生成一致、差异空白检查通过；未编译、未运行、未跑测试。Web 待发 localStorage 写失败后继续派送、Web 审批分块失败仍可提交，均不因安卓结论泛化为已解决。七项业务原入口/落盘/重开证据仍为 0/7 新增。
- 1 月 2 日第二步反审续接：设备发布/撤销由 Rust 按配置类型组装写入，落待办前完成绑定参数编码；好友模型页先查原操作回执，再读模型列表。网页授权错误改由 Rust 结合操作分类。修正 Windows/Web 私聊审批接收者缺字段、媒体审批嵌套文件投影、通知旅程调用类型；系统禁用通知时不再确认需展示的后台提醒，好友旧页按原翻译动作接收译文和后续可用操作。以上只做源码核对及定向差异检查，未编译、未运行，未验证丢回执、重开及系统权限恢复。
- 1 月 2 日配置反审：SSH、MCP、绘图与搜索的[凭据复用边界](DECISIONS.md#336-凭据复用按-rust-核对的目标决定2027-01-02)已改；同址改写、换址拒绝、替换后预览与重开待验。
- 绘图模型列表、节点映射、MCP 工具发现及语音分段改为生成回执。语音输入、朗读、好友绑定及音色筛选改用 Rust 枚举；配置字典仍为同名 JSON 对象键，生成器校验键为无载荷枚举。外部工作流原文、云端语音 HTTP 和音频二进制仍在各自边界处理。契约生成一致性与定向差异静态核对通过；未验证编译、旧配置重开及实际播放。
- [Windows/Web 审批](DECISIONS.md#337-windows-与-web-审批只展示复核过的事实2027-01-02)：两端展示资源版本、目标和请求事实，手机固定命令同时显示完整调用参数。Web 分块读取与决定不再回传只读 inline；宿主决定时重查命令，禁止手机绕过桌面预览。生成一致性、Web 无输出类型、审批模块 Rust 格式、安卓枚举文案与 XML、定向差异检查通过。未编译或运行；命令变更、权限撤回、手机拒绝与桌面大文件/媒体分块核验、重开待验。
- [语音失败回执](DECISIONS.md#338-语音失败与音频分开返回2027-01-02)接入设置、试听、聊天朗读和转写，删除 Kotlin 错误码字符串映射、失效地址自判和保存前业务拦截。未确认、版本变化、拒绝凭据、响应无效分别提示。生成一致性、Web 无输出类型、语音模块 Rust 格式、资源及差异静态核对通过。JNI 签名联调、取消和中断、HTTP 失败、同址复用与换址拒绝、录音及保存重开待授权验收。
- [跨设备群聊派送及名册](DECISIONS.md#339-群聊派送预览不改变原收件范围2027-01-02)已接入生成契约，移除手机手拼远端身份、按字符串分派同步恢复、联系人翻页、按列表拆分收件人和模拟待办。Rust 源码解析、生成一致性、Web 无输出类型、定向差异检查通过。待验本机离线、旧草稿重开、跨页名册变更、全员重选、附件禁发、两端丢回执与恢复。
- [群聊预览与提交](DECISIONS.md#340-群聊预览与提交分开核对2027-01-02)：移除 Kotlin 群详情排除已有成员、最后成员删除判定、用量排序和占比计算。预览不再争用 SSH 编辑锁，跨端提交按展示版本和选中键重查名册。Rust 解析、生成一致性、Web 无输出类型与全树差异检查通过；未编译或运行。待验同名成员、仅远端成员、最后成员移除、部分用量未知、压缩切换、同步与草稿并发、预览后重新绑定和回执恢复。
- [快捷回复及通知渠道](DECISIONS.md#341-快捷回复与通知确认按原卡片处理2027-01-02)：移除 Kotlin 按错误码决定重存、独立保留命令及按整批通知确认的路径。任务和聊天分开确认，系统渠道检查共用于辅助执行卡和独立网页提醒。更新旅程及发布核验脚本源码，Rust/Python 解析、生成一致性、定向差异检查通过。待验等待时锁屏/撤权、过期与重复投递、原稿保留及重开、单渠道禁用与恢复、混批审批不误确认、前台服务与后台唤醒。
- [委托分页和设备同步](DECISIONS.md#342-委托游标与同步回执由数据源核对2027-01-02)：手机与 Web 不再按页长推断后页，归档复用内核游标。同步改为类型化读取和写回检查。已更新原分页场景源码；Rust 解析、生成一致性、Web 无输出类型与全树差异检查通过。未编译或运行；待验整页末尾、跨页更新、跨设备双方版本、旧合并基准重开、个别授权/禁用、删除冲突和断线后复核。
- [工作区授权](DECISIONS.md#343-工作区按原授权快照选择2027-01-02)：本机、远端、系统文档和 Windows/Web 接入 Rust 快照，删除 Kotlin 重组授权、按访问等级推算写权限和传入目标筛选。更新旅程及发布核验脚本源码，Rust/Python 解析、生成一致性、安卓枚举文案与 XML、定向差异检查通过。待验只读访客、跨助手同名项目、撤销再授、传输中降权及重开后旧文档标识失效。候选 Gradle 工程直接项目引用只见 `:design`；外部生成源、JNI 和资产输入仍需独立核对，当前图和成品未测。
- [导入与候选输入](DECISIONS.md#344-工作区和聊天附件共用内核输入上限2027-01-02)：删除手机附件独立大小常量和重复复制循环，修正原工作区导入旅程的目录参数类型。核对打包脚本、代理和 Linux 资产来源、Java/Rust JNI 导出名称与 ABI 清单，限制外部生成源。Rust 解析、契约一致性、XML、Web 无输出类型及差异检查通过。未编译、未跑旅程，待验恰达上限、超一字节、读取取消、多选中途失败与重开；依赖图、APK 和实际 JNI 仍未测。
- [工作区命名与目录操作](DECISIONS.md#345-工作区命名预览与实际移动共用路径规则2027-01-02)：移除 Kotlin 路径规则、非空目录判断及手机/Web 翻页计算。补入无效目标与深层空目录移动回滚场景源码。Rust 解析、契约一致性、Web 无输出类型、资源 XML 和差异检查通过；未编译或运行。待验快速改名、检查失败重试、目的地变化、深层回滚、跨页更新和重开。
- [附件暂存与名称核验](DECISIONS.md#346-附件暂存由内核准备并复核2027-01-02)：聊天选择、拍照、系统分享及工作区转附件共用 Rust 准备结果；移除导入对审批显示函数的调用，补工作区副本跨线程交接取消清理。Rust 解析、契约一致性、Web 无输出类型、资源 XML、差异检查通过；未编译或运行。待验异常名称、复制取消、分享后重开、发送前文件变化及发件箱持有期间清理。
- [附件副本重开清理](DECISIONS.md#347-只回收本机登记且无人持有的附件副本2027-01-02)：Rust 在复制前登记副本，取代 Kotlin 失败时直接删文件。补入中断、空登记、未知文件、草稿与发件箱分别持有及释放场景源码。Rust 解析、契约一致性和差异检查通过，未编译运行；待验强杀重开、持有期间不误删、清理失败与恢复。未登记的历史副本不自动删除。
- [审批](DECISIONS.md#348-审批只能接受原操作当前提供的决定2027-01-02)与[待发](DECISIONS.md#349-私聊与工作页的待发事实只由设备发件箱解释2027-01-02)合并反审：统一 Rust 工具与票据决定前复核；Android、Web、Windows 和配对手机更新呈现与拒绝路径。私聊及工作页去掉 Kotlin 待发存储格式和手写审批路由。Rust 源码解析、生成契约一致性、Web 无输出类型、变更资源 XML 和差异检查通过；未编译、测试、开模拟器或发布。
- 工程静态复核：[根工程](../../settings.gradle.kts)仅应用和设计系统；[候选](../../native/mobile/product/build.gradle.kts)仍直接纳入聊天、数据、Android 桥接源码及外置资产，不能从模块数推断成品。Windows 与 Linux 经[同一宿主入口](../../native/host/src/webui/mod.rs)内嵌 Web。系统 Intent、第三方更新、代理订阅和 WebView 页面脚本的 JSON 不作为内部手拼协议统计。
- 1 月 2 日五处内部协议源码清尾：[设备保险箱、电脑远程任务和成员委托](DECISIONS.md#350-待办与委托按原地址和回执核对2027-01-02)、[通知和历史详情](DECISIONS.md#351-通知透传原卡历史工具仅按记录展示2027-01-02)。移除 Kotlin 对旧请求与新发送的判定、通知 JSON 编解码和按名称推断历史工具类别。Rust 解析、生成契约一致性、Web 无输出类型和差异检查通过；未构建、运行或发布。待验旧保险箱重开、同址多路待办、跨端丢回执与撤权、原卡过期与锁屏留稿、历史原文展示。
- 剩余源码反审：对照原 11 项清单及七项入口全局复核；下方旧统计不是现值。待授权：旧待发重开、丢回执不重发、过期重试与工作页归属、撤权和并发审批、不可显示只拒、分块材料与固定脚本变更、七项业务落盘重开及候选编译图、运行图和成品核验。

- [0.43](https://github.com/Hhhhenrry-HA/Dalapp/releases/tag/v0.0.43) 已签发，保留为一次性迁移版本。只读复核 Windows 与两台 VPS：原库、备份和当前库的 SQLite 快检通过，原件和备份里的助手及消息逐条相同。两台服务器共 3 位好友、127 问、123 答、420 条工具结果、4 条异常记录；Windows 1 位好友、1 问、1 答。按助手和原问题编号核对正文、提问时间、工具结果及异常正文均无差异，现库 10 个附件与 4 个工作区文件摘要相符。未写入原件、备份、用户配置或服务。手机未连入，真机迁移与真实聊天待验。
- 本轮按[决定 #331](DECISIONS.md#331-正式工程与一次性迁移分离2027-01-01)清理运行路径。仅工作区施工；当前应用、真实设备和发布页未切换。收拢完成后按原入口对照 0.36、0.37，实机操作、落盘和重开分别计证。
- 第二步工作区现状：根 Gradle 只接应用和设计系统，旧业务、Swing、旧宿主和一次性迁移工具已从正式源码移除；Linux 与 Windows 共用 [Web 工程](../../web/)的产物。Rust 接管 SSH 管理、设备操作、待发信箱和会话授权。工作区移除项可从 0.43 标签取回。
- [生成契约](../../contracts/resident.json)已覆盖主请求、服务目录、模型选择、扫码授权、会话权限、收件箱、私聊历史、翻译与任务计划、家庭成员受限访问和主机恢复动作。手机协作层直接调用常驻执行器的群聊、委托、文件传输与同步类型。从设备页进入已保存好友先读本地。
- 第二步契约收拢十批的主干已按[决定 #333](DECISIONS.md#333-跨端返回值由-rust-类型生成2027-01-01)静态接通：SSH 账号与授权、工具服务设置、Windows 远程审批、VPS 工作区、任务计划与执行记录、群聊、委托、同步冲突、手机宿主与电脑配对、常驻执行器手写返回值（第十批仍有下列残留）。Rust 类型登记到契约，生成 Kotlin 与 TypeScript；Android 改读生成类型，同批删除对应的手动解析和自判逻辑。审批检视的摘要根对象现为 `ReviewSummary`，资源列表改用生成的 `WireReviewSummaryResource`，SSH 命令审批改读 `WireShellReview`，删除 Kotlin 匹配账号、解析命令和等待参数的逻辑。资料与技能、绘图、语音、搜索、浏览器、MCP 等审批详情改读 `WireReviewDetail`，原始参数仅作完整展示。资料编辑、音色绑定、聊天图片长按保存和画像页改用 `WireProfile`、`WireContactVoice`、`WirePortraitCollection`。审批摘要改动前，正式源码（不含生成代码和测试）的 Android 动态字段读取从 1295 处降至 368 处（64 个文件），常驻执行器 `api.rs` 手写 JSON 返回从 34 处降至 0 处。浏览器待执行操作、私聊与工作时间线、消息检索、派送回执和运行状态也已改为 Rust 类型。
- 仍由 Android 动态读取的入口：通知、历史详情、档案阅读、试画模型配置、终端与 Shell 历史回执、设备 MCP、VPS 技能与工具、安卓更新、群聊事件。浏览器页面脚本结果仍由 WebView 返回动态 JSON。主机成员访问、电脑联系人、手机连接监听与邀请、主机启停探测发给常驻执行器的请求已改为 `Intent` 类型，主机 `init`/`identify`/`wait-ready`/`check-home` 回执统一为 `HostReceipt`。Rust 端剩余手拼：好友待办请求在本机保险箱里的键（沿用请求形状，改动需迁移已存待办）、电脑远程任务结果（`pairing/jobs.rs`，原样交给模型工具）、成员委托缺失时的状态占位。Kotlin 端另有 32 处 `decodeFromJsonElement`/`decodeFromString` 反序列化待收。
- 验证只做了契约生成一致、Kotlin 语法、TypeScript 类型、本批改动的 Rust 格式与差异静态检查；未编译 Rust/Kotlin，未跑测试或模拟器。十批原入口操作、落盘和重开均无实证，七项业务完成数不增加；候选包编译与运行图旧依赖数未测（整包旧依赖此前已清零）。
- [发送与回执边界](DECISIONS.md#332-手机按请求派送阶段恢复2027-01-01)已接入好友私聊、家庭发信、委托。验证范围仅限契约一致性、TypeScript 类型、Kotlin 语法、Rust 格式、工作流和差异静态检查。未运行构建、测试或模拟器，编译与运行依赖图、包内成分和七项原入口完成数均待实证。第三步未开始，真机迁移、离线恢复、授权撤销和四端联验待验。

### 0.0.43 正式发布交接

- 主人授权发布，合并下方已完成的好友私聊修复与构建提速改动。[发布说明](../releases/v0.0.43.md)。按正式工作流完成云端检查、构建和验收；结果以本次 main 提交的运行记录为准。原件、备份和接回入口保留，实际聊天及迁移仍待主人确认。
- [首轮安卓快查](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/53012161192/job/164144487102)在合并资源时发现新私聊的保存提示与好友资料页重名。私聊提示改用独立资源名，保留两处语义和原功能；修正后由正式流程重新检查。
- [第二轮安卓快查](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/53012557869/job/164146045910)通过资源合并，指出私聊标题栏跨布局作用域读取高度。将标题栏间距在父布局中计算后传入，保持原尺寸规则；继续正式流程复验。
- [第三轮](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/53012950714)安卓快查与 Linux AMD64 通过；[Rust/JNI 编译](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/53012950714/job/164147356541)指出新信箱模块四处 `Link` 声明遗漏生命周期参数，已按连接类型定义补齐，继续正式流程复验。

### 云端构建提速（工作区，未发布）

- [决定 #330](DECISIONS.md#330-发布按成品分开验收2027-01-01)已接入。工作流、脚本语法和差异静态检查通过。未触发构建或测试。首次推送因构建配方变化需重新建立记录；云端待核对快查报错时间、双包各自启动实装、失败后复用、并发原页验收及签名前的完整拦截。

### 0.0.42 后：手机继续 VPS 原私聊（工作区，未发布）

- 按[决定 #329](DECISIONS.md#329-vps-迁移以原私聊可继续为准2027-01-01)恢复[好友与私聊](MOBILE_UX.md#安卓升级后的服务器与私聊)。已移除通讯录遍历 SSH 账号、分组管理和协作页跳转；消息、好友、按姓名搜索和设备内打开本人 VPS 私聊共用原生聊天入口。首次补齐名册和最近消息需要联网。手机首页和该对话回到前台会接续待发；进程停止期间没有后台投递保证。
- Kotlin 语法、资源引用、XML 与差异空白检查通过。Rust 静态格式比对仅有 `api.rs` 既存的 `DismissTurnIssue` 排版差异，未改动该段。未执行构建、测试、真机发送或远端配置。没有新增整包依赖；本轮编译图、运行图和成品残留未测。按[验收要求](../../native/mobile/EVIDENCE.md#40-后原机升级待验)，私聊落盘、实际收发、断网重开与接续仍待验。七项业务完成度不增加。

### 0.0.42 正式发布交接

- [第三轮](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52997609130)已签发 [0.0.42](https://github.com/Hhhhenrry-HA/Dalapp/releases/tag/v0.0.42)，提交 `0b784b9`。主人已在两台 VPS 切换服务。只读比对当前私聊：CC-VPS 的 1 位助手、85 问、83 答，腾讯的 2 位助手、42 问、40 答，助手身份、提问时间和问答正文与旧库相符。两端均无已配置的聊天预设和已选模型。未全面核对工具、附件和历史版本。
- **迁移待主人验收，保留原件、备份和接回入口。** 042 接回后清除临时名册，通讯录改从 SSH 账号临时读取好友；点击进入协作详情，未选模型时禁发。修复见上。

- [第二轮](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52995640142/job/164094201096)已复用 Windows 包和 JNI。root 再次通过，Ubuntu 样本内部六层权限与实机一致仍被 ACCOUNT_PATH 拦住。将临时账号放在 root 管理的 /var/lib 下，补全父目录与 ACL 诊断，不修改宿主或关闭权限检查。

- [首轮](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52993798409/job/164087611346) root 样本通过上传中断、接回、低权限运行和重新连接查好友；Ubuntu 样本在预览时返回 ACCOUNT_PATH。临时账号按真机逐层设置原目录模式，只有 .local 为 0775，保留产品目录检查和全部验收条件。仅改此样本时重跑 Linux，不复用其验收结果。

- [发布说明](../releases/v0.0.42.md)与[决定 #328](DECISIONS.md#328-原登录接回旧助手与桌面更新2026-12-31)。Windows 用发布附件查更新；手机从已验证的原 SSH 找回服务器名册，确认后接回。旧 root 服务和 Ubuntu 目录同组可写两条路径在云端临时机用合成资料验收。切换前实际两台旧服务只读核对：分别 1 位助手、677 条记录和 2 位助手、696 条记录。

- 同批启用[决定 #327](DECISIONS.md#327-失败重验按构建任务接续2026-12-31)的构建任务接续，保留本轮实装验收和签名。首次运行需要建立构建记录，部分失败复用与输入变化失效待云端实测。

### 0.0.41 正式发布交接

- [第四轮](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52985199354)全部通过并签发 [0.0.41](https://github.com/Hhhhenrry-HA/Dalapp/releases/tag/v0.0.41)，提交 `bf261eb`，已核对最新正式版及四个上传文件。[三路升级](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52985199354/job/164064934093)中 37 直升时检测到 Wi-Fi 恢复默认路由，重新断开并核实，直升及经 38、39 的离线检查回执均为真。

- [第三轮](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52980574176/job/164050748801)按[决定 #325](DECISIONS.md#325-发布先查页面按输入复用原生库2026-12-31)启用并行流程，安卓快查用时 3 分 06 秒，从启动到双包回执合并为 25 分 06 秒。37 直升实点更新后出现「已是最新版本」，离线条件不成立。第四轮按[决定 #326](DECISIONS.md#326-更新检查先判定系统网络2026-12-31)只调整模拟器断网准备和核对，应用与签名条件不变。三路升级待云端复验，确认接手即交接。

- [第二轮正式流程](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52968957000/job/164022002808)通过安卓打包及 Windows 联验，37 直升后点「检查更新」等待断网提示超时，未签发。原记录只有控件类型，无法区分联网结果与提示显示问题。保留原断网、重试和安装权限要求，后续按升级独立报告排查。

- [首轮正式流程](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52962114766/job/163981655059)在安卓编译时发现新建 VPS 任务页仍用旧的返回调用。编辑器只退回任务列表，外层页面按实际入口退出，移除空回调。保留原发布验收条件，按主人要求重推后确认云端接手即交接。

- [0.0.40](https://github.com/Hhhhenrry-HA/Dalapp/releases/tag/v0.0.40) 已发布。Windows 原装程序在旧库空锁文件处迁移失败；[决定 #324](DECISIONS.md#324-原机升级保留既有身份2026-12-31)的修正工具先在副本、后在本机完成迁移。已核对原件和备份，原装 40 复开并连接成功；1 位助手、1 问 1 答、4 项技能，7 项服务授权待确认。
- [发布范围](../releases/v0.0.41.md)与[验收条件](../../native/mobile/EVIDENCE.md#40-后原机升级待验)。真实 VPS 只读核对：旧服务运行中，2 位有效助手、696 条消息，未修改目录权限或切换服务。新增旧名单补迁及服务器身份核对；真实手机升级和真实 VPS 停服迁移待验。正式构建与上架以 [Release Dalapp](https://github.com/Hhhhenrry-HA/Dalapp/actions/workflows/release.yml) 为准。

### 0.0.40 正式发布交接

- 发布范围见 [0.0.40 发布说明](../releases/v0.0.40.md)。同次提交接入下方两批改动，正式 [Release Dalapp](https://github.com/Hhhhenrry-HA/Dalapp/actions/workflows/release.yml) 按提交验收及签发。原资料和备份仍保留；实际发布结果以对应运行和标签为准。
- [首轮正式验收](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52930522500)发现远程任务样本在创建第二个工作区后仍读取默认工作区。改为明确选择目标设备返回的工作区，保留保存结果与过期删除请求的核对。
- [第二轮正式验收](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52931344825)通过双架构 Linux、Web、Windows 与 Rust 离线验收。Android 编译指出媒体权限页缺少组件导入、VPS 搜索首页不能把空翻页标记写入请求，已定点修正。
- [第三轮正式验收](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52935173432)通过双架构 Linux、Web、Windows、Rust 离线及原版回归。Android 的文件对比详情在 DEX 转换时遇到内联返回，写入审批的两条原入口验收也未读到正文。拆出详情组件与差异收集，恢复审批先显示原文和拟写入正文、随后展示逐行对比；沿用原断言，待正式流程重验。

### 39 反馈：原机补迁与私聊收尾

- [决定 #323](DECISIONS.md#323-原机补迁与私聊收尾2026-12-31)接入 37 直升及已有 38/39 的补迁：历史调用、结果、核对记录及译文，旧群远程成员，显示偏好、压缩设置、本人/本地好友/群头像，绘图、搜索、语音、MCP 和同登录多份 SSH。保留原件和既有设置，缺件分项提示，旧群远程成员需要重新邀请。旧 VPS 私聊独立头像缺少可验证的当前身份对应，未自动关联。
- 私聊移除右上重复模型入口和压缩费用提示，只在压缩时转圈，恢复最近可替换答复下的重答。处理完整 JSON、流式终态、实际返回思考增量和 2xx 异常原因，错误可关闭，无工具的主人私聊可保留未确认记录后结束等待。主人遇到的具体服务响应未取得，真实故障复现与恢复待验。
- [验收契约](../../native/mobile/EVIDENCE.md#原机补迁与私聊收尾验收契约待验)与正式流程同批提交。本机只做 Rust 格式与依赖清单、Kotlin 语法、JNI、资源、工作流和脚本静态检查，不构建、不运行测试。七项业务按云端与实际设备证据计入，未引回旧 Kotlin 业务。

### 39 后：安卓原入口补齐

- [39 正式版](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52905652866)之后，按[决定 #322](DECISIONS.md#322-安卓补回原入口与权限边界2026-12-31)接回主人列出的十四项。涉及联网更新、手动终端和 SSH、聊天与好友权限、VPS 协作、手机主机、系统选词与 Office 预览。[操作路径](MOBILE_UX.md)与[逐项验收条件](../../native/mobile/EVIDENCE.md#39-后的原入口验收契约待验)分开记录。
- 七项业务按[终态](ANDROID_END_STATE.md)沿用上次证据；本次仅源码与静态检查，不新增原入口落盘重开通过项。移除候选中文件浏览的远端 Python 路径、选词只转发分支和纯正文预览接口；未引回旧 Kotlin 执行器，原件、备份和旧端保留。本次无新编译/运行图、DEX 或成品检查结果。
- 正式验收增加三条升级路线以及进应用检查更新的断网关卡。真实代理下载和安装、SSH/SFTP、本机命令、手机访客撤权及配套 VPS 的搜索、任务、群聊断线恢复按实际设备证据计入。

### 39 手机修复发布

- [38 正式版](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52894184488)已发布。按[决定 #321](DECISIONS.md#321-39-先修复手机交接遗漏2026-12-31)补回 SSH 与私聊摘要，处理普通服务器登录、超限读数和手动重试。原件与备份保留，旧实现暂不清理。
- 本机仅静态检查。正式流程按本次 main 提交核对离线压缩、终端、原机直升及经 38 升级，结果以 [Release Dalapp](https://github.com/Hhhhenrry-HA/Dalapp/actions/workflows/release.yml) 为准。主人实际账号、外部模型、手机及 VPS 验收仍按既定分工。

### 第七批第一步：切换前验收与修复

- **38 安卓原位升级复验**：[正式首轮](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52886398841)通过双架构服务、网页、Windows 实装和内核离线验收，安卓停在升级确认前。[隔离定位](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52893112599)发现系统路径映射触发 SQLite `SQLITE_CANTOPEN_SYMLINK`。仅在新建空白临时目录时解析系统路径，仍拒绝旧资料内的链接。模拟器调试服务重连后核验身份。[隔离复验](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52893726683)覆盖升级、重开问答、原库和备份摘要一致均通过。正式签发仍以本次 main 完整联验为准。

- **38 正式交接**：[旧资料初版联验](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52878476764)通过；[跨端候选](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52883537593)双架构与网页通过，Windows MSI 和离线工作区同因受邀电脑入口 `E0624` 阻断。已修正桌面模块访问范围，补齐群消息、草稿、暂停任务和空服务档案，按[决定 #320](DECISIONS.md#320-38-正式包和验收使用同一份产物2026-12-31)在正式流程复验及签发。结果按提交对应的正式工作流查验。旧端与原件保留到主人确认，真机验收沿用[分工](DECISIONS.md#317-切换前分工2026-12-31)。

- **38 安装交接候选**：沿用正式版安卓身份和 Windows 升级系列，同一次联验分别检查隔离包与原位升级包。安卓在临时系统中装入同一临时签名的 37 副本和 38 升级包，核对正确归属、无重复、重开和原件/备份一致。Windows 按实际安装器表核对升级系列及版本。仍需成功运行和正式密钥核签。

- **38 跨端候选**：[原机交接首轮](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52878075419)修复旧模型上限字段读取类型后，[复验](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52878476764)双架构 Linux、Web、Windows 打包和内核离线通过。随后接入[电脑跨网、受邀访问及独立委托](DECISIONS.md#319-电脑连接与委托隔离2026-12-31)，须按[升级契约](../../native/mobile/EVIDENCE.md#0038-升级验收契约)复核新成品。

- **0.0.38 交接施工中**，按[分工](DECISIONS.md#317-切换前分工2026-12-31)和[决定 #318](DECISIONS.md#318-0038-一次性交接2026-12-31)。首轮候选接原机副本、号码对应、私聊与资料转换、手机启动及宿主首次接管，按[升级契约](../../native/mobile/EVIDENCE.md#0038-升级验收契约)在隔离账户复核。真实设备由主人验收。跨网中继、受邀访问与独立委托以及正式安装交接仍为发布前事项。

- [首轮联合候选](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52797357048/job/163425816645)的 Linux ARM64 离线恢复在重新取得写锁时返回 `Locked`。修复并发启动子进程暂留同一锁句柄导致的关库重开竞态：全部连接关闭后主动解锁，仍有写者立即拒绝。保留原始失败场景，另固定旧句柄晚关的时序。

- **[第二轮联验](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52799699360)**：候选 `verify/linux-host-20261230` 的 `d20dafb` 在修正验收脚本后的[原包复核](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52807317644)通过。Linux AMD64 / ARM64、Chrome、Windows x64 MSI、内核、长聊天、JNI 和 Android 原入口见[联合记录](../../native/mobile/EVIDENCE.md#联合候选的证据边界)。[同机对照](P0_BASELINE.md#第二轮成品原物复核)暴露冷启动和内存退步，按[决定 #315](DECISIONS.md#315-安卓空账户启动不拉起网页组件2026-12-31)去掉空账户的网页组件初始化，产品变更后重跑四端。
- **[第三轮联验](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52809404159)**：`6197e4e` 完成双架构 Linux、Chrome 和 MSI 打包。[Windows 离线工作区](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52809404159/job/163466979215)中后台摘要用例五秒到期，读件、九段摘要及末次请求已确认，工作仍为 `Requesting`；JNI 通过，长聊取样及三家回执未取得。保留用例内并发、五秒上限、原断言和完整离线工作区，分开执行无关用例以排除云盘竞争；并用安装成品补[恢复故障演练](../../tools/cutover/recovery_faults.py)，重新完整联验。
- **[第四轮联验](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52812196535)**：`4d8509a` 的[同场景离线复验与双架构故障演练](../../native/mobile/EVIDENCE.md#联合候选的证据边界)通过。第三轮的安卓任务由这轮完整联验接替。另用同版本原物复核手机系统选件、恢复后实际重开、再导出隔离，以及 Windows 版本、升级系列和安装文件；不接管旧设备。
  - [安卓原页报告](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52812196535/artifacts/18268859105)中编译和运行图旧业务为 0 / 0。新加的单站清理重开场景在调用站点查询时返回 `unavailable`，其他原页无失败或跳过；未生成 APK。按本仓库同版 OkHttp 在 Robolectric 的用法补测试应用上下文，让离线公共后缀资源可读。保留真实查询、清除操作和全部断言。重新整轮构建，包含同版手机恢复、旧资料保全和安装清单核对。
- **[第五轮联验](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52819970518)**：产品 `f564e6f` 四端离线通过。[云端记录](../../native/mobile/EVIDENCE.md#联合候选的证据边界)包含单站清理重开、原页与 JNI、实装恢复隔离、双架构服务与同版网页、Windows 重装和原件保全。[同机对照](P0_BASELINE.md#第七批第五轮云端对照)内存下降，冷启动仍退步。按下条补验安装条件和可操作时间。
- **[原物最终复核](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52833520401)**：`903e69b` 对同一批产品完整安装复核通过。[同机完整安装](P0_BASELINE.md#第五轮两包完整安装)两端系统校验状态一致，新版首页可操作、打开菜单及个人页内存改善，系统首帧与回前台尾部仍慢。实测仅限云端空账户；真机及长聊成品体验待验。**未切正式版**，`main` 与 `v0.0.37` 仍为 `9d44bef`，下一步见下方切换条件。
- **接通与修复。** [按家导出、备份与隔离恢复](ARCHITECTURE.md#数据与升级)，手机增加单独确认的可读副本、保存后回读和防误发，Linux / Windows 增加[所有者入口和旧包盘点说明](../../native/distribution/README.md#离线导出与恢复演练)。[新旧对照](P0_BASELINE.md#第七批切换前对照)定位安卓包体退步，调整安装时解压的原生库打包方式，[新包已核对](P0_BASELINE.md#第七批第五轮云端对照)。
- **复核。** 原 APK 归档带一层随机目录，按唯一 APK 和原摘要定位；补 Windows 安装快捷方式、关窗恢复与唯一宿主，Chrome 中文截图，原正式版 V6 空账户导出盘点。按[原物复核](DECISIONS.md#314-联验原物复核2026-12-31)保留原始记录，产品输入变更则重新全量构建。本机只做静态检查。
- **安卓口径。** [七项原入口](ANDROID_END_STATE.md)的 Agent 循环、模型请求与流、上下文压缩、私聊历史、工具与审批、群聊、定时任务沿用第六批[主机原页、落盘与重开记录及成品核验](../../native/mobile/EVIDENCE.md#联合候选的证据边界)。本轮未新增完成项、未删正式旧业务；第五轮编译和运行图旧业务 0 / 0，受检 DEX 未见旧执行器、面板或测试替身，真机现场待验。保留正式应用、Swing、旧服务端及真实设备原件。
- **切换前。** 隔离应用未接正式更新源。真实设备与旧资料按[切换条件](IMPLEMENTATION_PLAN.md#切换条件)另取得授权；[发布授权已确认](DECISIONS.md#313-第七批交接与发布授权2026-12-31)，阻断项解决前保留正式版。
  - **升级资料。** [手机候选](../../native/mobile/product/src/main/kotlin/com/henry/dalapp/mobile/AndroidResident.kt)读取独立目录，不会接管旧业务库和服务库；[旧 Windows 数据](../../server/src/main/kotlin/com/henry/dalapp/server/WindowsEndpoint.kt)与[新宿主](../../native/windows/shell/src/host.rs)分开；[Linux 安装器](../../native/distribution/hostctl.py)遇旧目录或原服务拒装。空样本导出、独立恢复与保护原件均不能替代正式交接。按[资料处置](ARCHITECTURE_AUDIT.md#数据处置)指定设备、独立测试账号及旧资料保留范围。
  - **跨端。** [电脑连接](../../native/mobile/src/devices/pc/transport.rs)仅直连和局域网寻址，[桌面配对](../../native/host/src/local/desktop/pairing/mod.rs)只接管理手机。[H02–H05](WINDOWS_DESIGN.md#验收)的 VPS 中继与回直连、受邀电脑、电脑与 VPS 独立委托仍须接通和实走；原生 ARM64 手机上安装、后台、扫码、离线换端及真实系统升级待验。
  - **供包。** [安卓候选](../../native/mobile/product/build.gradle.kts)包名独立，[桌面开发版本](../../native/windows/shell/src/update/mod.rs)禁用更新。[当前发布工作流](../../.github/workflows/release.yml)仍指向原安卓模块和旧服务端安装包。完成上面两项后，按[决定 #311](DECISIONS.md#311-第七批分两步交付2026-12-30)切换供包、退役旧路径并复核最终成品。
  - **退场边界。** 候选旧业务依赖为零，仍保留[安卓原生入口与资源](../../native/mobile/product/build.gradle.kts)、[显示与外观类型](../../native/mobile/product/design/build.gradle.kts)、[Rust 引用的网络规则](../../native/mobile/src/network/route.rs)。正式退役前先归位这些文件和仍适用的验收资源，再删被替代的业务、专用依赖和测试。旧版按 Git 标签留档。

### 第六批云端交接

- **第六批：Windows 桌面端，候选云端交接。** 基于 `verify/linux-host-20261230` 的 `40e7f6c`，接入[同一 Rust 宿主及共享页面](ARCHITECTURE.md#windows-桌面候选)，覆盖本机助手、工作区与文件、命令、窗口、托盘、通知、自启、安装更新和[手机配对及协作](MOBILE_UX.md#原页候选管理-windows-电脑)。[决定 #310](DECISIONS.md#310-windows-桌面候选2026-12-30) · [独立 Windows x64 供包说明](../../native/windows/README.md)。
- **本轮仅静态核对**：Rust 解析、锁定依赖清单、共享页面类型和资源、Kotlin PSI 与 Android 资源、安装脚本语法、打包配置及差异。安卓仅接入保留的原生界面和平台入口，未维护或删除旧 Kotlin 业务。七项原入口、编译图、运行图和成品残留沿用[历史证据](../../native/mobile/EVIDENCE.md#原入口与共享内核)。
- **云端交接**：同一提交在[候选工作流](https://github.com/Hhhhenrry-HA/Dalapp/actions/workflows/verify.yml?query=branch%3Averify%2Flinux-host-20261230)分别选 `windows-candidate` 和 `vps-candidate`，单独生成 Windows x64 安装包，配套手机包带同版 Linux 双架构宿主，接单即交接。本机未构建、运行测试或实连。按[桌面契约](../../native/mobile/EVIDENCE.md#windows-桌面待验)另验真实安装升级、两端协作及失败恢复。正式切换、数据处置、旧版清理、签名及发布留第七批。

### 第五批云端交接

- `40e7f6c` 的[第五批联合供包](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52772772524)通过 Linux 双架构及内核离线验证，安卓合并资源时 `web_offline`、`web_stop` 与其他页面重名。第六批将网页授权页两项改用独立名称并同步引用，按候选主资源目录合并静态核对无重名，随同版手机包重验。

- **第五批：VPS Web 与 Windows 共用前端，候选云端交接。** 基于 `verify/linux-host-20261230` 的 `32e5d77`（[第四批云端构建和离线验证已通过](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52760395522)）。按[定稿基线](WINDOWS_DESIGN.md#界面基线)接通[唯一页面资源与 Linux 入口](ARCHITECTURE.md#vps-web-与共享前端)，包括私聊、群聊、工作区与附件、委托及任务、审批、设置、浏览器会话及关页恢复。[管理手机扫码与撤权](MOBILE_UX.md#原页候选网页访问)只改保留的原生界面与系统接入，登录和权限由 Rust 宿主负责；[部署前提](../../native/distribution/README.md#开通-vps-网页)和[决定 #309](DECISIONS.md#309-vps-网页与桌面共用前端2026-12-30)。
- **证据**：本机仅静态检查（Rust 解析与锁定清单、TypeScript 无输出检查、JS 语法及资源引用、Kotlin PSI、Python 和 Android XML、差异）。未在本机构建、测试、打开浏览器、实连服务器或调用模型。未删除既有 Kotlin 业务；七项安卓原入口、候选依赖图及成品残留沿用原证据。
- **云端交接**：沿用[联合供包](https://github.com/Hhhhenrry-HA/Dalapp/actions/workflows/verify.yml?query=branch%3Averify%2Flinux-host-20261230)的 `vps-candidate`，按第五批提交核对 Linux 双架构、内核离线验证和 Android 候选包，接单即交接。[真实故障和关页恢复](../../native/mobile/EVIDENCE.md#vps-网页待验)、界面对照另验。第六批接 Windows 本机与桌面外壳，第七批正式切换与退场。

### 第四批云端交接

- **第四批：跨设备协作，候选云端交接。** 基于 `verify/linux-host-20261230` 的 `0369b8c`（[第二、三批联合云端已通过](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52751286885)）。接通[首页、VPS 管理和助手入口](MOBILE_UX.md#原页候选跨设备协作)，移除家庭访问落到未开放提示的分支；[边界](ARCHITECTURE.md#手机与-vps-跨设备协作)和[决定 #308](DECISIONS.md#308-手机与-linux-助手协作2026-12-30)。仅改切换后保留的界面和平台接入，无新包依赖，不维护待退役 Kotlin 业务。
- **核对范围**：Rust 静态解析、Kotlin PSI、Python 语法、Android XML 与资源引用、差异和回执路径复核。按主人要求沿用[联合供包](https://github.com/Hhhhenrry-HA/Dalapp/actions/workflows/verify.yml?query=branch%3Averify%2Flinux-host-20261230)的 `vps-candidate`，接单即交接；本地未构建、运行测试、实连 VPS 或使用真实模型。原七项代表旅程、依赖图、成品残留沿用先前证据。[第四批契约](../../native/mobile/EVIDENCE.md#跨设备协作待验)的真机和真实 VPS 联合验收另列；Windows、DSH、自有 Web 及正式切换均不在本轮范围。

### 第三批云端交接

- **第三批：手机管理 VPS，与第二批修复合批交接。** 在第二批 `2015614` 上接通[设备 → SSH 账号 → 管理 VPS](MOBILE_UX.md#原页候选手机管理-vps)，含双架构选包、服务管理及中断恢复、助手与资源、工作区、任务和日志、授权与撤销。[边界](ARCHITECTURE.md#手机管理-vps)与[决定 #307](DECISIONS.md#307-手机通过-ssh-管理-vps2026-12-30)。仅修改切换后保留的 Android 界面和系统绑定；移除原页候选拒绝 Linux 供包的限制，不维护待退役 Kotlin 业务。
- **证据**：本机仅静态核对，无新依赖，不增加七项原入口落盘重开证据或编译、运行图与成品残留结论。按主人要求交给 [vps-candidate 云端联合供包](https://github.com/Hhhhenrry-HA/Dalapp/actions/workflows/verify.yml?query=branch%3Averify%2Flinux-host-20261230)，接单即交接；[第三批契约](../../native/mobile/EVIDENCE.md#手机管理-vps-待验)中的真机、实际 VPS 与中断恢复另验。Windows、DSH 和跨设备协作未动。

### 第二批云端交接

- **第二批：Linux/VPS 内核接管，候选云端构建。** 从第一批 `23ddd07` 单独切出 `verify/linux-host-20261230`，接入[双架构供包与本机管理](../../native/distribution/README.md)、[常驻执行和恢复](ARCHITECTURE.md#linuxvps-隔离候选)、[账号与凭据边界](DECISIONS.md#306-linux-用户服务独立运行2026-12-30)。未改 Kotlin、正式版本或接管现有 VPS。
- [2015614 云端记录](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52741495480)：两种架构的离线测试通过，独立重建均退出 101，未到服务验收。旧记录没有保存 Cargo 原始错误。本次补齐[隔离输入](../../native/distribution/build_linux.py)并保留失败日志。Cargo 1.89 离线清单核对显示，原快照缺少 `seed` 和 `gemini`，修复后两项均已识别。重建结果以新提交的云端记录为准。

### 第一批云端交接

- **第一批：安卓本机收尾，候选分支交付。** 在 `verify/android-candidate-20261230` 继续 [双 64 位目标](DECISIONS.md#303-安卓仅支持-64-位2026-12-30)、[手动 SSH 终端](DECISIONS.md#304-手动终端按本次打开的账号连接2026-12-30)、[本机中断恢复](DECISIONS.md#305-安卓本机中断后只继续原操作2026-12-30)及[写代码长聊](../../native/mobile/EVIDENCE.md#写代码长聊待验)。移除重复的打包架构表、32 位内核和代理路径、SSH 只开固定命令通道的限制、通知失效仍发送及预览等待重绘才禁用的分支。正式包只改架构，未切换执行器。Windows、DSH 和托管后端搁置。

- **证据边界**：`main` 的 `9d44bef` 已发布 [v0.0.37](https://github.com/Hhhhenrry-HA/Dalapp/releases/tag/v0.0.37)。隔离候选 [`7d5a881` 云端通过](../../native/mobile/EVIDENCE.md#云端合批离线验证)，含超限读件、群摘要和连续开新话题。以下历史记录以对应提交证据为准。本次只做静态检查，未产生新包，不增加原入口落盘重开通过项。

- **云端已接单**：候选提交 `23ddd07` 的[安卓候选与离线验证](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52723266734)及[原应用未签名验证](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52723265886)由主人查看结果，按要求接单即停。以同一提交核对[本轮契约](../../native/mobile/EVIDENCE.md#安卓本机收尾待验)，模拟器和真机另计。旧版手机好友本地终端以实体目录启动，候选[好友文件](DECISIONS.md#267-好友工作区和工具使用同一份文件2026-12-29)由内核管理；本次接入的是已核验的 SSH 账号，手机本地终端与工作文件共用原件的方案待定。

### 此前各批交接（保留施工时状态）

- **本轮交付**：主人授权全部提交、云端发布、构建与离线测试、修复。按 [v0.0.37](../releases/v0.0.37.md) 交付现用版本，同一提交另跑[隔离候选合批验证](DECISIONS.md#300-候选合批离线测试2026-12-30)。以前各批的“仅静态核对”“待授权”描述的是施工时状态；本轮结果以对应提交的云端报告为准。真机、外部服务与真实数据迁移另计。

- **全产品验收标准**：[决定 #299](DECISIONS.md#299-错误处理纳入全产品验收2026-12-30)已写入产品蓝图和开发须知。后续按[全产品错误处理范式](BLUEPRINT.md#全产品错误处理范式)核对各入口，已有成功旅程不替代故障与恢复证据。此次只更新规范，存量功能待逐项核对。

- **SSH 命令与循环**：[决定 #298](DECISIONS.md#298-ssh-断线续读与工具失败回传2026-12-30)已写入 Rust 和安卓隔离候选。接入[账号单独授权与聊天入口](MOBILE_UX.md#工具执行与命令输出)、命令查询和失败回传；移除候选账号页只有手动操作、所有非拒绝的工具结果都显示成功的分支。当前[待验契约](../../native/mobile/EVIDENCE.md#ssh-断线与工具循环待验)只做静态核对，未动正式 Kotlin、未构建或实连，七项历史代表旅程及依赖证据不变。

- **模型报错与 DeepSeek**：[决定 #297](DECISIONS.md#297-模型报错和-deepseek-工具历史2026-12-30)已接入 Rust 和候选原页，删除私聊和分身有上游详情仍只显示中断的分支。私聊、摘要、自动整理共用本机请求日志。正式 Kotlin 版本未改，旧提示未留上游正文。仅静态检查；[待合批核对](../../native/mobile/EVIDENCE.md#模型报错与混合历史待验)，没有真实 400 样本或新包。

- **P3：先 Android，再 Linux，最后 Windows。** 开工先读[安卓重构终态](ANDROID_END_STATE.md)和[施工纪律](../../AGENTS.md#安卓重构施工纪律)，具体授权见[决定 #260](DECISIONS.md#260-安卓只保留原界面和系统接入2026-12-29)。施工只动隔离候选。按[当前构建规则](../../AGENTS.md#构建与验证)仅改代码和轻量静态核对；本地编译、测试、模拟器均需单独同意，云端验证需明确要求，不动正式应用、真实库、密钥、设备或服务。
- **原页 → Rust → 落盘 → 重开：七项均有此前快照的本机代表旅程。** 逐项进度如下，详见[原页证据](../../native/mobile/EVIDENCE.md#原入口与共享内核)。安卓整端未完成，P3 未过，后续阶段未启动。
- **当前优先：私聊五批改造。** [统一压缩与新话题](DECISIONS.md#294-私聊压缩与新话题2026-12-30)、[空闲调度与补压](DECISIONS.md#295-空闲压缩与发送前补压2026-12-30)、[自动记忆、撤销与精简](DECISIONS.md#296-原文记忆与七天精简2026-12-30)已写入隔离候选。移除固定留一轮、本地截取摘要、聊天菜单清空原文、手存摘要和按大块逐项标记整理。原页[新流程](MOBILE_UX.md#原页候选新话题与自动记忆)仅静态核对；[本轮待验](../../native/mobile/EVIDENCE.md#私聊压缩与记忆待验)及[写代码长聊](../../native/mobile/EVIDENCE.md#写代码长聊待验)单列。暂停 VPS 和合批运行；没有新包、真机或真实模型结果。候选直接旧业务依赖仍为 0，新增 WorkManager 只负责 Android 唤醒；编译图、运行图及成品沿用下方历史边界。
- 已补[改问、发件与委托双方回看](DECISIONS.md#264-改写只换主提问发件和委托按原地址收件2026-12-29)、[群成员接力和各自压缩](DECISIONS.md#265-群接力与成员压缩2026-12-29)、[主人与好友资料、私有和共享记忆、技能](DECISIONS.md#266-我的资料记忆库和技能确认2026-12-29)、[好友工作区](DECISIONS.md#267-好友工作区和工具使用同一份文件2026-12-29)。新建隔离家使用当前库结构。
- **第 1 批待合批验证，继续推进第 2–5 批代码。** [网络与工具](DECISIONS.md#276-手机线路和网页读取2026-12-30)已写入候选；删除 AndroidProxy 的规则拼装、任意脚本入口和单独添加网页读取服务的入口。最近一次包的编译、运行图各 0 个受限模块，时间边界见[分批证据](../../native/mobile/EVIDENCE.md#第一批返工)。当前源码无对应新包。
- **第 1 批本次代码**：在 [#276](DECISIONS.md#276-手机线路和网页读取2026-12-30)、[#277](DECISIONS.md#277-手机渠道切换绘图原件和页面调度2026-12-30) 基础上接入[好友外貌图、试画选用、多图回执、浏览器调度与网络提示](DECISIONS.md#278-安卓好友出镜与图片回执截图并行2026-12-30)。移除 Kotlin 单 Bitmap 试画和网页失败统一 403 处理、Rust 只取第一张的返回路径。现用 Kotlin 产品未动。
- **第 1 批本次续作**：已写入[设备 MCP、账号核验和本机头像](DECISIONS.md#279-手机设备工具和本机头像2026-12-30)。删除粘贴 npm 后只提示无法连接、好友头像只读、仅主人头像的组装分支和群设置重复开关。直接仓库依赖仍仅设计系统。当前只做轻量静态核对。
- **第 1 批网页**：[接管和聊天取件](DECISIONS.md#280-网页接管与聊天取件2026-12-30)已接入候选源码。删除收到请求自动接管、全窗口共享交还、批量误关其他任务、导出必选项目。私聊、独立工作页、群聊入口与旧审批失效待合批运行，当前无新包和重开证据。 补齐[首次共享登录与异常退出清理](DECISIONS.md#282-手机网页登录与好友许可分开2026-12-30)，删除 Kotlin 自行分配临时登录标识的分支。续接[同任务多页登录、逐站清除与撤权](DECISIONS.md#284-手机浏览器任务空间与按站点清除2026-12-30)，移除单页退出就清登录、页面计算清除范围及两套主页面来源判断。待合批验证清除中断、换页和停止。
- **第 1 批工具设置**：[搜索、试画、MCP 和绘图请求](DECISIONS.md#283-手机工具启停与绘图请求2026-12-30)已接入候选源码。修复填全搜索设置反而拒收、完整改图地址重复拼接；删除 Kotlin 整表启停、重算授权和按引擎选字段。仅静态核对，计入待合批重开项。
- **第 1 批网络**：候选原页接入[首连、实际换线和配置恢复](DECISIONS.md#285-手机线路切换与设置恢复2026-12-30)，删除 Kotlin 自判出口、读取失败当成配置损坏和关闭开关重置配置的路径。只做静态检查，未新增整批通过项。
- **第 1 批换线补充**：[网页和设备分段建连](DECISIONS.md#286-手机网页和设备分段建连2026-12-30)接入候选，删除 Kotlin 单页按固定系统名放行和直连只取首地址。当前仅静态核对。
- **第 1 批下一步**：按[原入口合批验证清单](../../native/mobile/EVIDENCE.md#第一批返工)核对网络、代理、搜索、绘图、MCP、浏览器，连同下述本机改动集中验证。以 [Verify Dalapp](../../.github/workflows/verify.yml) 的 `android-candidate` 目标核对架构、两张依赖图、成品和原页报告。
- **第 2–5 批并行推进**：[本次原页入口](MOBILE_UX.md#安卓候选的设备备份与系统入口)与[分层](ARCHITECTURE.md#安卓候选的文档与手机入口)。好友音色、语音气泡、外部 Office/PDF 正文，历史计量、加密备份和独立恢复，后台执行、通知及系统入口，设备目录、SSH 文件与 DSH 网页均已写入候选。[合批清单](../../native/mobile/EVIDENCE.md#安卓多批合并待验)只含静态核对和待验契约，未新增原页重开结论。
- **本机并行收尾**：[跨会话定位、分身压缩和动态计量](DECISIONS.md#291-私聊分身与群聊的原文定位和计量2026-12-30)、[安卓文件只读授权](DECISIONS.md#292-手机文件入口只读授权2026-12-30)、[恢复、朗读与文档预览](DECISIONS.md#293-本机恢复与朗读归属2026-12-30)、任务通知设置和工作通知回原线程已接入源码。删除候选 Kotlin 按好友遍历私聊、拿首行充当命中内容、按相邻编号猜位置的路径，以及内核沿用上次请求开销的字段。仅静态核对，新包和重开证据待[合批](../../native/mobile/EVIDENCE.md#安卓多批合并待验)。
- **继续施工**：先收口本机原版设置和交互对照、合批发现的问题、锁屏与系统入口真机贯通、成品及旧业务残留核查；[十年混合负载](../../native/mobile/EVIDENCE.md#安卓多批合并待验)另排。家庭连接仍为占位，VPS 托管助手、托管工作区、手动远程终端和 DSH 插件管理未接。VPS 服务端阶段未启动。
- 本轮从远端 `fa3921d` 合入两次本地存档及其后的候选改动；正式应用不切换内核。旧记录中的适配路径和包均已过期。

| 业务 | 本机原页已贯通 | 主要缺口 |
| --- | --- | --- |
| Agent 核心循环 | 主聊、分身带目标执行和交回、双方回看委托、插话 | 托管助手与连接、锁屏后台执行和通知回到原聊天 |
| 模型请求与流 | 圆环逐助手选模、[手填和批量添加](DECISIONS.md#268-新增模型的能力建议归-rust2026-12-29)、途中停止留回执、代理选择落盘 | 真实手机传输、代理首连与分流对照 |
| 上下文压缩 | 主聊与分身沿用所选整理模型，重开读回摘要 | 私聊统一预算、末句跨轮和改问回退、后台及补压、分身手动压缩、动态成本与实际请求对照 |
| 私聊历史 | 分页、检索、先存后交、改问停止保留新稿 | 新话题与资料页删除、原文整理、撤销和七天精简、跨会话定位、备份筛选与恢复重开、十年私聊和混合负载 |
| 工具与审批 | 资料、技能、工作区、搜索授权、MCP、分段附件、语音生成与单独交付、写入与交付分别确认 | 网络和工具改动重开、浏览器原版对照、文档与语音合批验收 |
| 群聊 | 点名、群接力、成员自动压缩、原设置配置图片生成、[中断取件](DECISIONS.md#271-生成附上成品和公开分别核对2026-12-29) | 群长聊实际负载与成员压缩点覆盖后的精简 |
| 定时任务 | [按项目选工作区](DECISIONS.md#269-定时任务只使用选定工作区2026-12-29)、审批、运行、编辑后查看原日志、撤权重授须重选 | 托管工作区；[系统唤醒和通知](../../native/mobile/product/src/main/kotlin/com/henry/dalapp/TaskSystem.kt)已接，待手机实跑 |

### 原独立面板纠偏前记录（历史）
- **候选底层进度**：针对[复核单](../../.tmp/Dalapp-245-review/REVIEW.md)的 R3/R5/R6/R7，已补长聊整句提取与容量提示、计划显式改选、手机服务与工具资料分槽保存、连接与工具取消。先前过滤监听的本机 Rust 回归 209 通过、2 忽略、3 过滤；JVM 三组通过。两项手机主机定向用例覆盖空白设置及长中文周报写入、单独交付、重开、服务更新与计划恢复。最后新增指定模型建计划入口及长聊极限保护，后者定向 6/6；本轮没有重新打 Android 包或做平台验收。W2 为宿主工作执行，桌面壳归 P5，其余继续见[返工单](P2_P3_REWORK.md#p3-返工单)。

### #245 原交付和复核记录（历史）

- **核查结论更正（2026-12-28 晚复核返工中，未提交、未推送）**：**查实了，须退回返工。P2 全项完成的结论不成立，P3 仍有大量代码工作。** 本轮针对 `.tmp/Dalapp-P2-P3-review-20261228/REVIEW.md` 完成了第一批 R1–R8 修复及第二批部分核心/宿主代码补强（隔离候选 `native/` 内实施，现用 Kotlin 主干与 `Cargo.lock` 均未改动），并完成本机离线复测；但 P2 仍有前端工作流未接通项，P3 桌面/移动端产品壳与 Linux/Android 真机验收仍未完成，**不宣称 P2 或 P3 整体完成**。
  - **第一批复查修复（R1–R8）与修复前后实测对照**：
    - **R1（发送前置条件去静默旁路）**：`send` 强制携带 `selection` / `policy` / `history`（不再静默跳过）。复放未修改的冻结脚本 `.tmp/Dalapp-P2-P3-review-20261228/main.rs:251` 与 `DeliveryCheck.java:46`（均故意省略 `policy` / `history`），由修复前静默放行变为明确拒收 `{"error":"invalid"}`（`main.rs:277` 因此在旧脚本断言处退出 101，属预期强校验效果）；`StreamingProbe` 与 `lifecycle.rs` 验证错 `policy` / 错 `history` 返回 `stale` 且不派发。
    - **R2（`Preset` 拒绝未知字段 + `usage`/选模持久化）**：`Preset` 启用 `#[serde(deny_unknown_fields)]`，`Run`/`History` 持续透出 `usage` 与 `service`/`model`。`DeliveryCheck` 传错字段 `max_output_tokens` 由修复前静默丢弃（`wire has max_tokens=77? false`）变为 `configureService` 返回 `invalid`；`StreamingProbe` 实测正确字段 `max_output=77` 进入请求体 `"max_tokens":77` 且 `usage` 跨重启完整保留。
    - **R3（原始 1024 字节长聊窗口复测）**：`Recheck` Rust 探针实测 `410-y` 由修复前 `request_bytes=896, system_bytes=281, old_rule=false, recent_answer=false` 变为 `request_bytes=799, system_bytes=126, old_rule=true, old_answer=true, recent_answer=true`；`580-y` 无首轮由 `Budget` 失败变为 `request_bytes=896, recent_answer=true`；`580-y` 有首轮不再报 `Budget`（1024 字节上限中 `current_only=808` 仅余 88 字节历史空间，1320 字节窗口下完整保真）；`dalapp-probe --test context` 5/5 通过。
    - **R4（重复工具提醒不滞留）**：`Recheck` Rust 探针第 4/5 次调用由修复前 `invocation 4: ["c3"], invocation 5: ["c3"]` 修正为 `invocation 4: ["c3"], invocation 5: []`。
    - **R5（私聊切模不破坏定时计划）**：`Recheck` Rust 探针切模后由修复前 `paused=true, confirm=true, next=None, wake_plans=0, claim=Err(Stale)` 修正为 `paused=false, confirm=false, next=Some(0), wake_plans=1, claim=Ok(Claim { run: 1, fresh: true })`。
    - **R6（资源配置原子性）**：`configureResource` 改先校验后原子落库/回滚。`DeliveryCheck` 五类资源由修复前 3 类报 `invalid` 却在重开后残留孤立记录变为 5/5 `ok` 且重开一致；`StreamingProbe` 验证非法资源配置原路拒收且重开 0 残留。
    - **R7（Android JNI 流式首字节及时取消）**：[`native/mobile/src/http.rs`](../../native/mobile/src/http.rs) 与 [`HttpChannel.java`](../../native/mobile/android/src/com/henry/dalapp/mobile/HttpChannel.java) 接入请求级异步取消回调；`StreamingProbe` 验证阻塞于首字节前的 `stop` 在 < 700ms 内调用 `Stream.cancel()` 且 `close()` 及时释放（修复前 `DeliveryCheck cancel` 超过 8.5s 死锁）。
    - **R8（Android JNI / NDK / Gradle 复验）**：`JvmProbe` 与 `StreamingProbe` 解耦后，[`native/mobile/jvm.ps1`](../../native/mobile/jvm.ps1) 与 [`native/mobile/android.ps1`](../../native/mobile/android.ps1) `-Tests` 在最终代码上复跑均为 `exit=0`（`arm64-v8a` + `x86_64` NDK Release、16 KiB `0x4000` 对齐、18 JNI 导出、Gradle Release 单测与打包校验通过、无 `INTERNET` 权限）。**注意**：仅代表桌面 JVM 与主机 NDK/Gradle 编译单测，不是 Android 模拟器或真机运行验证，也不含 `armeabi-v7a` / `x86`。
  - **第二批核心与宿主代码补强（已完成项与明确缺口）**：
    - **K5（Google / Vertex 与 7 类边界状态流转）**：[`native/resident/src/connect.rs`](../../native/resident/src/connect.rs) 补齐 Vertex AI publisher URL 与 `@` 版本模型路径识别（Bearer 走 `/v1`、Google 原生走 `/v1beta`）、HTTP 代理透传、生成参数与 reported `usageMetadata` 持久化；[`native/resident/tests/k5_k9.rs`](../../native/resident/tests/k5_k9.rs) 实测首字节前失败重发、编辑重答与回选旧答复、工具确认后拒答不重跑工具、断流 `Unconfirmed` 阻断发送直至显式核销、主动停止、重启恢复旧答复且零重复派发。
    - **K6 / W2（原文件直接修改与范围校验）**：[`native/kernel/src/resources/tools.rs`](../../native/kernel/src/resources/tools.rs) 补齐 `history_search` 执行期私聊 `scope=0` 核验、技能确认阅读激活、按项目读写授权（`dalapp-resident --test tools` 6/6）；[`native/host/src/workspace/mod.rs`](../../native/host/src/workspace/mod.rs) 新增 Windows 句柄链固定原文件直接修改 `DirectEdit`（与托管副本 `Import` 严格分离，带 `DirectEditReceipt` 并拒收替换目标与硬链接，`dalapp-host --test workspace` 4/4）。**未完成**：`DirectEdit` 尚未接入实际所有者审批与桌面/移动端客户端流程；Linux 直改代码未在 Linux 上编译或实测。
    - **K7（视觉预设路由与大文件/私密媒体核对）**：视觉调用改为通过 `Ports::connect` 与 `Preset.vision` 路由；大文件（<= 64 KiB 分块审阅）与私密媒体写入接入哈希绑定专用意图（`ApproveLargeWrite` / `ApprovePrivateMedia`）与 Android [`ReviewPanel.kt`](../../native/mobile/android/src/com/henry/dalapp/mobile/ReviewPanel.kt) 专用核对页（`dalapp-resident --test tools` 与 `android.ps1 -Tests` 通过）。
    - **K9（群聊与委托所有者控制）**：[`native/resident/src/api.rs`](../../native/resident/src/api.rs) 新增 `DeleteHandoffs` 与 `SetChannelMode`；[`native/resident/tests/k5_k9.rs`](../../native/resident/tests/k5_k9.rs) 验证邀请、静默发帖、`@` 触发配图并单次释出原件、私聊隔离、离群/重加缺席隔离、过时修订拒收、委托+取消跟进、重启不重复派发及上述新增控制。**未完成**：三端完整群聊/委托前端页面交互尚未实现。
    - **K10（选择性加密备份与隔离导入）**：[`native/kernel/src/portable/backup.rs`](../../native/kernel/src/portable/backup.rs) 与 [`database.rs`](../../native/kernel/src/portable/database.rs) 实现零新增 crate 的口令加密备份与隔离可写导入（PBKDF2-HMAC-SHA256 + ChaCha20 + 常量时间 HMAC-SHA256），导入默认解除所有资源授权并换发新家身份与新所有者凭据；[`native/probe/tests/backup.rs`](../../native/probe/tests/backup.rs) 验证短口令/错口令/1 位篡改失败不落盘、按助手与通道筛选、旧凭据拒收与显式重授权。**未完成**：桌面/移动端备份向导 UI 尚未接线。
    - **W1**：[`windows-lifecycle.ps1`](../../native/host/package/windows-lifecycle.ps1) 启动轮询改为有界超时，避免无限等待；仍未执行真实安装、自启或注册表写入。
  - **本机最终代码离线验证汇总（2026-12-28 晚）**：
    - `cargo fmt --manifest-path native/Cargo.toml --check`：通过（0 差异）。
    - `cargo clippy --manifest-path native/Cargo.toml --offline --locked --release --all-targets -- -D warnings`：通过（7 个 crate 全目标 0 警告）。
    - `cargo test --manifest-path native/Cargo.toml --offline --locked --release -- --skip chunked_reply_is_delivered_as_the_original_bytes --skip refused_connection_is_proven_unsent --skip saved_configuration_reaches_requests_after_ordinary_reopen_and_revocation_stops_it`：**206 通过，0 失败，2 忽略**（子进程测试 worker 入口），**3 过滤**（按离线策略显式仅排除 `dalapp-host` 的 3 个本地 `TcpListener::bind("127.0.0.1:0")` 测试；此为过滤后离线集，不等价于含监听测试的全量实跑）。
    - `native/mobile/jvm.ps1`：`exit=0`（`ModelProbe`、`JvmProbe`、`StreamingProbe` 全通过）。
    - `native/mobile/android.ps1 -Tests`：`exit=0`（`arm64-v8a` + `x86_64` NDK Release + Gradle Release 单测与未签名 APK 打包校验通过；无真机/模拟器运行）。
  - **仍未完成项（明确缺口，不宣称达成）**：
    - **Android 完整产品壳与真机/模拟器验收（A1–A5）**：未在模拟器/真机实跑；未建 `armeabi-v7a`/`x86`；A1 真实代理与系统凭据、A2 完整对话/设置/附件/群聊/委托/备份/工具卡 UI、A3 前台服务保活与 A4 系统边界仍待实现与实机联验。
    - **Windows 桌面壳、直改工作流与实装验收（W1–W3）**：`DirectEdit` 未接客户端审批流；无 W2 桌面/浏览器壳；未在真实用户环境或干净机执行 `windows-lifecycle.ps1` 安装、登录重启自启与系统边界实测。
    - **Linux 双架构编译与目标机运行验收（L1–L3）**：Windows 宿主机检查不能替代 Linux 运行证据；未编译/运行 Linux `amd64`/`arm64` ELF、Linux HTTPS/TLS、Linux 原文件直改、systemd 用户服务、SSH 升级/回滚/卸载及受限使用端桥接。
  - **当时的下一步**：见上方当前交接，后续按原返工单分工。

- **已保留的 P3 隔离候选**：按[决策 #240](DECISIONS.md#240-三端宿主与平台入口只在隔离候选接合2026-12-28)限定实施范围；[P3 分平台结果与复现](../../native/README.md#p3-平台宿主)区分已跑、仅构建和仅源码。现有产品、真实数据与配对不动。
  - Windows：本机普通用户[独立镜像和真实管道](../../native/host/package/README.md)已跑；不是安装、登录重启或 W02 验收。Android：[独立 Application、Compose 和 JNI](../../native/mobile/README.md) 只接隔离家；[验证边界](../../native/mobile/EVIDENCE.md)。Linux：[供包、升级中断、撤权与保留数据演练](../../native/distribution/README.md)和用户 unit 静态解析，不是宿主启动。
  - **此前宿主及面板复验**：Windows 收紧[停止进程树的确认条件](../../native/README.md#windows-离线工作区检查)，镜像自检独立排空输出，[两种线程上限](../../native/host/package/README.md#本机复验记录)均通过。Android 已在主机测试中从[听写、手动发送跑到核对、写入和朗读](../../native/mobile/README.md#本机面板旅程)；旧窗口、重名项目、基版变化和晚到选择不能沿用旧批准。
  - **工作文件**：[拍照、预览和原项目保存](../../native/mobile/README.md#拍照保存到工作文件)已接上。AndroidX 默认还给读权，现只发一次写入地址；取消、无输出、截断、暂停预览或锁屏不沿用旧结果。文件选择与拍照统一在准备和提交时核对可见项目是否重名。[主机沙箱、双 ABI 摘要及未验边界](../../native/mobile/EVIDENCE.md)已按当前源码更新。
  - **原私聊核对**：已接入[待写网页预览与找回](../../native/mobile/README.md#核对待写网页)。联系人只显示待确认提示，进聊天重读原助手最近工作。预览没有审批控件，返回重查原操作；失焦、换窗口、另一视图停止均销毁预览。验证了同名项目不能沿用旧同意，以及单独批准后原文摘要不变。用的是 Windows JNI、临时 SQLite 和沙箱 WebView，不是 Chromium 绘制或真机验收；[当前包和完整测试证据](../../native/mobile/EVIDENCE.md)。
  - **私聊交付**：转达工作交回原私聊，主人可分开确认写入与交付，按原回执取件和另存。停止转达、撤回交付与保留项目版本的边界见[决策 #241](DECISIONS.md#241-转达工作统一回原私聊转达方只能提交2026-12-28)。[手机交付与操作核对](../../native/mobile/README.md#转达与私聊交付)已区分用户取消与缺写权限；写入失败提示检查文件，不自动重试。
  - **此前复验**：[全 Rust 工作区](../../native/README.md#windows-离线工作区检查)、[桌面 JNI、Android 全套主机测试、双架构未签名 APK 和包内检查](../../native/mobile/EVIDENCE.md)均通过。使用临时家、桌面 JNI 和离线样本，Android 系统选择器及输出端由测试替身接手。

- **P2A–P2D 已跑的离线样本**：见 [P2 分项结果、退出路径和未测范围](../../native/README.md#p2-隔离业务内核)、[Windows 离线 Release 记录](../../native/evidence/p2-windows.txt)和[决策 #239](DECISIONS.md#239-隔离业务内核做到-p2d恢复只供核对2026-12-28)。
  - **此前修正**：撤权或撤回交付后，已确认的工具结果不能再用于下一次发送或替换旧答；未答问题成功改写后保留原问句；任务报过失败，后续写入不能代替修复报告。只读重建同时校验原接收方和原件，不能仅凭摘要匹配接收错误关联。
  - **核对入口**：看[移除演练](../../native/README.md#只读样本与移除演练)和[跨宿主逐项缺口](../../native/README.md#逐项核对与未测范围)。明文恢复样本需另存可信摘要回执，不能当作正式备份或可接管的家。P2 未使用正式库、实际厂商、付费调用、设备或网络，未修改 Kotlin 产品和前端样稿，未部署、提交或发布。
  - **参考**：架构资料见[全仓静态审计](ARCHITECTURE_AUDIT.md#关键发现)、[终态技术蓝图](ARCHITECTURE.md#终态架构)与[逐模块处置](ARCHITECTURE_AUDIT.md#逐模块处置)。下方旧版发布准备仅供追溯。

- **此前 P0、P1**：见[验证报告与未测项](P1_RESULTS.md)、[现有 Kotlin 对照](P0_BASELINE.md)、[复现办法](../../native/README.md#复现)和[决策 #238](DECISIONS.md#238-只验证一个可独立工作的家不切换产品2026-12-27)。以下平台结果仅适用于当时的周报切片。
  - **结果**：同一 Rust 内核在 Windows x64、WSL2 Ubuntu 22.04 x64 和临时 Android 35 x86_64 模拟器跑通自有端周报、仅传话入口撤权后续办、版本取回及五处进程中断。Android arm64 只有构建与包内证据。未在真机、真实 VPS 或两个物理设备之间联验，不据此宣称整包更快或已可切换。
  - **范围**：新增隔离 Cargo 工作区、测试包、样本与证据。未动原 Kotlin 入口、真实库、配对或界面；未接厂商、请求真实模型、注册系统服务、提交或发布。模拟器和独立 adb 已关，临时 AVD、签名密钥和 WSL 工具根已清理。既有 `.tmp/` 材料与本机定向测试副本不纳入交付。

- **手机与 Windows 前端样稿**：规范见 [DESIGN_SYSTEM.md](DESIGN_SYSTEM.md)，两份可交互样稿：[手机导航与动效](mobile-motion-demo.html)、[Windows 设置与更新](windows-settings-demo.html)。样稿只供体验评审，不决定技术架构。
  - **手机返回「先居中再退出」的来源**：Navigation 3 `1.2.2` 的默认转场是推入/返回都淡入淡出，跟手返回把离开页缩到 70% 并淡出（从缓存 AAR 字节码读出），未实机录屏确认。样稿可切到「当前版本」对比。改造方案：子页沿原路侧滑，上一页从 -25% 归位；底部面板向下收回，面板内返回只退一层；手势可跟随、取消或反向。按[原返回规则](MOBILE_UX.md#屏幕和手势)保留草稿、阅读位置和离开确认。
  - **Windows 更新**：窗口其实已有安装入口，只是不常露面。发现新版后左下角出现「更新到 …」，设置页也会多一个同名按钮（[UpdateOffer](../../desktop/src/main/kotlin/com/henry/dalapp/desktop/UpdateOffer.kt#L12-L17)）；已是最新时只剩「检查更新」。样稿改为「版本与更新」卡片：可更新、下载中（MB/百分比、取消）、准备安装、失败重试、已是最新五种状态，导航带新版圆点，确认框列出会被中断的好友。其中更新内容、取消下载、列出忙碌好友在现有 `WindowsRelease`／下载接口中都没有，正式实现时需要补上。
  - **Windows 外壳选型已定，停止对测**。路线见[决策 #233](DECISIONS.md#233-windows-与-vps-共用一套网页界面2026-12-27) 和 [#234](DECISIONS.md#234-windows-外壳选用-rust-与-tauri-22026-12-27)。正式版仍用 Swing，未开始迁移。两种原型均已加载同一网页，验证了微软拼音输入与 Windows 11 分屏菜单；浏览器批准和撤销仅在本机模拟，未接真实手机和公网 VPS。缺少 WebView2 的 Windows 10 自动补装、系统高 DPI 留待正式版验收。原型与记录留在 `.tmp/shell-spike/` 和 `.tmp/compose-spike/`，不提交。**不恢复两套外壳的对比测试；任何占用主人鼠标、键盘或前台窗口的验证须另行征得同意。**
  - **样稿验证**：Chromium 实渲染。手机 390×844 走查推入、边缘拖动 50% 后回拉取消、拖过 35% 完成返回、面板分层返回与下拉收起、弹窗；当前版本对比、深色。Windows 在 1280×800、536×739、1920×1080（深色）下走查设置分类、项目授权与移除、受邀连接、更新成功与失败、模型浮层键盘选择及 `Esc` 原路返回。均无脚本错误。未实机、未录屏、未测非 100% 缩放。
  - **Windows 设置**：主人反馈 v0.0.35 设置把导航、操作和整份服务清单混在一页。对照[手机设置](../../app/src/main/kotlin/com/henry/dalapp/ui/screens/SettingsHubScreen.kt#L61-L95)与[桌面样稿](windows-demo.html#L1812-L1858)，`fa3921d` 已移除旧清单并加入分栏，但[项目文件夹与受邀访问](../../desktop/src/main/kotlin/com/henry/dalapp/desktop/DesktopSettings.kt#L147-L149)仍有中转页。建议先评审 536×739 窄窗和宽窗的设置目录、项目授权及聊天选模型，再统一其余桌面流程。仅核对截图、源码与版本差异，未实机验收。

- **准备正式发布 v0.0.36**。本地 `main` 与 `origin/main` 基线同为 `b168c32`，远端最新标签是 `v0.0.35`；发布版本按工作流规则为 `v0.0.36`。说明见 [v0.0.36 发布说明](../releases/v0.0.36.md)。
  - 内容：自有设备统一配置和原好友/私聊互通；旧配对明确确认同步；邀请设备保持独立授权；好友创建简化、聊天内精确切换模型；自动网络选择与直连/中继；Windows 窗口按已选样稿恢复真实宿主数据；保留 #229 兔子图标。技术决定见 [#229–232](DECISIONS.md#229-windows-窗口与快捷方式共用正式图标2026-12-27)。
  - v0.0.35 的 Windows 偏差原因：真实宿主接入 Swing 时重新排了窗口、消息列表和输入区，未照评审稿；本版恢复窗口栏、侧栏、阅读分栏、对话和输入区层次及窄窗切换，没有用样稿假数据代替真实宿主。
  - 静态验证：105 份 Kotlin PSI 语法通过，28 份变更 XML 可解析；`git diff --check` 按 CRLF 行尾规则检查通过。桌面模块额外做了依赖、调用和假数据静态审查，未发现确定问题。未本机构建或运行测试；由正式工作流执行 WebView 检查、全量 Gradle 测试、Windows 测试和打包。协议 HostWire 30，手机、Windows、VPS 须配套升级。
  - `.tmp/` 内是本地临时材料，不纳入发布提交。
  - 推送后跟踪本次 `main` 正式工作流，直到 WebView 检查、Gradle 测试通过且签名 Release APK 构建开始；之后按实际工作流状态交接。设备实际旅程仍需后续实机核对。

- **Windows 图标修正随 v0.0.36 发布**。主人在 v0.0.35 看到窗口棕色 D、任务栏 Java 图标；按[决策 #229](DECISIONS.md#229-windows-窗口与快捷方式共用正式图标2026-12-27)改为兔子图标并加入 MSI，安装包核对见[脚本](../../server/windows/VerifyInstaller.ps1#L40-L48)。

- **v0.0.35 正式发布（首个 Windows 安装包）**：主人授权一次发布第一至三阶段全部已完成改动，并要求 Windows 版接入正式发布、用正式版实测更新，不在本机装开发版。[本版说明](../releases/v0.0.35.md)，见[决策 #228](DECISIONS.md#228-windows-安装包随正式发布窗口内更新2026-12-27)。提交前本地与远端 `main` 同为 `b438a3a`，最新标签 `v0.0.34`。不提交 `.tmp/` 临时脚本与截图。
  - **新增**：[Release Dalapp](../../.github/workflows/release.yml) 拆为定版、手机、Windows、上架四个任务；Windows 任务在 `windows-latest` 跑宿主与窗口测试、Temurin 21 JRE 组装、隔离启动与 MSI 逐文件核对，两包都成功才上架。窗口新增 [DesktopUpdate](../../desktop/src/main/kotlin/com/henry/dalapp/desktop/DesktopUpdate.kt)、[UpdateOffer](../../desktop/src/main/kotlin/com/henry/dalapp/desktop/UpdateOffer.kt)；宿主新增仅本机管道可用的 `localShutdown`。最新版地址移到 [DalappRelease](../../core/host/src/main/kotlin/com/henry/dalapp/host/DalappRelease.kt)，手机与窗口共用。
  - **本机验证**（主人授权发布后仅跑定点检查）：`:app:compileDebugKotlin` 通过；桌面 17 项（新增 [DesktopUpdateTest](../../desktop/src/test/kotlin/com/henry/dalapp/desktop/DesktopUpdateTest.kt)）、`ServerEngineTest`（新增本机停宿主用例）、`FamilyLinkTest`、`WindowsEndpointTest` 通过。镜像冒烟测试新增「停宿主后正常退出」，只在云端 Windows 任务执行。未本机打 MSI 或 APK，未安装。
  - **[v0.0.35 已上架](https://github.com/Hhhhenrry-HA/Dalapp/releases/tag/v0.0.35)**（2026-12-27 16:03，北京时间）：`main` 的 `b168c32` [正式流程](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52077848684)四项任务全部成功，含 Android 测试与签名构建、Windows 测试与安装包核对。GitHub 最新正式版接口已返回 APK 和 Windows x64 MSI，两包均已上传并带 SHA-256 摘要。
  - **待实测**：首次安装按 [W02](WINDOWS_DESIGN.md#验收)；更新按 W09，需等下一个正式版。v0.0.35 是第一个带更新功能的 Windows 版。之后集中实测 H01–H05、D01–D06。
  - **三端实测反馈（v0.0.35，改造已落地，纳入 v0.0.36 发布）**：主人要求手机、Windows、VPS 作为同一套系统，去掉每台设备逐项勾选配置的步骤；API 自动同步，添加好友不列模型，模型在聊天中选择。本次以自有配对统一同步、旧配对显式确认、创建不依赖可用模型、手机与 Windows 聊天内换模型解决上述问题；各权限边界与清理规则见 #230–232。
  - **W03a 首次配对受阻（v0.0.35 实机反馈，地址选择已修正，待复验）**：主人反馈手机无法配对。只读检查发现正式版宿主只在 WSL 虚拟网卡上等连接，未在当时联网的 WLAN 地址上监听。[WindowsLan](../../server/src/main/kotlin/com/henry/dalapp/server/WindowsLan.kt#L215-L217) 按枚举顺序返回包括虚拟网卡在内的私网地址，[窗口](../../desktop/src/main/kotlin/com/henry/dalapp/desktop/Desktop.kt#L60-L65)首次默认取第一项。新版按 Windows 路由选择实际网络并自动出码；配套更新后仍需实机验证。
  - **首轮云端（`a1240ea`）**：手机任务测试通过、签名开始；Windows 任务宿主 214 项中 173 项失败，均为环境所致：托管机 TEMP 是 8.3 短名（`RUNNER~1`），被宿主按别名路径拒绝；托管机以管理员提权运行，新文件默认归 Administrators，私有存储按设计拒绝。工作流改用 `RUNNER_TEMP`，并由 [windows-user-owner.ps1](../../.github/scripts/windows-user-owner.ps1) 把该步骤及子进程的默认所有者设为当前用户，等同普通未提权用户；不改宿主代码或断言。第二轮（`c55e92a`）剩 4 项：真实 PowerShell 命令的等待预算（5 秒、8 秒、默认 30 秒）在冷启动托管机上不够，已放宽等待时间并让后台子进程睡得更久，断言不变；第三轮（`e030bb4`）剩宿主审批用例的工具默认 5 秒等待，改为显式 `wait_ms`，并在收到回执前持续等待对话变化（第四轮 `42ad530`：实时输出会先唤醒一次）。第五轮（`42f1771`）Windows 测试全过，镜像冒烟测试失败：托管机 ANSI 代码页不能表示临时目录中的中文，经 `-Duser.home` 传给打包宿主后路径损坏；改为选用当前代码页能表示的非 ASCII 名称。安装版的宿主不经命令行传路径，不受影响。
  - **待主人决定**：关闭 UAC 或从提权终端启动时，Windows 宿主会因同一所有者检查无法启动。可在宿主启动时把进程默认所有者设为当前用户（与上面 CI 做法相同），未改。

- **第三阶段「用 Dalapp 开发 Dalapp」已随 v0.0.35 提交。** 按差距审计补齐 Windows 常驻好友在本仓库做真实改动的必经环节。2026-12-27 收工前全量（含 #224–#226）：`:app:compileDebugKotlin` 通过；共享宿主 34、运行时 247、模型接口 59、宿主 213（跳过 7 项 Linux 专用）、桌面 15、数据层 280、设备环境 8、聊天 185、扩展 6、记忆 5、设置 7、环境 142（跳过 7）项，零失败。环境中 CommandSpillRecoveryTest 原只在拒绝访问时跳过，Windows 对打开文件改名报共享冲突，已按用例本意一并跳过。未截图、未上机。
  - **项目工具位置**（[决策 #223](DECISIONS.md#223-项目登记工具位置与按-gitignore-查找2026-12-27)）：项目可登记最多 8 个工具文件夹，只对该项目的命令排到 PATH 最前，含 `java.exe` 的 `bin` 同时给出 `JAVA_HOME`；好友自己的工作区与宿主自身环境不变。窗口添加项目时按当前用户环境预填 Git 与 Java。新列在同批 schema 13 内。
  - **项目查找**：glob/grep 在项目文件夹中跳过 `.git` 与 `.gitignore` 命中项（[GitIgnore](../../core/environment/src/main/kotlin/com/henry/dalapp/env/GitIgnore.kt) 实现常用子集，方括号不匹配，按大小写区分）；明确指定的根目录照搜。
  - **命令**：`shell_output` 单次等待上限 30 秒→2 分钟；实测 Windows PowerShell 5.1 中原生命令用 `2>&1` 会在第一行错误输出时中止，命令说明已写明不要重定向。
  - **提示词**（主人授权先改、日后统一清理）：项目文件夹先读规则文件与 `git status`/`git diff`，说明改动范围与验证办法；Windows 命令说明补工具位置与 `2>&1`；宿主的委托说明写明链接宿主只交回文字。
  - **[文件改动对照与工具步骤](DECISIONS.md#222-文件改动对照与工具步骤共用一套投影2026-12-27)**：协议与库版本不变。
  - **改了什么**：调用与回执配对迁到 [core/host ToolTimeline](../../core/host/src/main/kotlin/com/henry/dalapp/host/ToolTimeline.kt)，手机改为引用；按行号修改的回执与审批预览带 `oldPreview`；新增 [FileDiff](../../core/environment/src/main/kotlin/com/henry/dalapp/env/FileDiff.kt)。手机审批卡与对话框、步骤详情画对照（[FileDiffView](../../feature/chat/src/main/kotlin/com/henry/dalapp/feature/chat/FileDiffView.kt)）；窗口审批对话框画对照，聊天里一组步骤一行，点开在右侧阅读区（[DesktopSteps](../../desktop/src/main/kotlin/com/henry/dalapp/desktop/DesktopSteps.kt)）。
  - **新增检查**（已运行通过）：[FileDiffTest](../../core/environment/src/test/kotlin/com/henry/dalapp/env/FileDiffTest.kt)、[FilePatchTest](../../core/environment/src/test/kotlin/com/henry/dalapp/env/FilePatchTest.kt) 中 `oldPreview` 断言；配对用例拆为 [共享](../../core/host/src/test/kotlin/com/henry/dalapp/host/ToolTimelineTest.kt) 与 [手机阅读](../../feature/chat/src/test/kotlin/com/henry/dalapp/feature/chat/ToolTimelineTest.kt) 两份。
  - **新增检查**另有 [GitIgnoreTest](../../core/environment/src/test/kotlin/com/henry/dalapp/env/GitIgnoreTest.kt)、`LookupTest` 项目查找、[CommandToolDirsTest](../../server/src/test/kotlin/com/henry/dalapp/server/CommandToolDirsTest.kt)、`ServerProjectsTest` 工具位置。
  - **[实时输出、拒绝说明、路径分隔符与阅读区跟随](DECISIONS.md#224-命令实时输出拒绝说明与阅读区跟随2026-12-27)**（2026-12-27 后续，已编译并运行测试）：HostWire 仍为 29，新增 `commandTail` 动作与回复字段。`CommandSession` 按工具调用 wire ID 给出内存中最近 8 KiB；宿主经 `ServerTurn.onCommands` 只在执行中的运行公开会话；本机窗口阅读区与管理手机宿主私聊的命令详情每秒轮询，使用端不开放。`ApprovalDecision` 带可选拒绝说明，进入 SKIPPED 回执 `userNote`；宿主、本机审批、手机代答（`LocalPhoneTurns`）都校验。改动对照按 `diffPathKey` 把 `\` 当 `/` 匹配。窗口阅读区随渲染按组锚点重绘并保留位置。
    - **验证修正**：`AgentRunnerContractTest` 新用例插入时吞掉了下一用例的函数头，已补回；`ServerEngineTest` 有 7 处审批请求复制自带正文的发送请求，审批现在把 `text` 当拒绝说明，已在这些复制处清空 `text`（真实客户端的审批请求都新建，不带正文）。群聊审批与查看其他设备好友（`FamilyChatScreen`）暂无拒绝说明；使用端和手机本机 SSH 命令暂无实时输出。
    - **新增检查**（已运行通过）：`CommandSessionTest` 实时输出跟随调用与收尾、`AgentRunnerContractTest` 拒绝说明进回执与校验、`LocalPhoneTurnsTest` 代答附说明与超长拒收、`FileDiffTest` Windows 分隔符；`DesktopChatTest`、`FamilyDesktopTest`、`DelegationCardProjectionTest` 跟随签名调整。
  - **未做（按优先级）**：使用端（非本机窗口）的私聊不含工具调用。多项长期工作已定（[决策 #227](DECISIONS.md#227-多项长期工作换话题靠工作区并行靠多位助手2026-12-27)）：换话题靠工作区，并行靠多位助手，同一项目同一时间只交给一位助手。
  - **[JVM 输出编码](DECISIONS.md#225-windows-命令中的-jvm-统一输出-utf-82026-12-27)**：实测中文 Windows 下 java 子进程输出为 GBK 乱码，命令环境改设 `JAVA_TOOL_OPTIONS` 输出 UTF-8；[WindowsShellTest](../../server/src/test/kotlin/com/henry/dalapp/server/WindowsShellTest.kt) 新增用例已通过（同组 8 项、工具位置 3 项、运行时 2 项）。
  - **[中继与委托链接生命周期](DECISIONS.md#226-中继与委托链接的生命周期收口2026-12-27)**：只读审查第二阶段后修正——中继只在直连时可改（防止经中继改设置时回复被切断、两端各改一半）；关闭时宿主删中继钥；未配对启动必清路线；新增服务器被拒时撤回钥行；中继服务器不可卸载；撤销链接授权停止其在跑任务；发起侧投递前核对待办仍在。[FamilyLinkTest](../../server/src/test/kotlin/com/henry/dalapp/server/FamilyLinkTest.kt) 新增「撤销链接停止交来的任务」。之后宿主 213 项（跳过 7）、数据层 280、设备环境 8 项全过。未处理：服务器指纹变更后需主人重设中继；目标清空历史期间重试的重复接收窄窗口。
  - **下一步**：请主人按 [集中实测清单](WINDOWS_DESIGN.md) H01–H05、D01–D06 上机；中继、重新寻址与委托链接尚无端到端测试，VPS 需 OpenSSH ≥ 7.8 才支持 `permitlisten`。

- **第二阶段「家庭互联」已随 v0.0.35 提交，待集中实测。** 2026-12-27 全部受影响模块编译、单测通过（数字见上方第三阶段条目）；中继、寻址、委托链接只有单元与回环检查，未真机、未连真实 VPS。协议 HostWire 29、宿主库 schema 13，手机、窗口、宿主须配套更新。
  - **[宿主项目文件夹](DECISIONS.md#218-宿主项目文件夹按好友授权2026-12-27)**：Windows 与 VPS 共用。登记多个真实文件夹并按好友授权；常驻好友的文件工具和命令在授权文件夹里工作，审批沿用好友自己的模式。`TurnWorkspaces` 手机与宿主共用；管理手机「设备管理 → 项目文件夹」、Windows「设置 → 项目文件夹」。检查：[AssistantToolsTest](../../core/environment/src/test/kotlin/com/henry/dalapp/env/AssistantToolsTest.kt)、[ServerProjectsTest](../../server/src/test/kotlin/com/henry/dalapp/server/ServerProjectsTest.kt)。
  - **[管理手机好友使用宿主项目文件夹](DECISIONS.md#219-管理手机好友经配对使用宿主项目文件夹2026-12-27)**：经 [RemoteProjects](../../core/environment/src/main/kotlin/com/henry/dalapp/env/RemoteProjects.kt) 与独立 `PROJECT` 通道读写、运行命令，撤权即停。其他使用端不能访问项目文件夹；手机端名单只在连接刷新时更新。
  - **[换地址重新寻址与经 VPS 中继](DECISIONS.md#220-换地址重新寻址与经-vps-中继2026-12-27)**：[LanBeacon](../../core/environment/src/main/kotlin/com/henry/dalapp/env/LanBeacon.kt) 只给地址线索，固定证书是唯一信任依据；[SshRelay](../../core/environment/src/main/kotlin/com/henry/dalapp/env/SshRelay.kt)、[WindowsRelay](../../server/src/main/kotlin/com/henry/dalapp/server/WindowsRelay.kt)、[LanRoutes](../../core/data/src/main/kotlin/com/henry/dalapp/storage/LanRoutes.kt)；生命周期收口见[决策 #226](DECISIONS.md#226-中继与委托链接的生命周期收口2026-12-27)。**待实测**：VPS 的 OpenSSH 须 ≥ 7.8 才认 `permitlisten`；JSch 远程转发、两段转发后的证书核对、Android 多网卡与 Windows 防火墙下的寻址广播、切换期间已写出请求只核对不重发。
  - **[宿主之间的委托链接](DECISIONS.md#221-宿主之间的委托链接2026-12-27)**：目标只登记「只接收委托」授权（不能聊天、审批、停止或碰文件），按运行编号幂等接单，重启后只查状态。跨宿主结果只带文字。检查：[FamilyLinkTest](../../server/src/test/kotlin/com/henry/dalapp/server/FamilyLinkTest.kt)。
  - **使用端**：[一部管理手机、多个独立使用端](DECISIONS.md#215-一部管理手机与独立使用端2026-12-26)。Windows 使用端（[FamilyPage](../../desktop/src/main/kotlin/com/henry/dalapp/desktop/FamilyPage.kt)）、Android 使用端（[FamilyAccess](../../core/data/src/main/kotlin/com/henry/dalapp/storage/FamilyAccess.kt)）经局域网邀请或 VPS 独立使用通道（`clientVpsApply`，不授予 Shell、不发管理凭据）接入原名单与私聊；[管理手机本机好友](DECISIONS.md#217-手机本地好友沿用原私聊接单2026-12-26)可开放给电脑。使用端私聊不含工具步骤与实时输出，拒绝说明只在管理端。

- **第二阶段早期记录（下列验证数字为当时快照，现状以上方条目为准）。** 主人确认[一部管理手机、多个独立使用端](DECISIONS.md#215-一部管理手机与独立使用端2026-12-26)。按[四阶段路线](BLUEPRINT.md#产品路线)先完成家庭互联，再完成[用 Dalapp 开发 Dalapp](BLUEPRINT.md#用-dalapp-开发-dalapp)；到可以实际开发时再请主人集中实测。期间仅用隔离目录、模拟服务和回环连接验证。现有 DSH 入口与数据未改。
  - **宿主侧已接通，未提交**：[使用端授权](ARCHITECTURE.md#使用端授权)已接入 Windows 和 Linux 共享宿主；协议升至 HostWire 28，需要手机、窗口和宿主配套更新。按授权进入原名单和私聊、发送与核对原运行、审批、停止、上传及按交付回执取件。使用端不进入管理手机的同步路径。
  - **局域网入口，未提交**：[管理手机](MOBILE_UX.md#局域网设备连接)可对已配对的 Windows 邀请、核对、按好友选择、拒绝和撤销。另一台电脑在初次配对页点「使用其他设备上的好友」，或在「设置 → 家庭互联」粘贴一次性邀请。无需先给使用端电脑配对或分享模型。手机只在原管理连接上操作；[Windows 使用端](../../desktop/src/main/kotlin/com/henry/dalapp/desktop/FamilyPage.kt)按[独立登记与原私聊](DECISIONS.md#216-使用端登记与跨设备私聊2026-12-26)接入。地址变化自动发现、Android 作为使用端、移动端真机交互都未验收。
  - **手机好友，未提交**：[手机端开启与授权](MOBILE_UX.md#局域网设备连接)后，电脑沿用原名单和私聊，显示文字、流式回复与交付正文，按授权发送、处理普通审批和停止；[原库接单与授权边界](DECISIONS.md#217-手机本地好友沿用原私聊接单2026-12-26)。未开放手机文件、手机专属审批和异地连接。局域网地址须手动选择，关闭后不自动重启。
  - **手机接入隔离验证**：151 个变动源码与构建文件跟隔离副本哈希一致。Android `:app:compileDebugKotlin` 通过，数据层 12、聊天 11、设备环境 8、桌面 7 项通过（含既有回归）。[Room 原库与回环 TLS](../../core/data/src/test/kotlin/com/henry/dalapp/storage/PhoneHomeTest.kt)覆盖接单丢回执后重连、原草稿保留、原文与临时文字去重、模型或历史变化、撤销、关闭和更换同编号好友；[原审批卡](../../feature/chat/src/test/kotlin/com/henry/dalapp/feature/chat/LocalPhoneTurnsTest.kt)覆盖两端竞争与旧操作。模型轮次用替身，未在真机验证系统密钥、权限、进程与前台运行。
  - **前一轮 Windows 使用端隔离验证**：130 个变动源码与构建文件和隔离副本哈希一致。Windows 宿主全套 200 项，193 通过，跳过 7 项 Linux 专用；共享宿主 16 项、桌面 14 项及离屏探针 1 项、设备环境 8 项、数据层 4 组 21 项通过；Android `:app:compileDebugKotlin` 通过。用[真实 TLS 回环](../../server/src/test/kotlin/com/henry/dalapp/server/WindowsLanTest.kt)及[临时 DPAPI 存储](../../server/src/test/kotlin/com/henry/dalapp/server/WindowsClientKeysTest.kt)验证旧配对码失效、申请回执丢失、重新打开宿主和客户端、订阅原对话及在线撤销。只重建测试实例与存储，未重启机器。[窗口双设备用例](../../desktop/src/test/kotlin/com/henry/dalapp/desktop/FamilyDesktopTest.kt)刻意使用相同姓名、助手编号、消息编号、游标和模型编号，核对草稿、显示、模型来源、丢回执后只向原设备查询、不串到本机及撤权清空。不是两台实机或手机端到端验收。
  - **上一轮宿主侧验证**：WSL Ubuntu 22.04 六组宿主检查 103 项，102 通过，跳过 Windows 专用 1 项。覆盖[跨端私聊、审批、取件和订阅撤权](../../server/src/test/kotlin/com/henry/dalapp/server/ClientChatTest.kt)等。
  - **原库升级**：用旧版 Linux 分发包在临时用户目录写入 schema 10/协议 27 数据，换新包后核对 schema 11/协议 28 客户端初始为空、发出与取消邀请、原配对和原设备编号保留。历史、模型授权、任务、密钥、记忆、文件和导入回执保留；原操作重试未重复执行，续聊携带旧答复。只调用本地模拟服务两次。
  - **当时的下一步**（已完成，见上方）：VPS 独立使用通道、Android 使用端、异地工具与委托、直连与中继切换。

- **Windows 第一阶段：[五步代码已接通](WINDOWS_DESIGN.md#施工顺序)，已随 v0.0.35 提交，待实机验收。** [同一套宿主](ARCHITECTURE.md#windows-目标结构)按[决策 #209](DECISIONS.md#209-宿主按进程选择系统实现2026-12-26)选择 Linux 或 64 位 Windows。没有新建助手库、配置或审批流程。
  - **第 1、2 步**：接入[系统层实现](WINDOWS_DESIGN.md#需要替换的系统层)、[本机来源权限](DECISIONS.md#210-本机窗口使用当前-windows-用户身份2026-12-26)和[文件核对及恢复](DECISIONS.md#211-windows-工作区只变更已核对的对象2026-12-26)。本机私聊与手机共用接单、任务和交付；本机入口不能登记手机、下发配置或冒用手机凭据。
  - **最终快照隔离回归**：Windows 宿主 29 组 189 项，182 通过，跳过 Linux 专用 7 项；WSL Ubuntu 22.04、OpenJDK 21 宿主 24 组 165 项，164 通过，跳过 Windows 上传联接 1 项；Linux 环境 18 组 124 项全过。覆盖 PowerShell 进程树、并发管道、单实例、DPAPI、ACL、目录联接、硬链接、审批后换名、上传续传、导入和编辑中断。桌面 11 项、共享宿主客户端 12 项、Android 聊天 198 项、设备环境 8 项、数据层所选 9 组 72 项均通过；Android `:app:compileDebugKotlin` 通过。以上零失败，不把离屏探针或跨平台重复用例计为新增覆盖。
  - **[W01](WINDOWS_DESIGN.md#验收) 本地演练通过**：在临时 Linux 用户目录先启动 `b438a3a` 原版分发包，配对并写入服务、助手、历史、任务、记忆、文件与导入回执，再用最终快照的 Linux 分发包接手同一目录。原设备、配对、密钥、助手、历史、配置、任务、记忆、文件及导入回执保留；旧配置被拒绝，重试不重复导入或发起请求，续聊携带原答复；仅调用回环模拟服务 2 次。不把本地演练算作真实 VPS 验收。
  - **第 3 步**：[独立镜像与 MSI](DECISIONS.md#212-windows-分发和登录启动2026-12-26)在临时目录验证。WiX 5.0.2、JBR 21.0.10 本机样本，`windowsInstallerTest` 验证含桌面客户端的 MSI，解包后 440 个文件逐一与已测镜像一致。临时用户目录清除外部 Java 路径，由内置 javaw 启动、当前用户管道握手、拒绝第二写入者、重启后原编号不变。核对的是安装包内的启动命令和用户范围，**未实际安装、改自启或重启登录**，W02 仍需干净系统验证。JBR 样本只做本机测试，未作为可再分发运行环境交付。
  - **第 4 步**：[首次登记和重连](DECISIONS.md#213-局域网登记与本机配对页2026-12-26)接入[原设备管理](MOBILE_UX.md#局域网设备连接)。[本机回环](../../server/src/test/kotlin/com/henry/dalapp/server/WindowsLanTest.kt)验证拒绝无授权、过期、已刷新、指纹错误与重复登记；忽略首次成功回执，重启后原令牌核对成功，模型同步、建助手、撤销、拒绝过时配置与本机同一名单通过。只使用临时密钥和回环，不等于真机扫码或实际网络重连。
  - **第 5 步**：[桌面客户端](DECISIONS.md#214-桌面私聊沿用宿主回执2026-12-26)接入本机名单、创建好友、私聊、拖放与选文件、停止、单次审批、成品预览和另存为。支持聊天、并排、工作三种布局、设置、查看已收到的服务及收起到托盘。模型和配置由手机管理。窗口内切换好友或设置保留草稿；退出窗口不保留未发草稿。Office 只预览部分文本，不还原版式；WebP 等不能预览的格式可另存为。窗口只做私聊取件，不提供任务或群聊专用取件页。第一阶段只列本机助手；其他设备的接入进度见上方「家庭互联」。
  - **周报验证**：[宿主集成测试](../../server/src/test/kotlin/com/henry/dalapp/server/ServerEngineTest.kt#L90-L162)用模拟模型和临时工作区，验证上传、同一运行两端发送只接单一次、电脑同意后手机不能反向审批、同一私聊由手机续改并重新取件。[窗口测试](../../desktop/src/test/kotlin/com/henry/dalapp/desktop/DesktopChatTest.kt)覆盖回执丢失、过期审批、交付正文和切换布局；另用临时数据离屏绘制 1020×670 私聊，点击成品打开 1180×690 并排预览，缩到 356×550 后返回原对话。不是两台实机端到端测试。
  - **下一步**：按[验收表](WINDOWS_DESIGN.md#验收)在独立 Windows 环境实装、重启登录和卸载保留数据；用 Android 真机验证扫码、权限、局域网防火墙、断网恢复、双端审批及周报续改。当前自动重连使用配对时的地址，不做地址变更后的自动发现。还未实测手机离线过夜、宿主断电恢复和系统剪贴板、输入法、托盘、不同缩放比例的完整操作。真实 VPS 未触碰，未用真实模型或凭据，未安装、改自启、部署、提交或推送。
  - **仅限[离线样稿](windows-demo.html)的验证**：17 种尺寸（320×580 至 2557×1439）的首屏审批、预览和八页设置；走查反向切换、长对话贴底、减少动态效果、五个输入工具、分栏、拒绝后再申请及允许一次。更换主题返回后保留草稿、待发附件和周报阅读位置。

- **v0.0.34 正式发布**：主人授权发布[手机与 VPS 群聊答复交付和点名协作](../releases/v0.0.34.md)，见[决策 #206](DECISIONS.md#206-群聊交付与点名协作2026-12-26)。提交前本地与远端 `main` 同为 `42bc655`，[v0.0.33 已上架](https://github.com/Hhhhenrry-HA/Dalapp/releases/tag/v0.0.33)。手机与 VPS 需配套升级至 HostWire 27。本次不带 Windows 评审或临时文件，按[正式发布约定](../../AGENTS.md#发布)跟到云端检查通过、签名 APK 开始构建。
  - **审查修正**：按决策 #206 补齐批内编号冲突、交还后只读核对、连续压缩预演边界和超长审批的处理及回归源码。待联验长点名重写后只审批修正稿，媒体服务不提前调用。
  - **验证范围**：仅静态检查，未编译、运行测试、上机、部署、提交或推送。待联验：开关两侧手机与 VPS 互相点名、自动与逐次确认、拒绝后改发说明；计划受阻时不带出未验收附件；带图和语音时按顺序只发一次；断线核对原任务不重复执行；切换工作要求后刷新用量和手动压缩。

- **v0.0.33 正式发布**：主人授权发布[系统分享修正](../releases/v0.0.33.md)，见[决策 #202](DECISIONS.md#202-系统分享选聊天即追加2026-12-26)。提交前本地和远端 `main` 同为 `727a6a0`，[v0.0.32 已上架](https://github.com/Hhhhenrry-HA/Dalapp/releases/tag/v0.0.32)。本次不带 Windows 评审或临时文件，按[正式发布约定](../../AGENTS.md#发布)跟到云端检查通过、签名 APK 开始构建。
  - 已核对接收人、队首和草稿追加路径，完成 Kotlin PSI、资源 XML 与差异静态检查。未在本机构建、运行测试或上机。待真机验未知文件确认和取消、已有草稿追加、目标失效后重选，以及敏感文件仍不可进聊天。

- **v0.0.32 正式发布**：主人授权发布[三项聊天界面修正](../releases/v0.0.32.md)，见[决策 #200](DECISIONS.md#200-工具卡操作与进群定位2026-12-25)。提交前本地与远端 `main` 同为 `fb72c28`，[v0.0.31 已上架](https://github.com/Hhhhenrry-HA/Dalapp/releases/tag/v0.0.31)。本次不夹带 Windows 评审与临时文件；按[正式发布约定](../../AGENTS.md#发布)跟到云端检查完成、签名 APK 开始构建。
  - 已补[进群定位回归](../../feature/chat/src/test/kotlin/com/henry/dalapp/feature/chat/GroupChatPresentationTest.kt)并做 Kotlin 语法和差异检查。未在本机构建、运行测试或上机。待真机验证：手机和 VPS 连续使用工具后成功答复，工具卡收起无多余操作；首次和再次进群核对末行、长消息、主动上翻和搜索；检查自设头像及无照片时的占位和复制位置。

以下为 v0.0.31 发布前的历史交接：[正式流程](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/51798403841)。

- **未发布：修复手机独立代理下明文 HTTP 的连接复用，以及模型断线误报工具结果不明。** 见[决策 #197](DECISIONS.md#197-模型断线与工具回执分开处理2026-12-25)。已补[网关连接与工具回执](../../core/runtime/src/test/kotlin/com/henry/dalapp/agent/ModelRetryTest.kt)、[传输故障分类](../../core/llm/src/test/kotlin/com/henry/dalapp/agent/ProviderFailureTest.kt)和 [VPS 恢复与核对](../../server/src/test/kotlin/com/henry/dalapp/server/ServerEngineTest.kt)回归用例。
  - **静态检查**：工作区 24 份变更 Kotlin 文件通过 PSI 语法解析，31 份变更文本通过严格 UTF-8 检查，1 份 XML 可解析，`git diff --check HEAD` 通过。未做类型检查、编译、运行测试、上机、请求真实模型、部署或推送。
  - **待验**：手机开启独立代理和国内直连，使用 `http://` 模型地址连续调用工具。模拟回执已落库后、下一次模型请求在响应头前断开，核对重连后不重复审批和执行；持续断开则核对[恢复入口](MOBILE_UX.md#屏幕和手势)，另验等待中停止不再发请求。

- **未发布：私聊「继续」改为重试失败的模型步骤，不续写正文。** 见[决策 #195](DECISIONS.md#195-重试模型步骤而非续写正文2026-12-25)和[手机交互](MOBILE_UX.md#屏幕和手势)。手机、VPS 须配套升级至 HostWire 26。已补[模型请求](../../core/runtime/src/test/kotlin/com/henry/dalapp/agent/ModelRetryTest.kt)、[手机存储](../../core/data/src/test/kotlin/com/henry/dalapp/storage/ReplyVersionRepositoryTest.kt)、[VPS 执行](../../server/src/test/kotlin/com/henry/dalapp/server/ServerEngineTest.kt)、[错误栏](../../feature/chat/src/test/kotlin/com/henry/dalapp/feature/chat/MessageActionsTest.kt)和分页回归。21 份 Kotlin 通过 PSI 语法检查，资源 XML、UTF-8 与差异检查通过。未编译、运行测试、上机、部署或推送。
  - **待验**：查天气，三次工具完成后模型连续 503，尚无正文也应在报错旁看到「继续」；点后检查三份回执、审批和外部调用次数，允许新工具。再验首请求失败「重试」、半截草稿不进入重试请求、关闭后操作栏可找回、结果不明先核对。

- **v0.0.30 第二轮云端修正**：`1e67f32` 的[正式流程](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/51744063584)已通过 WebView 检查及全部源码、测试源码编译；Gradle 全量测试仅手机存储的备份版本用例失败。该用例仍拒绝“未回答的问题编辑成功后保留原问句”的合法版本，与[决策 #192](DECISIONS.md#192-私聊重答与继续2026-12-25)及已通过的存储用例冲突。改为验证完成／中断的纯问句版本均可完整导出导入，并保留错位、重复编号、附件夹带的拒绝检查，另补多条问句拒绝。不改生产校验、工作流或测试数量，重推后仍执行全部测试。

- **v0.0.30 首轮云端修正**：`65a1d17` 的[正式流程](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/51743483179)通过 WebView 检查，但新增共享测试目录使用了 AGP 旧版 source-set 访问器，在 Gradle 配置阶段类型转换失败，未进入源码编译或测试。手机存储与聊天模块改用当前 `com.android.build.api.dsl.LibraryExtension` 的 Kotlin 目录集合，保留全部共享测试；不改断言或工作流，重推后继续正式验证。

- **v0.0.30 正式发布准备**：主人已授权发布当前全部已完成改动，[本版说明](../releases/v0.0.30.md)。已核对远端与本地 `main` 同为 `6959557`，最新标签 `v0.0.29`，[上版正式流程](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/51614941923)已成功。本次交付下列私聊、跨宿主一致性、绘图和顶栏修复，不提交临时目录、日志、截图或凭据。按[正式发布约定](../../AGENTS.md#发布)由云端执行 WebView 检查、全量测试与签名构建，跟到测试通过且签名构建开始后交接；不本机构建或运行测试，不调用真实媒体服务、不连接或部署 VPS。下列未发布和静态检查记录是此次提交前状态，实际云端结果以本次运行记录为准。

- **未发布：手机和 VPS 私聊已区分重答、编辑与继续。** 交互见[屏幕和手势](MOBILE_UX.md#屏幕和手势)，历史和回执归属见[决策 #192](DECISIONS.md#192-私聊重答与继续2026-12-25)。两端需配套升级[私聊协议](../../core/host/src/main/kotlin/com/henry/dalapp/host/HostWire.kt#L15)。手机 [Room 16 → 17](../../core/data/src/main/kotlin/com/henry/dalapp/storage/DalappDatabase.kt#L25-L34)保存中断位置、待核对标记和候选对应的主线尾标识；VPS 按问题、历史修订、尾标识和编辑正文摘要或候选编号核对同次请求，不接受缺少尾标识的编辑。
  - **静态复核**：检查候选成功替换、停止与失败保留原答、摘要回退、回执配对、冷启动、备份和分页追赶。关闭提示不清除进度，断线重读不把半截回复当作完整答复朗读。已补[执行循环](../../core/runtime/src/test/kotlin/com/henry/dalapp/agent/ModelRetryTest.kt#L149-L208)、[手机存储](../../core/data/src/test/kotlin/com/henry/dalapp/storage/ReplyVersionRepositoryTest.kt)、[VPS 历史](../../server/src/test/kotlin/com/henry/dalapp/server/ServerChatHistoryTest.kt)、[分页](../../feature/chat/src/test/kotlin/com/henry/dalapp/feature/chat/HostedChatPagesTest.kt)与[操作栏](../../feature/chat/src/test/kotlin/com/henry/dalapp/feature/chat/MessageActionsTest.kt)回归用例，未运行。当前工作区 168 份变更 Kotlin 源码和脚本通过 PSI 语法解析，8 份 XML 可解析，182 份变更文本通过严格 UTF-8 检查。
  - **待授权验证**：模拟查天气成功、总结连续 503 后关闭提示，从操作栏继续，核实仅查询和审批一次；再验带附件原地编辑成功与中断、停止后重进、结果不明时先核对、长聊天断线追页及窄屏操作栏。未类型检查、构建、运行测试、上机、联网验证、部署、提交或推送。

- **未发布：修复 [v0.0.29](https://github.com/Hhhhenrry-HA/Dalapp/releases/tag/v0.0.29) 私聊右上角权限与更多按钮不可见。** `70c30f5` 新增状态灯长按提示时，把标题权重传给了提示框内层，标题会占满返回键后的宽度。[共用私聊标题](../../feature/chat/src/main/kotlin/com/henry/dalapp/feature/chat/ChatHeading.kt#L48-L64)改由顶栏直接子容器承接权重，只占按钮之外的剩余空间；沿用[决策 #172](DECISIONS.md#172-单行聊天顶栏与独立权限按钮2026-12-24)，不改权限和菜单逻辑。
  - 已核对两个版本的差异、Material 3 依赖实现和两端入口，4 份相关 Kotlin 通过 PSI 语法检查。未构建、运行测试、上机或推送。待验：手机和 VPS 私聊均在窄屏、大字体和长姓名下检查盾牌／闪电、更多可见且能分别点开，确认标题点按和长按不抢右侧操作。

- **未发布：手机与 VPS 助手一致性改造已接入，尚未跑通端到端验收。** 基线 `6959557`。按[决策 #190](DECISIONS.md#190-跨宿主运行规则的归属2026-12-25)收敛准入、执行与收尾、交付与恢复、原消息展示，助手身份、授权、私聊和工作区仍独立。A1–A4、B1–B3、C1–C5 的入口、反例和宿主差异见[逐项核对](ASSISTANT_PARITY.md#逐项核对)。手机和 VPS 须配套升级到[当前协议](../../core/host/src/main/kotlin/com/henry/dalapp/host/HostWire.kt#L15)。
  - **自查修正**：委托已有获准的新图时，完整的空正文可以结束，不再为补文字重试；工具调用前的进度不当作答案。普通私聊、私有预览和待核对图不适用。补了[两种工作区下的执行用例](../../core/environment/src/test/kotlin/com/henry/dalapp/env/AssistantToolsTest.kt#L69-L118)及[跨宿主语义样本](ASSISTANT_PARITY.md#回归入口与验收缺口)，未运行。
  - **静态检查**：已复核两端装配、审批及撤权、收尾、回执与取件、展示和异常路径。工作区 126 份变更 Kotlin 源码和脚本通过 PSI 语法解析，136 份变更文本可严格按 UTF-8 解码，4 份变更 XML 可解析，`git diff --check HEAD` 通过，相关开发文档本地链接已核对。**未做类型检查、本机构建、运行测试、上机、调用真实生成服务、部署、提交、推送或发布。** 以下历史记录不代表本轮验证结果。
  - **下次验证**：获专项授权后运行回归，用模拟服务核对实际模型请求、审批和调用次数，再在原消息验证看图、重进、断线取回、同名替换和拒绝授权。[跨设备协作](BLUEPRINT.md#跨设备协作)的绘图和看图两项仍未勾选；不能据现有代码反推当时那条反馈的具体原因。

- **未发布：绘图 P0、P1 四项已实现，未增加 Gemini Bearer 鉴权。** 见[决策 #191](DECISIONS.md#191-绘图原件与服务反馈2026-12-25)。手机和 VPS 共用原图交付、安全错误分类和按渠道生成的工具定义。同步调整了试画和原消息提示、Gemini 地址提示，以及模型看到的绘图、读图与委托说明。未更改授权范围。
  - **自查**：核对五个渠道的提交、终图与异常路径，及手机存储、VPS 暂存与回执匹配、委托重连取图。补充[混合成图和单次提交](../../core/runtime/src/test/kotlin/com/henry/dalapp/agent/GeneratedImageDeliveryTest.kt)、[安全错误](../../core/runtime/src/test/kotlin/com/henry/dalapp/agent/ImageServiceErrorsTest.kt)、[地址](../../core/runtime/src/test/kotlin/com/henry/dalapp/agent/ImageRoutesTest.kt)、[渠道参数](../../core/runtime/src/test/kotlin/com/henry/dalapp/agent/ImageToolParametersTest.kt)及两端恢复用例，尚未运行。
  - **静态检查**：排除临时目录，当前工作区 145 份变更 Kotlin 源码和脚本通过 PSI 语法解析，155 份变更文本通过严格 UTF-8 检查，4 份 XML 可解析。已核对本节、绘图决策和移动交互文档的本地链接与锚点，`git diff --check HEAD` 通过。
  - **待验**：获授权后用模拟服务核对混合格式批次、透明图与动图、取图失败不重发和异常脱敏，再检查试画、聊天和断线后的委托卡。未类型检查、构建、运行测试、上机、请求真实服务、部署、提交或推送。

## 此前交接

- **v0.0.29 首轮云端修正**：`70c30f5` 的[正式流程](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/51613827334)通过 WebView 检查；Gradle 继续执行后，仅报告新增 SSH 网关测试缺少 `java.io.OutputStream` 导入，卡在测试源码编译。已补齐导入，不改生产逻辑、断言或工作流，重新推送并走正式全量测试。未本机构建或运行测试。

- **v0.0.29 正式发布准备**：主人已授权发布当前全部完成改动，[本版说明](../releases/v0.0.29.md)。已核对本地与远端 `main` 同为 `3281c5a`，最新标签 `v0.0.28` 的正式流程已成功。下列本版未发布项随此次提交交付；临时目录、备份、截图和日志不提交。由正式流程执行 WebView 检查、全量测试和签名构建，按[发布约定](../../AGENTS.md#发布)跟到测试通过且签名构建开始后交接。不本机构建或运行测试，不调用真实媒体服务，不连接或部署 VPS；设备与跨端待验项保留。下列静态检查均为发布前记录，云端结果以本次运行记录为准。本次发布静态检查：113 份变更文件可严格按 UTF-8 解码，7 份改动 XML 可解析，`git diff --check HEAD` 通过。

- **待核实：VPS 发来的图片只显示文件名，点开后能看图。** [工作区交付](../../feature/chat/src/main/kotlin/com/henry/dalapp/feature/chat/WorkspaceFileDeliveries.kt#L94-L142)在聊天里只画文件名，带「成品 ·」的是明确交付的文件，[点开取得原件后才判断是否可预览](../../core/designsystem/src/main/kotlin/com/henry/dalapp/ui/components/FileDeliveryDialog.kt#L92-L115)。[群成品](../../core/runtime/src/main/kotlin/com/henry/dalapp/agent/GroupTurn.kt#L231-L246)按普通文件快照处理。另一种情况是[图片附件缩略图解码失败](../../core/designsystem/src/main/kotlin/com/henry/dalapp/ui/components/AttachmentViews.kt#L161-L177)，文件名旁显示破图图标。待按当条消息的标识或回执区分；能打开图片不能证明调用了绘图工具。仅静态排查，未改交付、下载或授权行为。

- **待定位：VPS 好友已允许发图却看不到绘图工具（静态排查）**。先区分直接对话与受托执行。[VPS 受托时不注册绘图和语音](../../server/src/main/kotlin/com/henry/dalapp/server/ServerServices.kt#L66-L86)，而[手机受托时仍可注册绘图](../../feature/chat/src/main/kotlin/com/henry/dalapp/feature/chat/LocalChat.kt#L1006-L1023)并[取回生成图片](../../feature/chat/src/main/kotlin/com/henry/dalapp/feature/chat/ChatRun.kt#L22-L25)。直接对话需分别核对当前模型支持调用工具、[目标设备的生成图片共享](DECISIONS.md#125-语音消息和设备服务共享2026-12-21)及[好友图片权限](../../core/runtime/src/main/kotlin/com/henry/dalapp/agent/ChatExpression.kt#L63-L76)。切换到未配置的绘图渠道并完成同步可能移除共享，补齐配置不自动重授，见[服务同步用例](../../core/data/src/test/kotlin/com/henry/dalapp/storage/HostServiceSyncTest.kt#L48-L63)。
  - 尚未确认当次会话类型及实际模型请求中的工具清单。下一步用模拟模型检查同步、撤销前后私聊、群聊、定时和委托的实际请求，区分未注册、未调用和生成后未交付。本次仅记录排查结果，未改运行代码、连接设备、构建、运行测试或请求绘图服务。

- **未发布：手机和 VPS 共用全局压缩设置**。从「我」或任一私聊进入[同一设置页](MOBILE_UX.md#私聊用量与清空)。按[决策 #188](DECISIONS.md#188-所有助手共用压缩设置2026-12-24)替代原来只在本机修改的做法。[协议与同步](ARCHITECTURE.md#全局压缩策略)需要手机、VPS 配套升级，不需要逐个助手设置。
  - 已补配置变更与回执、已有和新建助手共用、独立模型、关闭自动后手动压缩、群记录隔离、重复模型编号、授权撤销与重授、过期确认、加密存储与重启回归用例。手动压缩在手机发送前和服务器接手前分别复核授权，包括跟随聊天模型时的服务版本。
  - 静态检查：当前改动的 94 份 Kotlin 文件通过 PSI 语法解析；聊天模块 25 份资源 XML 可解析，22 份有改动的聊天源码中 484 处本模块字符串引用无缺项。`git diff --check HEAD` 通过。**未类型检查、构建、运行测试、上机、部署、提交或推送。** 待验证：三处入口的返回、窄屏和大字体；多台设备断线改设置、恢复同步、升级与定时运行；授权变化前后核对模型请求、草稿、群和私聊记录。

- **未发布：待提交改动复审，12 项已修正。** 手机和 VPS 统一处理后到的工具帧、重答候选、图片与语音核对，群中断恢复与按 ID 下载遵守相同的交付条件。见[决策 #186](DECISIONS.md#186-任务核对与重答隔离2026-12-24)。手机修正国内解析和建联预算、IPv6 SSH、浏览器解析取消与局域网权限、节点编辑和订阅地址校验，见[决策 #187](DECISIONS.md#187-分流建联与节点编辑校验2026-12-24)。
  - 已补回归用例。当前变动的 78 份 Kotlin 通过 PSI 语法解析，5 份资源 XML 可解析，UTF-8 和差异格式检查通过。**未类型检查、构建、运行测试、上机、部署、提交或推送。** 待授权验证：流式回复中途停止、重答失败保留原答、生成后验收或交还及断线重连、群附件恢复和下载；国内与代理冷启动、双栈 SSH、并发页面关闭、节点编辑重启与订阅改址失败。

- **未发布：手机和 VPS 私聊顶栏状态灯**。交互见[私聊状态灯](MOBILE_UX.md#私聊状态灯)，范围见[决策 #185](DECISIONS.md#185-私聊顶栏用状态灯代替常驻文字2026-12-24)。3 份 Kotlin 通过 PSI 语法解析，1 份资源 XML 可解析，差异格式检查通过。静态色板下，灯在最低亮度时与背景的对比度均达到 3:1。**未类型检查、构建、运行测试、上机或推送。** 待验证：长名字和大字体下切换状态、长按与点按、读屏、关闭系统动画、群聊人数和任务日志。

- **未发布：手机国内直连**。已接入[网络设置](MOBILE_UX.md#功能入口与返回)、加密偏好、内置域名和双栈地址规则、网关与浏览器分路解析。边界见[决策 #184](DECISIONS.md#184-手机国内直连2026-12-24)，接线见[手机网络](ARCHITECTURE.md#手机网络)。已补默认关闭与恢复、规则校验、DNS 失败与地址核验、浏览器握手隔离、HTTP 请求边界等回归用例。18 份 Kotlin 通过 PSI 语法解析，2 份资源 XML、两份规则摘要与格式、差异格式已检查。**未类型检查、构建、运行测试、上机或推送。** 待验证：国内服务冷启动不触发节点握手、境外服务和测试仍走所选节点、节点故障不回退直连、匿名与原生浏览器、SSH、切换和重启。

- **Gemini 绘图静态排查（2026-12-24）**：原生鉴权，根地址补 `/v1beta`，显式 `/v1` 保留。设置页试画不指定格式；助手指定 PNG 而服务返回 JPEG 时会在保存前报格式不符。工具描述未区分 Gemini 不支持 WebP，试画 HTTP 401 未细分原因。未改运行代码，未运行测试或请求服务，未确认设备实际配置及鉴权结果。

- **未发布：私聊折叠工具条跳动修正**。手机和 VPS 私聊共用[工具记录展示规则](MOBILE_UX.md#工具执行与命令输出)，原因与边界见[决策 #183](DECISIONS.md#183-连续工具调用保持同一阅读位置2026-12-24)。已补第 2 至 10 轮从空草稿、思考到调用、回执的行数与轮数，以及正文、媒体、独立提示和未读判定的回归用例。8 份 Kotlin 通过 PSI 语法解析，差异格式检查通过。**未类型检查、构建、运行测试、上机或推送。** 待验证：贴底与上翻阅读时分别连续调用工具，窄屏大字号下跨十轮、展开查看思考与回执、审批和重试后继续回复。

- **未发布：手机代理配置可编辑**。补齐[来源和节点编辑入口](MOBILE_UX.md#功能入口与返回)，保存与选择规则见[决策 #181](DECISIONS.md#181-手机代理配置可编辑2026-12-24)。未增加存储字段。新增改名保留握手、修改当前节点、同来源重复与无效替换、订阅更新及副本隔离的回归用例。含下项网络改动共 16 份 Kotlin 通过 PSI 语法解析，2 份 XML 和差异格式检查通过。**未类型检查、构建、运行测试、上机或推送。** 待验证：编辑旧节点后重启、改名不断连、订阅改址失败时保留原配置、长表单和键盘遮挡、敏感字段显隐。

- **未发布：手机 REALITY 首次连接自适配、网络页底部单行署名**。见[决策 #180](DECISIONS.md#180-reality-首次连接自适配2026-12-24)、[手机网络](ARCHITECTURE.md#手机网络)和[网络入口](MOBILE_UX.md#功能入口与返回)。已补导入、同节点记忆、严格 204、并发与取消、首次超时预算的回归用例。12 份 Kotlin 通过 PSI 语法解析，2 份资源 XML 可解析，差异格式检查通过。**未类型检查、构建、运行测试、连接真实节点、上机或推送。** 下次授权后重点核对新旧节点冷启动（含浏览器和订阅先发起）、手动重学时长连接存续、切换中取消、重启复用以及窄屏大字号页脚。

- **产品定位**：[手机应用代操作](BLUEPRINT.md#手机应用代操作)保留为长期方向，按[决策 #178](DECISIONS.md#178-暂缓手机应用代操作2026-12-24)暂缓，不纳入现阶段跨设备能力验收。本项仅更新文档，未改动运行代码。

- **未发布：本轮计划先说明目标**。本机和 VPS 共用计划、交付核对及历史明细；手机与 VPS 需要配套更新，无数据库迁移。见[决策 #177](DECISIONS.md#177-本轮计划先说明目标2026-12-24)、[执行与协议](ARCHITECTURE.md#本轮计划与交付)、[私聊交互](MOBILE_UX.md#私聊任务目标)。

- **静态复审修正已落地**：工具说明与校验反馈明确首次选择标准的后果；核对覆盖成品、混合正文、群聊和同批写入；命令未确认优先于计划未完成。区分[等待委托与交还用户](DECISIONS.md#179-区分等待委托与交还用户2026-12-24)，处理定时任务跨窗、受托结果、旧页脚遮挡和 VPS 重答失败提示。补充运行时、压缩、委托、定时窗口和聊天投影回归用例。25 份 Kotlin 源码通过 PSI 语法解析，2 份资源 XML 和差异格式静态检查通过。**未类型检查、构建、运行测试、上机、部署或推送。** 下次授权验证时优先核对窄屏长目标、审批与停止、委托取消与交还、核对耗尽时命令收尾、VPS 重连与重答切换。

## v0.0.28 发布交接

- **v0.0.28 正式发布**：手机独立代理和私聊面板改版见[本版说明](../releases/v0.0.28.md)。`3281c5a` 的[第二轮正式流程](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/51518552789)通过 WebView 检查和 Gradle 全量测试，交接时签名构建已开始，未核实上架结果。下列为本版发布前记录，不含后续目标改动。
  - 首轮 `4757c68` 的[正式流程](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/51515057602)通过 WebView 检查。两条代理 DNS 单测因 Android 版 OkHttp 未初始化、不能加载公网后缀表而失败；已按现有浏览器测试方式用 Robolectric 加载真实资源，不改生产逻辑或放宽断言，重新走正式流程。

- **手机独立代理复审修复已落地，待运行验证**。已处理出口切换竞态、旧联网页面和 SSH 会话退出、浏览器代理 DNS 与匿名地址校验、本机调用端校验、内核认证与进程回收、混合订阅跳过提示和仅改名保留选择。详见[手机网络](ARCHITECTURE.md#手机网络)。上机重点确认 Android 各版本 WebView 的连接是否能在应用进程内核验；无法核验时拒绝连接，不放宽为仅凭回环放行。

- **未发布：手机独立代理**。已接入[网络入口](MOBILE_UX.md#功能入口与返回)、[固定节点与按需内核](ARCHITECTURE.md#手机网络)、导入/手动刷新、手动测试、手机 HTTP、浏览器与 DSH WebView、SSH 新会话和安装包下载。约定见[决策 #176](DECISIONS.md#176-手机独立代理与固定节点2026-12-24)。已补解析、来源替换、路由切换、禁止自动回退及代理 DNS 用例。工作树 40 份 Kotlin/Gradle 脚本通过 PSI 语法解析，5 份 XML 可解析，差异格式检查通过。**未类型检查、构建、运行测试、上机、连接真实节点、测耗电或发布。** 下次授权验证重点：四 ABI CLI 下载摘要、安装包解压和执行权限；关 Clash 对照真实订阅、单节点和 HTTPS 204；核对 WebView/SSH 长连接切换、断开和重启、更新下载取消、空闲释放。回环端口非 UID 隔离，旧连接不承诺无缝迁移；不支持全部 Clash 扩展字段或所有传输变种。发版应附打包版本对应的内核源码位置。

- **未发布：私聊模型与上下文面板重做**。按[决策 #175](DECISIONS.md#175-私聊面板模型思考与上下文2026-12-24)与[移动交互](MOBILE_UX.md#私聊用量与清空)：模型与思考置顶，上下文三行读数带自动压缩刻度，压缩设置收进二级页，顶栏菜单合并为一行；VPS 私聊共用面板，群成员复用读数。7 份 Kotlin 通过 PSI 语法解析，2 份资源 XML 可解析，模块内字符串引用无新增缺项，`git diff --check` 通过。**未类型检查、构建、跑测试、截图或上机。** 待验证窄屏与大字号下的百分比基线对齐、思考滑杆拖动后上限变化、二级页系统返回、VPS 不可管理时的禁用态。遗留未用字符串 `composer_model_and_reasoning` 早于本次，未处理。

- **v0.0.27 已发布**：[发布页](https://github.com/Hhhhenrry-HA/Dalapp/releases/tag/v0.0.27)，提交 `70aef48`，[正式流程](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/51484252675)测试、签名、上传与发布均成功。第二轮 `69201fa` 测试通过但 `:app:mergeDexRelease` 因好友设定页 Compose `key` 内提前返回生成非法字节码失败，改为互斥分支后修复。以下 v0.0.27 记录保留作排查依据。

- **v0.0.27 发布构建修复中**：`69201fa` 的[第二轮正式流程](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/51481000324)确已通过 WebView 检查和 Gradle 全量测试，但随后 `:app:mergeDexRelease` 失败，**尚未发布 APK，线上仍是 v0.0.26**。D8 报好友设定页含 `NON_LOCAL_RETURN` 非法字节码；将 Compose `key` 内的提前返回改为互斥页面分支，保留身份、草稿和重命名显示范围，不修改工具链或跳过检查。主人追问未收到版本后，本次继续跟到 APK 实际发布完成，不再止于构建开始。不本机构建、不调用真实媒体服务、不部署 VPS。

- **v0.0.27 正式发布准备**：主人已授权发布当前全部已完成改动，包含下列好友表达、Fish 音色库和单行顶栏；[本版说明](../releases/v0.0.27.md)。已同步远端 `main` 与本地基线 `97ec2ea`，最新标签 `v0.0.26` 的正式流程已成功。本次排除临时目录，由正式工作流执行 WebView 检查、全量测试与签名构建；跟到测试通过、签名构建开始后交接。不本机构建、不调用真实媒体服务、不部署 VPS。下列静态验证记录是发布前结果，实际云端结果以本次运行记录为准。

- **v0.0.27 首轮云端修正**：`544aa33` 的[正式流程](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/51479363948)通过 WebView 检查，Gradle 阶段发现参考图选择行的 Compose 参数名错误、普通群点名无额外消息时的空列表回退，以及两项资料测试的预期不符。定点修复并保留群点名回归；参考图测试核对像素转正和原元数据清除，不强制生成特定 EXIF 标签；备份比较明确排除不应导出的媒体权限。修正后重新执行正式全量流程，不跳过测试、不本机构建。

- **未发布：[好友的声音、外貌与聊天表达](FRIEND_EXPRESSION.md)**。四批源码和回归用例已落地，见[决策 #174](DECISIONS.md#174-好友资料与一次有序答复2026-12-24)、[操作入口](MOBILE_UX.md#功能入口与返回)和[存储边界](ARCHITECTURE.md#存储与便携备份)。手机与 VPS 需配套升级（HostWire 21；VPS SQLite 9 → 10）。
  - 已按旅程静态复核好友资料与试听试画、私聊和群聊的有序回复、历史搜索和朗读、群合照审批、中断成品与重答、备份恢复。修正了无默认音色的 Fish 连接、等待后台操作时的过早交付、纯媒体操作入口、审批名单复核与停止后重复恢复等问题。
  - 当前工作树 136 份 Kotlin 通过 PSI 语法解析，13 份改动 XML 可解析，5 个模块 748 项字符串引用无缺项，未发现同模块重名字符串，`git diff --check HEAD` 通过。**未做类型检查、构建、运行测试、上机、调用付费服务、连接或部署 VPS、提交或推送。**
  - 下一步按[四批验收表](FRIEND_EXPRESSION.md#执行与验收顺序)先跑模拟服务和迁移用例，再在获得授权后实测窄屏与大字号、同名好友混合群、撤权与断线、付费请求次数、生成质量及旧录音回放。

- **未发布：Fish 音色库**。见[操作入口](MOBILE_UX.md#功能入口与返回)、[决策 #173](DECISIONS.md#173-fish-音色收藏与服务设置分开2026-12-24)。已对照小白X移植 24 个推荐音色与组合查询，补充请求参数、分页重试、取消和收藏持久化用例。14 份 Kotlin 通过 PSI 语法解析，设置资源 XML 解析和差异格式检查通过；未构建、运行测试、上机、调用真实服务或推送。待实机核对跨页连续试听、改名及退出时放弃连接草稿仍保留收藏。

- **未发布：单行聊天顶栏**。见[决策 #172](DECISIONS.md#172-单行聊天顶栏与独立权限按钮2026-12-24)。7 份 Kotlin 通过 PSI 语法解析，4 份改动 XML 已解析，两个模块 221 项字符串引用无缺项，差异格式检查通过。未构建、跑测试、上机或推送；待验证长名字与大字号、VPS 离线和工作中提示、两种权限切换及工作文件入口。

## v0.0.26 发布前记录

- **v0.0.26 正式发布准备**：主人已授权发布当前全部完成改动；本版说明见[更新内容](../releases/v0.0.26.md)。已核对远端 `main` 为 `95f9ddd`、最新标签 `v0.0.25`，由正式工作流自动计算下一版本；临时截图、模拟器备份和日志不提交。推送后按[发布约定](../../AGENTS.md#发布)跟至 WebView 检查及 Gradle 测试通过、签名构建开始；不部署 VPS。下列未发布项随本次提交交付，未覆盖的设备验收范围保持不变。

- **未发布：产品一致性三批改造（本机验证通过）**。
  - 第一批「状态与称呼」：[决策 #170](DECISIONS.md#170-好友状态与称呼统一2026-12-23)。状态词集中在 `core/designsystem` 的 `status_words.xml`，空闲常显「空闲」；用户可见称呼统一为好友，群内为成员。
  - 第三批「暖色主题」：[决策 #169](DECISIONS.md#169-暖色主题与默认关闭壁纸取色2026-12-23)。四套色板写满全部槽位，壁纸取色默认关闭，升级时一次性切换到新配色。
  - 已本机执行 `:app:assembleDebug testDebugUnitTest :server:test` 并全部通过。模拟器 `dalapp_test` 已截图核对浅色与暗色的首页、聊天页和通讯录。模拟器原有 0.0.9 测试数据无法被当前版本打开，已备份到 `.tmp/emu-backup/dalapp-0.0.9-data.tar` 后清空。
  - 第二批「入口与全屏文档页」：[决策 #171](DECISIONS.md#171-全屏文档页与聊天菜单精简2026-12-23)。模拟器核对添加好友、好友设定与私有记忆分离、完全权限说明与关闭、群设置与点名权限联动、私有记忆预览保存再打开、公告返回确认保存与覆盖安装后重读。截图在 `.tmp/shots/`，仅供本地核对，勿提交临时目录。
  - 最终离线构建和测试通过，`git diff --check` 通过。未连接 VPS、未做平板横屏或写入失败注入；委托结果、群摘要和交付文本全屏阅读只做编译与代码检查。本次随 v0.0.26 提交发布。

- **未发布：输入栏和断线恢复**。见[决策 #167](DECISIONS.md#167-手机恢复观察不重放服务器任务2026-12-23)、[决策 #168](DECISIONS.md#168-优先给输入文字留宽度2026-12-23)。按 360 dp 宽计算，常态带用量环的输入框宽约 224 dp。补充布局、读通道重开、原群任务取回资格及取消订阅后服务端完成原任务的回归源码。静态追踪确认服务端任务不从属于手机订阅；无法仅凭代码判定反馈那次实际中断的原因，需对照原运行回执与服务重启时间。未构建、执行测试、连接实机或 VPS、提交或推送。

- **v0.0.25 后续修正，未发布**：按[决策 #166](DECISIONS.md#166-设备连接不等于好友在线状态2026-12-23)去除消息、通讯录和搜索选人列表的设备连接标签。保留设备名、聊天内实际请求错误和重试；没有改动远端操作的身份核对。4 份 Kotlin 通过 PSI 语法解析，17 份应用 values XML 解析成功，95 处字符串引用无缺项。未构建、运行测试、上机或部署。
- **发布基线更正**：[v0.0.25](https://github.com/Hhhhenrry-HA/Dalapp/releases/tag/v0.0.25) 对应 `95f9ddd`，[正式流程](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/51299842037)已成功；v0.0.24 对应 `8fd8ac8`。上次提交标题和仓库内版本说明误用了 24，线上 25 说明已补正。下次发布先核对远端标签，不依赖本地标签。

## 上版发布前记录（版本以远端标签为准）
- **静态检查**：115 份改动 Kotlin 文件通过 PSI 语法解析；69 份主源码 XML 已解析，1,123 处字符串引用均在对应模块找到；25 个新增文件无空白或冲突标记问题。`git diff --check HEAD` 通过。
- **本机验证已按先前授权完成**：Android Debug APK 构建成功；7 个模块共 813 项，792 通过、0 失败、21 跳过（应用工作区集成 2；服务器 Linux 隔离相关用例 19）；WebView 通知测试 6/6 通过。未作实机/VPS 联验；此次发布工作流将在 Linux 重新执行全量测试并签名构建。实机验收仍待以后单独安排。
- **发布流程**：远端 `main` 为 `8fd8ac82290e20eae4eaa2632b760b8146968b09`，最新标签 `v0.0.23`；按[发布约定](../../AGENTS.md#发布)提交本次全部完成改动到 `main`，推送后跟踪正式流程至测试通过且签名构建开始。不部署 VPS，不另开本地构建或模拟器。

## 发布授权沿革

- 早先针对 v0.0.24 的发布准备，因后续通讯改造尚未收尾而留在工作区；以当前交接列出的完整差异、版本说明和发布授权为准。

- **首轮云端结果与修正**：`69fe387` 的[正式流程](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/51227728745)已通过 WebView 检查，Gradle 阶段发现设备 MCP 单选行的位置参数未匹配 Compose API，以及一条旧测试把委托与私聊提示词全文相等当成契约。已改为命名参数，并用实际工具表断言委托不能修改主人设置、普通私聊可以提议修改；原始委托归属和回执校验保留。修正后重新提交并由正式流程全量验证，不跳过测试、不本机构建。

- **助手身份、工具和群协作已改，未提交、未上机验收。** [私聊与群聊的装配和审批](ARCHITECTURE.md#两端助手聊天2026-12-21)覆盖手机和 VPS；[设置与技能确认](MOBILE_UX.md#助手设置与技能确认)、[群内接力](MOBILE_UX.md#群详情和成员上下文)及[文件交付](ARCHITECTURE.md#项目群聊2026-12-21)见对应说明。决策见 [#162](DECISIONS.md#162-同一助手按发言来源授权2026-12-23)、[#163](DECISIONS.md#163-群内查阅和交付分开2026-12-23)。协议有变化，手机与 VPS 需配套更新，未连接或改动实际服务器。不能据「第 4 版」判断远端协议或存储版本。
- **交付前复审**：补齐旧技能标识在离线授权、并发编辑和备份恢复时的检查与撤权入口；改为提交后统一发布技能目录。远端审批保留新建／修改及技能名称，安装向导不接收后台或已切换窗口的新请求。已补[恢复冲突回归用例](../../core/data/src/test/kotlin/com/henry/dalapp/storage/BackupRestoreTest.kt#L95-L121)，未运行。
- **静态检查**：本次工作区的 156 份变更 Kotlin／KTS 文件通过 PSI 语法解析，65 份主源码 XML 解析成功，2,241 处未限定包名的 `R.string` 引用均在对应模块找到。`git diff --check HEAD` 通过，50 个未跟踪文件未发现空白或冲突标记问题。未做类型检查、构建、运行测试、设备联调、部署、提交或推送。
- **获准后优先验证**：四入口分别确认和拒绝改名、我的资料及技能；同一旧值并发修改、手机保存后断线、撤权及重连同步。删除已授权技能后离线恢复、从无助手的设备撤权再恢复、恢复时退出页面。多成员同轮点名、成员再点名、跨窗口查阅后压缩重开、私聊委托回执、定时任务归属、群内浏览器和安装向导切换与停止。核对同名历史附件重新授权、超限保留草稿、交付后改原件、跨端接力和中断恢复。不能用语法检查代替这些验收。

- **群聊发送置底复审改动已落地，未提交、未验收。** [群聊列表](../../feature/chat/src/main/kotlin/com/henry/dalapp/feature/chat/GroupChatScreen.kt#L194-L217)已接入[按消息定位](DECISIONS.md#161-群聊按消息定位2026-12-23)，[回归源码](../../feature/chat/src/test/kotlin/com/henry/dalapp/feature/chat/GroupChatPresentationTest.kt)覆盖连续／合批事件、重测偏移、列表边界及手势打断。本轮 5 个 Kotlin 文件通过 PSI 语法检查，未构建、运行测试或上机。待验：上翻后连续发图，键盘与审批卡同时变高，多助手即时播报，搜索与未读跳转被拖动打断，末条长消息仅露一行时点「最新」。
- **附件和语音改动未提交、未验收。** 本轮修正[文件打开](../../core/designsystem/src/main/kotlin/com/henry/dalapp/ui/components/FileDeliveryDialog.kt#L392-L424)和[媒体缓存](../../core/data/src/main/kotlin/com/henry/dalapp/storage/HostedMediaCache.kt#L123-L163)两处返回值写法，尚未做类型检查。此前已改动：外部打开文件在 Manifest `<queries>` 与启动路由中排除 Dalapp 自身，无外部查看器时直接回退内置预览与另存／分享面板；工作区打开请求随目录、搜索、标签页、编辑器及详情面板同步失效；托管媒体缓存将网络下载移出全局锁并按文件去重、保留按助手驱逐等待语义，后台语音预取礼让用户主动加载；大音频首播前无时长时以紧凑文件大小兜底展示；语音进度拖动收进胶囊波形内并移除底部滑条，播放前后高度不变；托管图片加载失败保留长按消息操作，且全屏预览与另存／分享保留原始加载器以支持缓存淘汰后重拉；全屏图片慢速双指缩放连续累积、仅抬手后吸附归位。边界与交互见[决策 #160](DECISIONS.md#160-附件操作与临时副本2026-12-22)与[MOBILE_UX.md](MOBILE_UX.md#工作文件与-mcp)。已补回归单测源码并做静态检查，未构建、运行测试或真机验证。
- **[工作助手专项](BLUEPRINT.md#工作助手专项)首轮代码已落地，未提交、未验收。** [工作文件与执行环境](ARCHITECTURE.md#工作文件与执行环境)已接入两端工具、办公技能、手机隔离脚本、VPS 依赖准备、远程及 SSH stdio MCP、附件副本、文档修改（含显式文本对齐／边距／换行读取、模型与预览共用的溢出标注）、指定成品交付，以及[附件与语音交互调整](MOBILE_UX.md#工作文件与-mcp)。版本与权限边界见[决策 #159](DECISIONS.md#159-工作副本与成品按版本分开2026-12-22)。
- **下一步先验真文件**：获准后编译并运行新增回归；新装 Android 不配 VPS、DSH、MCP，按蓝图用真实含图表 PPTX 改第 3 页，外部演示软件核对标题、图表数据和可编辑性、其他页、遮挡和溢出，再从成品续改蓝色并核对两个版本。还需实测大文件内存、WebView 沙箱、VPS 环境安装和复用、下载中同名替换、MCP 安装／撤权／停用／卸载。未通过前不勾验收项。
- **未覆盖**：手机没有 Python 或 Node.js，隔离 JavaScript 只处理文本和计算；VPS 检查宿主程序而非自动安装系统软件。PPTX 只做结构检查和布局示意，未实现真实 Office 渲染、Excel 重算与原生建图、PDF 导出。设备 MCP 限已核验的 Linux SSH 账号和兼容的公开 npm 服务，不支持任意启动命令、常驻 stdio 或旧式双端点 SSE。
- 本轮仅做静态检查：81 份 Kotlin/KTS 的 PSI 语法检查、三份资源 XML 解析和本地／跨模块字符串引用核对、`git diff --check` 通过（前序 Shell 与内嵌 Python 语法已过且未再改动）。已补回归源码，未做类型检查、构建、运行测试、设备或网络服务联验、部署、提交和推送。

## 历史交接（以下状态和授权仅对应各自记录）

- **v0.0.23 正式发布准备**：主人已授权将当前完成的浏览器、设备发现与群交付修正及发布流程调整一起提交到 `main`，本版说明见[更新内容](../releases/v0.0.23.md)。已同步远端，基线 `daf8a63`、最新标签 `v0.0.22`；由正式工作流执行 WebView 检查、全量单测和签名构建。当前尚未取得本次云端结果，按[发布约定](../../AGENTS.md#发布)跟至测试通过且签名构建开始；不本机构建或测试，不部署 VPS。以下未提交状态由本次发布提交一并承接，真机待验项保留。

- 手机浏览器已改，未提交：[系统网络与页面调度](DECISIONS.md#157-系统网络与页面调度2026-12-22)。已补网络策略、并行与审批、清理失败和取消的回归源码。仅做 Kotlin PSI 语法与差异格式检查，未构建、运行测试或推送。待真机对照系统 HTTP 代理、VPN Fake-IP 与直连访问同一站点；同时打开两页并截图、同页连续读取后关闭，核对附件和错误分类。没有原设备异常栈，尚不能确认旧版关闭失败的唯一原因。
- 通信静态复审 ①–⑤ 已修，见[按确认结果恢复通信](DECISIONS.md#156-按确认结果恢复通信2026-12-22)。补了等待中忙闲变化、撤权补偿、手动确认解除后台失败、同机跨群断线的测试源码。19 个 Kotlin/KTS 文件 PSI 语法检查及 `git diff --check` 通过；未构建、运行测试或部署。联验重点：配置拒绝时名单仍更新、手动刷新成员后错误及时消失、同机断线不逐成员重连。第⑥项服务器名单摘要缓存暂不做。

- 未提交：[设备变化发现与群交付](DECISIONS.md#155-按设备发现变化与交付群历史2026-12-22) 已调整；补名单删除与记忆版本、独立连接、群合并调度、成员独立授权与断点快进回归源码。本轮仅静态检查，未编译、运行测试、推送或部署。真机联验：冷启动直接点名、Wi-Fi/移动网络切换后不进私聊直接发群、闲置前台与单设备忙碌时的真实连接数、远端定时任务审批与记忆变动、撤权与同机多成员断线恢复。手机更新即可移除离线拦截；条件名单和断点快进需要更新 VPS。

- [发布流程精简](DECISIONS.md#154-推送即正式发布测试通过后交接2026-12-22)：已更新[开发须知](../../AGENTS.md#发布)与[按需验证工作流](../../.github/workflows/verify.yml)，[正式流程](../../.github/workflows/release.yml)拆分测试与签名构建。下方为历史记录。本次未推送或发版；首次云端运行需确认测试通过后进入正式构建。
- **v0.0.22 已发布**：[正式下载](https://github.com/Hhhhenrry-HA/Dalapp/releases/tag/v0.0.22)。主人确认的全部改动已在 `release/v0.0.22` 通过 [Verify Dalapp](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/51022559801) 全量测试、未签名 Release 与 Debug 构建，再快进合入 `main`，同一提交 `df43e7136a9f00e0a3ad5e2b454d17198186088d` 已通过[正式签名发布](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/51024273050)。正式 APK 已上传并确认为 Latest，标签指向上述已验证提交；版本说明与升级须知见[本版更新](../releases/v0.0.22.md)。本机未构建、运行测试、连接或部署 VPS，未做真机与真实 VPS 验收。此条替代下列历史条目中的未提交、未推送及云端待验证状态，真机与 VPS 待验项目仍保留。
- 首次云端验证 `e38f597`（[运行记录](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/51017909713)）发现群详情状态接收者被局部变量遮蔽、WebView 帧等待的泛型推断错误，以及服务器订阅测试错误地将停止时的首个临时态通知视为已持久化终态。保留即时隐藏工具活动，测试改用明确的取消门闩分别验证临时态与提交终态；当时未触发正式发布，修正后重新全量验证。第三方 Mermaid 原包含尾部空白，保持上游字节，差异空白检查仅对自有文件判定。
- 第二轮云端验证 `583d47a`（[运行记录](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/51020586456)）已通过前述编译与服务器订阅回归，浏览器权限用例因 OkHttp Android 公共后缀库缺少 Application Context 而失败。按 OkHttp 5.5.0 [官方 Robolectric 用例](https://github.com/square/okhttp/blob/parent-5.5.0/android-test/src/test/kotlin/okhttp/android/test/RobolectricOkHttpClientTest.kt)补齐测试资源、既有 Robolectric 依赖与 `OkHttp.initialize`；不改权限逻辑、不放宽断言，第三轮云端及正式发布复测均通过。

- 本轮未提交：[八项审查修复](DECISIONS.md#153-工具交接只延续已确认的事实2026-12-22) 已补回归源码，涉及浏览器审批和接管交还、Gemini 缺项回放、整份请求图片预算、已确认停止与跨窗口输出、VPS 重答活动及冷启动孤立媒体。沿用 HostWire 18，无数据库迁移。仅做 Kotlin PSI 语法、内嵌脚本语法和 Git 差异静态检查；未在本机构建或运行测试，未推送、部署，云端待验证。真机重点验 SPA 路由与同址接管后旧审批失效、跨站登录阻断反馈、任务换窗口后续读长输出和进程退出后的媒体回收；手机与 VPS 联验重答审批、停止、断线和成功替换。

- 本轮未提交：[局域网设备访问权限](DECISIONS.md#152-局域网设备访问权限2026-12-22) 已接入 DSH 与手动 SSH，补地址和系统版本边界、一次性登录链接用例。清单、资源 XML、Git 差异静态检查通过；未编译、运行测试、推送或发布。待在原荣耀手机核实 Android 版本，保持网络不变，分别从 DSH 和 SSH 首次进入，验允许后互通、拒绝、设置返回及取消。原反馈中浏览器可访问而两条应用内连接失败；尚未确认该机故障原因。

- 本轮未提交：[共享登录边界与同轮工具收尾](DECISIONS.md#151-共享登录边界与同轮工具收尾2026-12-22) 已接入手机和 VPS。补首次共享登录跨来源、截图回放、输出损坏和分页、Linux 残留子进程、同目标读写冲突、结果未知时禁止交付、取消保留已返回回执、读取预算和托管活动回归用例。**手机和 VPS 需配套升级至 HostWire 18**，实时活动不新增数据库迁移；部署依赖和回收限制见[架构](ARCHITECTURE.md#手机浏览器与命令执行2026-12-22)。仅做 Kotlin PSI 语法、资源 XML 和 Git 差异静态检查；未编译、运行测试、推送或部署，云端待验证。真机重点验跨站登录接管和多图回放；Linux 重点验进程组清理、SSH 断线、同批读写以及停止后重连的活动显示。

- 本轮未提交：[手机共享登录与任务页面回收](DECISIONS.md#150-手机共享登录与任务页面回收2026-12-22) 已接入[全局设置与聊天入口](MOBILE_UX.md#手机助手浏览器)。补跨助手身份复用、精确来源授权、20 个页面批量回收、单次读取与导出、取消失败和导航用例。已做 Kotlin PSI、资源 XML 及差异格式静态检查；未编译、跑测试、推送或部署，云端待验证。真机优先验两位助手分别获准后复用登录、停止与冷启动不恢复标签、重复读图后的内存、SSO 跨站及站点数据清除；WebView 原生网络不提供硬隔离。

- 本轮未提交：[手机浏览器与工具执行](DECISIONS.md#148-手机浏览器与工具执行2026-12-22) 已接入，见[浏览器入口](MOBILE_UX.md#手机助手浏览器)与[运行边界](ARCHITECTURE.md#手机浏览器与命令执行2026-12-22)。新增网络、授权、图像分块、命令续读、回收与并发语义用例。Kotlin PSI 语法、资源 XML 和差异格式静态检查通过；未编译、运行测试、推送或部署，云端待验证。真机优先核对 WebView 身份隔离、离屏长截图、动态图表、登录交还与文件选择、切换助手回收；VPS 需部署新运行时，验长任务停止、断网 SSH 未确认回执、同批读写冲突。锁屏或脱离聊天窗口不保证出图。

- 本轮未提交：[群聊按完整发言交付](DECISIONS.md#147-群聊按完整发言交付2026-12-22) 已替代底部流式预览，审查修正已落地。新增手机入库、播报上限、私有工作与公开历史分离、成员授权、VPS 审批前交付与回放、阅读跟随和连续复制用例。仅静态核对，未编译、运行测试或推送。云端及真机待验：手机和 VPS 并行、两次工具播报后最终答复、审批中断线重连、停止后保留已发播报、长消息上翻不跳转。

- 本轮未提交：[群聊正文与点名交互](DECISIONS.md#146-群聊正文与点名交互2026-12-22) 已接入，补点名去重及保留草稿用例。仅静态检查，未编译、跑测试、推送；云端待验证。真机复核群 Markdown 表格、代码块、姓名点名和键入 @ 的焦点、窄屏图标栏、交替复制与反馈复位。

- 本轮未提交：[群记录副本与按需查阅](DECISIONS.md#144-群记录副本与按需查阅2026-12-22)、[群详情和成员上下文](MOBILE_UX.md#群详情和成员上下文) 已接入手机及服务器。两端按[当前宿主协议](ARCHITECTURE.md#手机浏览器与命令执行2026-12-22)配套升级；群记录副本涉及手机 Room 13→14、服务器 SQLite 8→9。新增用例覆盖超过旧整包上限的分页与断点恢复、同 VPS 成员隔离、撤权和换代、活动提示持久化与跨窗审批、群压缩和清空。仅做静态核对和 `git diff --check`，未本机构建、运行测试、推送或部署，云端待验证。真机优先检查手机重启后续传、离线后恢复、不同成员同轮发言、手动压缩断线只核对、清空保留草稿、撤权后重加及恢复旧备份冲突。跨设备清理部分成功时要重试原操作；离线设备不会立即收到变更。超长记录传输按页，但客户端仍需遍历本地历史计算前缀摘要，待真机观察用时与内存。

- 本轮未提交：[绘图反代路径与语音请求边界](DECISIONS.md#143-绘图反代路径与语音请求边界2026-12-22)。已对照 LittleWhiteBox 核对现有绘图与语音渠道，补协议、映射、取消与播放状态回归用例。仅做静态检查；未本机构建、运行测试、发起真实请求或推送，云端待验证。真机优先复核原反代与官方 Token 的 NovelAI 试画、切换 V5/V4、Fish 音色搜索与试听。截图未显示完整地址，不能确认当次 404 的唯一原因。若使用 VPS 生成，需在该宿主部署新运行时代码。

- 第一阶段：[多客户端审计与 1A～1D 提案](MULTI_CLIENT.md)已整理。待确认首版配置写入权；确认后先验证受限 SSH 接入与旧配对迁移。仅文档，未改运行逻辑、构建或推送。

- **v0.0.21 已发布**：[正式下载](https://github.com/Hhhhenrry-HA/Dalapp/releases/tag/v0.0.21)。发布提交 `5b0e8b6`，已通过 [Verify Dalapp](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50849149413) 与[正式签名发布](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50850762229)；两次均为 752 项 JUnit、零失败、零错误、零跳过，WebView 通知检查及双变体构建通过。正式 APK 已上传并确认为 Latest。本段更新下列旧验证状态；未做真机与真实 VPS 验收，服务器需配套升级至协议 15。
- 发布排障：首次编译发现历史序号查询遗漏，恢复后全量验证；第一次正式发布复测暴露新增并发测试在 62ms 内耗尽 5s 虚拟时钟，已将真实 IO 交互的 worker 和 deadline 放到真实 dispatcher，保留原有断言及超时上限，重新全量验证及正式发布通过。

- 12 月 22 日交接：已补[三类职责与五阶段路线](BLUEPRINT.md#目标结构)，目前是规划，不是新增的客户端、宿主或渠道。
- 更新器改用[系统下载任务](DECISIONS.md#141-更新下载交给-android2026-12-21)。真机重点：立即切后台、锁屏、跨网络暂停恢复、进程回收后离线重开、立即取消、授权返回与安装后清理。确认无重复任务、无后台拉起安装器。未复现用户设备上的中断，不能把原因定为系统杀进程。
- [静态复查修正](DECISIONS.md#142-清空后的回收与用量来源2026-12-22)已落盘。重点验证 Room 12 → 13 保留业务数据、清空后中断与恢复、重答草稿及附件计量、服务器流式查询和重启后回执。手机与 VPS 需配套升级。仅做静态检查，补充的回归用例未运行，未构建、未推送。

- 已核对官方更新器并完成[版本比较与图片格式识别](DECISIONS.md#139-版本比较与图片格式识别2026-12-21)调整。已补充排序和文件头边界用例，未运行。云端验证时一并检查扩展兼容区间、更新检查、图片生成和工作区快照。

- [新建模型能力建议](DECISIONS.md#138-新建聊天模型的能力建议2026-12-21)已收窄，补充型号边界和手动覆盖用例；静态核对，未构建、未运行测试、未推送。

- 本轮未提交：[私聊用量与清空](DECISIONS.md#137-私聊用量与清空2026-12-21)覆盖手机和 VPS。配套升级两端协议；未在本机编译或运行测试，云端验证待推送。优先核对混合回执、打字与重启后的用量、无可用模型时清空、清空时断线，以及新消息和其他助手数据不受影响。
- 文档：按[决策 #136](DECISIONS.md#136-以助手个体定义产品边界2026-12-21)更新开发入口、产品蓝图和公开介绍，撤下失效的功能对照。这次清理只改文档和注释，未推送。
- 代码：最近的云端结果和升级注意事项见下方「助手状态与服务器通信」。下一步用真机和独立测试服务器核对两端聊天、群聊附件、审批延迟和断线恢复，验证 Android 系统入口能否回到正确的助手。
- 专项验收见[蓝图](BLUEPRINT.md#6-分项验收)。记忆重点核对切换话题、改口、删除和切换消息版本后，助手引用的来源是否正确。待决定：记忆与消息版本如何关联、是否自动整理记忆、Responses 是否显式设置 `store: false`。

以下按当时的分支和版本记录验证结果。早期条目中的计划和待办不代表当前安排。

## 2026-12-21 · 助手状态与服务器通信（`dev/assistant-parity`）

- 已完成[活动状态与委托交互、移动表格](DECISIONS.md#134-助手的活动与可委托性分开2026-12-21)和[原生通信桥](DECISIONS.md#135-ssh-通道不再启动中转-jvm2026-12-21)。需要用户主动在设备管理升级配对后端；不要在任务或审批未结束时切换版本。未合并、未发布、未连接或更新线上 VPS。
- [Verify Dalapp](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50814256804) 验证代码 `248d27f68a76916579d8c229197965e7bbfcadbd`：[JUnit](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50814256804/artifacts/17443636869) 124 组 728 项，错误、失败、跳过均为 0；[Debug 包](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50814256804/artifacts/17443122969)和未签名 Release 构建成功。覆盖名单真实状态和授权撤销、自动事件隔断、列宽、发行包重启及部署互斥。
- `ServerDistributionTest` 在 Linux runner 启动发行包内的原生桥，单次冷启动加本机 Unix 套接字首次 ping 16 ms，随后桥进程 RSS 2668 KiB。不是守护进程或整机用量，不含手机网络与 SSH 握手，未测同机旧版基线。仍需真机核对窄屏及大字体、跨设备查看审批后返回、实际 VPS 资源与端到端时延。

## 2026-12-21 · 审批响应与界面减法（`dev/assistant-parity`）

- 已实施[决策 #133](DECISIONS.md#133-找人靠顺序聊天看状态2026-12-21)。手机和 VPS 共用手动顺序与单行顶栏；设备管理只在尝试删除配对连接时解释限制。精简创建、记忆、技能、工作区、语音与答复设置文案。
- [云端验证](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50801272226) 代码 `4eaa40e5141b3a19754c2f0effe71fd04a1298b3`：WebView 通知、Debug 和未签名 Release 通过，[JUnit](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50801272226/artifacts/17438885317) 122 组 719 项，失败、错误和跳过均为 0。[Debug 包](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50801272226/artifacts/17438635850)。
- 已验证并发通道复用、旧审批响应保护和真实 Linux Shell 回执先于下一轮模型回答。尚未实测用户设备耗时；下一步用独立测试服务器对比批准至结果的延迟、重连后顺序与大字体布局。未合并、未发布、未连接或更新线上 VPS。

## 2026-12-21 · 两端助手聊天（`dev/assistant-parity`，未合并、未发布、未更新线上 VPS）

- 基于 `dev/android-integration` 的 `29ee84a`。[用户旅程与实现对照](ARCHITECTURE.md#两端助手聊天2026-12-21) · [交互决策](DECISIONS.md#131-助手不按部署位置分叉2026-12-21) · [协议、文件与授权](DECISIONS.md#132-同一聊天入口下的文件归属与授权2026-12-21)。完成阶段 1–7 的开发与云端验证。已复核助手切换与系统采集、分享草稿持久化、群上传清理、断线后的删除与文件导入核对、历史分页与版本、授权模型的上下文和翻译。
- 已核对代码 `76281bc0f10bbfd01521237a6e3de48778284424` 的 [Verify Dalapp](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50790541554)：WebView 通知检查、Debug、未签名 Release 通过；[JUnit 报告](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50790541554/artifacts/17434320992) 121 组、712 项，失败/错误/跳过均为 0。[Debug 调试包](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50790541554/artifacts/17433723405)。工作树收尾仅更新文档。
- 下一步是实机配合独立测试服务器验收，不能拿线上旧服务冒充新协议：切换两台同名助手，检查右上角、＋、系统分享、相机与听写归属；测试附件发送断网再连、重启恢复、群聊逐成员确认、工作区导入丢回包、删除重答与历史定位、模型撤权及压缩停止。VPS 聊天媒体存储要求非空文件；空文件可直接导入工作区。未做真机和线上端到端验证。

## 2026-12-21 · Android 系统集成（`dev/android-integration`，未合并、未发布）

- [系统入口架构](ARCHITECTURE.md#android-系统集成2026-12-21)。已接入系统分享、打开、选中文字、直接分享、桌面长按与固定、通知回复、快捷磁贴、小组件、默认数字助理、悬浮助手和只读文件选择器。开关在「设置 → 系统集成」。
- 已处理系统集成审查 13 项，见[交接与恢复决策](DECISIONS.md#130-系统入口交接与恢复2026-12-21)。最新代码 `62831160042925361226a56bb501c4c1c769a01a` 的 [Verify Dalapp](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50764601974) 通过 WebView 通知检查、单测、Debug 和未签名 Release 构建。[调试包](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50764601974/artifacts/17423090970) · [测试报告](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50764601974/artifacts/17422627927)。
- 待实机：从相册、浏览器、微信和文件管理器分别冷启动、前台追加、取消；切换手机/群/VPS 并确认草稿；测试选词回填、通知失效、桌面固定和配置、快捷磁贴、助理手势、悬浮授权与锁屏、工作区导入同名文件、Office 打开及撤权。厂商入口及系统分享排序不由应用保证。

## 2026-12-21 · 正式发布 v0.0.19

- `dev/group-chat` 已快进合入 `main`。发布标签指向 `0fefb21`，与验证过的 `613623e` 仅文档不同。[正式工作流](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50740237018) 通过通知检查、单测和签名构建。上海时间 14:11 发布 [v0.0.19](https://github.com/Hhhhenrry-HA/Dalapp/releases/tag/v0.0.19)，已核对 Latest 及 APK（49,956,688 字节）。下方未合并、未发布为当时状态。
- [更新说明](../releases/v0.0.19.md)。纯手机使用无需额外操作。后续实机项目仍见各开发记录。

<details>
<summary>历史开发与验证记录（截至 v0.0.19 发布前）</summary>

## 2026-12-21 · 群聊复审修复（`dev/group-chat`，未合并、未发布）

- [决策 #128](DECISIONS.md#128-群聊停止与中断取回2026-12-21)。本轮补充停止、排队失效、正式绘图清理、语音投影及搜索引用、重启取回与拒绝发布回归。代码 `613623e` 的 [Verify Dalapp](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50737655862) 已通过：WebView 通知检查、单测、Debug 及未签名 Release 构建。
- 待实机：手机与 VPS 同步更新，锁屏通知停止并断网重连；生成后中断最终回答，分别验证确认、不发送和停止；确认同群另一助手能读到已发语音，未发布内容仍私有。

## 2026-12-21 · 群媒体与审查修复（`dev/group-chat`，未合并、未发布）

- [决策 #127](DECISIONS.md#127-群媒体交付与停止确认2026-12-21)。本机任务日志也支持语音气泡。新增回归覆盖停止早于接单、重启、并行审批与唤醒锁、媒体下载损坏后重取、删除清理、音频互斥、服务配置读取失败与单项拒绝、绘图和 SSH 取消。
- 云端按[开发分支提交](https://github.com/Hhhhenrry-HA/Dalapp/actions/workflows/verify.yml?query=branch%3Adev%2Fgroup-chat)核对单测、Debug 和未签名 Release。待实机：更新 VPS 后混合点名，交错批准、停止、断网恢复，验证图片保存和离线语音回放。

## 2026-12-21 · 群聊并行回答（`dev/group-chat`，未合入 `main`，未发布）

- [决策 #126](DECISIONS.md#126-同一条群消息并行回答2026-12-21)。代码提交 `2858aab` 的 [Verify Dalapp](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50722876490) 通过：单测、WebView 通知检查、Debug 和未签名 Release 构建；已上传调试包。新增回归覆盖同轮历史隔离、追问可见性、单成员失败、整轮停止和多成员待核对任务重启恢复。
- 待实机：手机和同一 VPS 多成员混合点名，核对同时审批、全部停止及断网重连。

## 2026-12-21 · 语音消息与 VPS 工具（`dev/group-chat`，未合入 `main`，未发布）

- [决策 #125](DECISIONS.md#125-语音消息和设备服务共享2026-12-21)。按主人最新确认，语音同绘图配置即可用，无额外权限开关。初次集成修正了设备共享提示参数及文件下载参数；`158650d` [通过验证](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50719204187)。补上 VPS 定时任务日志的语音和图片回执展示，`a350836` [最终 Verify Dalapp 通过](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50720397345)：单测、WebView 通知检查、Debug 和未签名 Release 构建，调试包已上传。
- 实机待验：升级 VPS 后按设备共享与撤销，离线运行定时任务后用手机取回结果；配合真实服务检查音色、进度拖动、播放中断、查看原文、保存分享及系统朗读。未使用真实服务密钥，未连接实际 VPS。

## 2026-12-21 · SSH 登录复用（`dev/group-chat`，未合入 `main`，未发布）

- [决策 #124](DECISIONS.md#124-同一配对共用-ssh-登录2026-12-21)。手机端 `94390be` [Verify Dalapp 通过](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50713836229)：单测、WebView 通知、Debug 和未签名 Release 构建；已上传调试包。覆盖配对隔离、并发、取消和最后通道回收。未连接真实 VPS。实测请对照 sshd 的认证成功记录，而非每条 exec 的 session opened；检查冷启动、边聊天边同步和下载、空闲关闭、断网重连。

## 2026-12-21 · 连接与凭据保护（`dev/group-chat`，未合入 `main`，未发布）

- [决策 #123](DECISIONS.md#123-连接身份与凭据保护2026-12-21)。`55d1115` [第一批云端通过](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50710084998)。第二批 [网页重试回归](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50711269606)：已恢复失败页面路径，保留查询参数脱敏；追加 MCP 与配对令牌加密。`5d6a337` [最终 Verify Dalapp 通过](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50711817516)，包括单测、WebView 通知检查、Debug 和未签名 Release 构建，调试包已上传。
- 实机待验：独立核对首次指纹、断线重连、错误指纹拦截、HTTP 风险提示、加密备份跨设备恢复、旧 VPS 手动原地升级和重启。升级前备份，升级后保管配套密钥。未连接真实 VPS 或调用真实模型接口。

## 2026-12-20 · 服务器助手旅程重做（`dev/group-chat`，未合入 `main`）

- **第 1 批已推送并通过云端。** [安装不再调用助手](DECISIONS.md#119-安装后端不再调用助手2026-12-20)：`7ac8b6d` 的 Verify Dalapp 通过。
- **第 2 批：命令权限并入盾牌。** 按[决策 #120](DECISIONS.md#120-服务器助手的命令跟随输入框下的权限开关2026-12-20)删除命令范围、单独授权、「命令权限」菜单与 Bubblewrap 隔离；服务器聊天使用同一款盾牌，询问/自动同手机。协议 v7、服务器库 v5，旧档案和配对缓存在升级入口丢弃 `commands`。补充了模式决定命令审批、库升级、旧配对文件读取的回归。`d458d8e` [云端通过](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50646308778)；实机需「升级服务器」后核对询问时的审批卡、自动时直接执行、切换模式暂停计划。
- **第 3 批：[持续同步](DECISIONS.md#121-配对后持续同步模型服务2026-12-21)。** 修复安装页缺失导入后，`1a6b6fd` [云端通过](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50649074388)。
- **第 4 批：[共用聊天组件](DECISIONS.md#122-手机与-vps-共用聊天组件2026-12-21)。** 盾牌位于输入框下方；聊天、创建和服务页可原地升级。`df06815` [Verify Dalapp](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50649919178) 通过单测、网页通知检查、Debug 和未签名 Release 构建，调试包已上传。待实机检查：断网重连、新协议、升级中断、关闭同步后编辑、窄屏输入和审批。未合入 main，未发布。

## 2026-12-20 · 手动操作负担整改（`dev/group-chat`，未合入 `main`）

- **六批已改。** 按[决策 #118](DECISIONS.md#118-减少手动操作的整改原则2026-12-20)：① 绘图设置页可试画（结果只临时显示），Comfly 导入工作流后用节点下拉映射；② 绘图按供应商保存质量、背景、比例与输出格式（PNG/JPEG/WebP，对话中明确指定的格式优先），Gemini 比例与分辨率、OpenAI Images 质量等参数已接入请求，可从服务拉取模型；③ SSH 与 MCP 可在编辑弹窗内用未保存的草稿测试，MCP 请求头分项填写；④ 工作区新建与重命名只填名字（位置为当前文件夹），可从手机导入文件（同名自动加序号，不覆盖，上限同附件）；⑤ 定时任务开始时间只能用日期/时间选择器；技能标识按名称自动生成、可自定义，可导入 Markdown 成为待保存草稿；语音识别提供常用语言与模型快选，DeepSeek 转写不显示无效的模型/语言项；群聊可选图片；聊天加号菜单可拍照；⑥ 新建助手可从四个模板起步，模型能力开关说明“按名称自动判断”及各开关的作用。
- **云端验证。** 第 1–3 批 `72b1f45`、第 4 批 `6144f0d`、第 5 批 `490c859`、第 6 批 `1b145d5` 的 Verify Dalapp 均通过（单测与两种 APK 构建）；补上第 2 批遗漏的默认输出格式后，`66712f9` 也已通过。
- **测试。** 新增技能标识生成、Gemini 参数与 Comfly 映射的单测；SSH/MCP 弹窗测试、工作区导入、拍照未加专门回归，待实机核对：相机返回后附件出现、取消拍照不残留草稿状态、导入大文件与同名文件、模板切换不覆盖手改名字。
- **待主人确认。** SSH 工作区仍只读（未改）；是否合入 `main` 并发布。

## 2026-12-20 · 正式发布 v0.0.18

- **发布完成。** 主人要求先发布现有版本。开发分支 `dev/group-chat` 提交 `e9824feac2e6d1d9445104a469635c4ed46350f8` 的 [Verify Dalapp](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50627908385) 一次通过单测与两种 APK 构建；快进合入 `main` 后[正式工作流](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50628631197)通过，2026-12-20 21:09（上海时间）发布 [v0.0.18](https://github.com/Hhhhenrry-HA/Dalapp/releases/tag/v0.0.18)，附件 `dalapp-v0.0.18.apk` 49,604,788 字节，非草稿或预发布。内容见[更新说明](../releases/v0.0.18.md)。下面两节的“未构建/未推送”是发布前状态。
- **待实机验证。** 更新后需「升级服务器」（协议 v6）。检查群聊点名与接力的模型调用次数、停止、断线续接，以及私钥文件导入。
- **下一步（已在上节完成）：手动操作负担整改。** 对照小白X 的全应用审查结论按批整改：① 绘图测试/试画与 Comfly 节点下拉映射；② 绘图参数预设、Gemini 比例与分辨率、拉取图像模型；③ SSH、MCP 在编辑弹窗内测试，MCP 请求头分项输入；④ 工作区按名字新建、从手机导入；⑤ 定时任务时间选择器、Skill 自动 ID 与导入、语音识别选项、群聊图片与拍照；⑥ 创建助手引导、模型能力推断提示。待主人确认：SSH 工作区只读是否有意；OpenAI Images 请求目前不传质量等参数，需先接通运行时。

## 2026-12-20 · SSH 私钥文件导入

- 设备管理的私钥登录改用系统文件选择器，支持无扩展名文件，保留遮罩粘贴和检查现有私钥入口。用连接所用的 JSch 在本机解析，按需验证口令，成功后才替换草稿并沿用原授权、加密保存流程。补充导入回归源码；静态检查，未编译、未运行测试或连接服务器。

## 2026-12-20 · 聊天顶栏与群聊

- 本机聊天顶栏将「助手通讯」改为左侧菜单旁的双气泡图标，工作区保留在右侧，标题与状态按顶栏中心对齐。未构建、未实机验证、未发布。
- [项目群聊](DECISIONS.md#116-项目群聊与点名回应2026-12-20)已接入手机和 VPS，含建群管理、结构化点名、审批停止、历史搜索、备份与删除。见[实现与限制](ARCHITECTURE.md#项目群聊2026-12-21)。新增运行时、存储和服务器回归源码；仅静态核对，未构建、未跑测试、未推送。下一步经授权后云端验证，并用真实项目讨论检查调用次数、接力和断线恢复。

## 2026-12-20 · 正式发布 v0.0.17

- **发布完成。** 主人授权后，提交 `b4faa28fb168a88714126c88b5001934733d66e1` 的[正式工作流](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50618076037)一次通过，2026-12-20 19:21（上海时间）发布 [v0.0.17](https://github.com/Hhhhenrry-HA/Dalapp/releases/tag/v0.0.17)，不是草稿或预发布。内容见[更新说明](../releases/v0.0.17.md)。下面各节记录的“未提交/未推送/待云端验证”是发布前的状态，以本节为准。
- **云端验证。** 83 份 JUnit 报告共 544 项：543 通过、0 失败、0 错误、1 跳过。跳过项仍是隔离不可用时拒绝退回宿主 shell 的反向用例，当前 runner 隔离可用，不能把该分支算作通过。网页通知测试通过。
- **正式包核验。** 附件 `dalapp-v0.0.17.apk` 为 49,321,416 字节，SHA-256 `b2c401985446c2989738d8fddf3474c3b440d537db9bb1110e9770ea02fe8095`，与 GitHub 附件摘要相符。`apksigner verify` 通过，包名 `com.henry.dalapp`，版本 `0.0.17/17`，签名证书 SHA-256 与前版一致；标签指向上述提交。
- **待实机验证。** 更新后在设备管理点「升级服务器」（协议 4→5）。重点检查连续请求的缓存读入量、委托结果只出现一次、自动跟进与取消、权限变化后不自动续办、「助手通讯」的分页与审批、共享记忆同步和安装准备。

## 2026-12-20 · 通讯事件与缓存前缀

- **工作区已实现，未提交。** 手机与 VPS 使用[独立通讯日志和追加式收件](DECISIONS.md#115-委托结果只追加一次受托执行使用独立日志2026-12-20)，取消待跟进与停止当前任务分开。手机聊天顶部和服务器聊天菜单可打开「助手通讯」。
- **验证范围：** 静态复核与差异格式检查；补充历史前缀、工具配对、压缩、重答边界、取消、重启、分页和通讯备份回归源码。本地未构建、未跑测试，未推送；云端与实机待验。重点检查连续请求的缓存读入量、手机后台准入和 VPS 断线核对、受托审批与日志可见性。

## 2026-12-20 · 委托结果自动交回与按需续办

- **本地实现，未提交。** 手机和服务器已接入[按需续办](DECISIONS.md#114-委托结果交回与按需续办2026-12-20)，手机发给 VPS 的委托沿用原有结果核对。审批卡区分只交回与自动跟进，本机受托助手不再作为直接聊天答复自动播报或发完成提醒。
- **静态复核，未编译、未跑测试。** 新增回归源码覆盖显式选择、结果归属、并行汇合、忙时等待、重复派发和重启不重放。云端待验证；实机待验后台准入、跨设备断线后收件、审批与通知、自动续办的模型请求和费用。未推送、未发布。

## 2026-12-20 · 共享记忆和后端安装协助

- **本地实现，未提交。** [主人档案与共享记忆](DECISIONS.md#111-主人共享记忆与助手私有记忆2026-12-20)、[按设备双向同步](DECISIONS.md#112-按设备双向同步共享记忆2026-12-20)及[环境准备与标准安装](DECISIONS.md#113-后端环境准备和正式安装分开2026-12-20)已接入。服务器助手不能直接向手机派单，记忆同步也不依赖助手互相委托。
- **提示词已复审。** 聊天提示词按世界、住处、身份、用户档案、三种记忆、工具、目录的顺序排列，统一称“用户”，不再向模型发送服务器编号或它没有的工具名。环境诊断提示词写明每个输入字段和动作后果，限定只回 JSON；解析器接受外层代码块，内容仍严格校验。
- **静态复核，未跑测试。** 补充共享文件隔离、审批时修改冲突、搜索与备份、删除助手保留主库、分片、断线与撤权、模型目录投影、安装诊断及动作限制的回归源码。未在本机编译、运行测试、使用设备、连接 VPS、推送或发布。待获准在开发分支跑 Verify Dalapp；实机再验跨两台服务器的并发离线编辑、撤权时断网、安装准备失败与复检、取消后草稿、升级后配对和原有数据。

## 2026-12-20 · VPS 连续请求复用桥接进程

- **本地已改，未提交。** 按[决策 #110](DECISIONS.md#110-按用途复用短时-ssh-桥接进程2026-12-20)修改手机和后端，后续安装新手机端时，原有设备须在设备管理升级服务器。没有调整堆大小、并发配额或改用原生后端。
- **静态核对，待验证。** 新增复用时逐次准入、读取取消、截断后禁止复用和发行包同进程多轮认证用例。未在本机编译、跑测试或连接真实 VPS；未推送、未发布。云端需核实发行包测试，实机需覆盖长轮询中停止、并行下载、断网重连、升级与锁释放，并分别测空闲、流式和多助手并发时进程数、合计内存与延迟。

## 2026-12-20 · 创建助手与跨设备共享

- **本地已改，未提交。** 创建弹窗按[决策 #109](DECISIONS.md#109-创建助手先展示住处2026-12-20)前置住处选项。静态检查未配对、记录读取失败、离线、无模型与正常创建分支；未构建、未跑测试、未连设备、未发布。

## 2026-12-20 · 聊天进入、发送与连续追底

- **本地已改，未提交。** 主人反馈进入助手、发送问题不置底，流式回复中点击回底后反复脱离。本机与 VPS 原生聊天按[决策 #108](DECISIONS.md#108-聊天默认持续追底2026-12-20)改用默认持续跟随。未将工具调用认定为唯一原因。
- **静态核对，云端待验证。** 已检查暂停入口、发送校验、搜索、工具合并、分页与旧备份读取；补充滚动方向和来源、连续增长、重入及备份回归。未本机编译或跑测试，未连接手机、模拟器或 VPS，未推送或发布。实机验收：分别进入空闲和生成中的助手、在历史处发送、先工具后长正文、上翻后只点一次箭头并等到结束、搜索后回底。确认末段实际可见，不能只看箭头是否消失。

## 2026-12-20 · 正式发布 v0.0.16

- **发布完成。** 主人授权后，提交 `a6ddf4c4fe68cddea9f6d843170a387fa42a75f1` 的[正式工作流](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50587058736)一次通过，2026-12-20 13:45（上海时间）发布 [v0.0.16](https://github.com/Hhhhenrry-HA/Dalapp/releases/tag/v0.0.16)，不是草稿或预发布。包含本机记忆写入修复、连接配置独立保存、委托来源持久化、连接表单展开、流式跟随及 32,000 tokens 新模型默认输出，详见[更新说明](../releases/v0.0.16.md)。
- **云端验证。** 77 份 JUnit 报告共 514 项：513 通过、0 失败、0 错误、1 跳过。跳过项是隔离不可用时拒绝退回宿主 shell 的反向用例，当前 runner 隔离可用，不能把该分支算通过。网页通知另 6 项全部通过。新增的不支持硬链接文件系统发布与恢复、发布失败清理和路径脱敏、空记忆目录首写及介绍/索引、6 项服务配置升级测试均实际通过。
- **正式包核验。** 正式附件 `dalapp-v0.0.16.apk` 为 49,079,836 字节；下载后通过 `apksigner verify`，包名 `com.henry.dalapp`，版本 `0.0.16/16`，签名证书 SHA-256 与前版一致（`08967721a93017163186317039c533550b3f6faaf95ad9cf2549cec66ef1f28d`）。文件 SHA-256 为 `37d1919b01e04d562f646dcc35e1791325c27db3b2f590cd34d79ef99a61c4af`，与 GitHub 附件摘要相符；标签准确指向上述构建提交。
- **验证边界与下一步。** 本机只做静态检查、解析下载的报告及核验产物；未本机编译、运行测试、连接手机、模拟器或真实 VPS。覆盖安装后仍需在原手机核对记忆创建、重开与配置保留，以及设备管理中的服务器升级。以下“未提交／未推送／待云端验证”是本次发布前的历史记录，以本节结果为准。

## 2026-12-20 · 本机记忆写入失败

- **本地已改，未提交。** 报告中两种工具在空目录创建中英文 Markdown 均失败。报错的两条路径与旧版 `Files.createLink(正式名, 暂存稿)` 一致，定位在暂存稿发布而非反向备份。缺少此次设备异常栈，不能确定具体系统拒绝原因。修正范围见[决策 #107](DECISIONS.md#107-手机私有文件在空间锁内原子改名2026-12-20)。
- **静态复核，待验证。** 核对两种工具、本机工作区和编辑器入口、目标复核、回滚、索引及清理。补充不支持硬链接的文件系统、目标冲突、拒绝发布、错误脱敏、空目录首写、读取、目录介绍和索引回归用例。未编译或运行测试，未连设备、模拟器或 VPS，未推送发布。待云端验证后，在原手机各从空目录用 `write` 和 `apply_patch` 新建一篇，重开检查目录、正文和介绍。

## 2026-12-20 · 模型默认输出与委托来源

- **本地已改，未提交。** 新模型的[默认最大输出](DECISIONS.md#105-新建模型的默认输出上限2026-12-20)为 32,000 tokens，升级不改已保存的数值。静态核对添加、编辑、请求协议和上下文预留，补充默认值、显式值与升级保留用例。
- **[委托来源](DECISIONS.md#106-接收方按消息保存委托来源2026-12-20)。** 本机互派、本机到 VPS、同一 VPS 互派均随接手方原问题保存派发时的来源。聊天和搜索区分委托与本人提问，委托不能编辑重发或重新回答。模型回放、上下文估算和摘要共用来源快照，不随发起助手改名或删除改写历史。没有来源的旧消息不从文字猜测归属。
- **升级与验证。** [服务器协议](ARCHITECTURE.md)由 `HostWire` 3 升至 4，手机更新后需在设备管理点「升级服务器」，保留原配对和服务器数据库。升级前留好备份，写入新委托记录后不能直接降级。已补重开、备份恢复、重试、来源验证和模型回放用例，仅做静态核对；本机未编译或运行测试，未连设备或 VPS，未推送或发布，云端待验证。

## 2026-12-20 · 配置独立保存、连接表单和流式跟随

- **本地已改，未提交。** [配置与业务分库](DECISIONS.md#103-长期连接配置独立于业务库2026-12-20)，同步核对计划任务、逐助手 SSH 授权、设备共享、备份恢复和删除助手的写入与回退。[连接表单](DECISIONS.md#104-连接服务表单直接展示可用项2026-12-20)不再折叠。
- **流式跟随。** 本机和 VPS 原生聊天共用 `MessageNavigation`。原先等待空闲才恢复跟随，且同一行连续增高时相同的溢出量可能被合并。现按最新实测布局判断，往历史翻阅暂停，手动或惯性滑回末尾时立即重新跟随；保留本机设置开关、搜索定位、分页与整轮结束才提示新回复的规则。
- **静态核对。** 直接从 GitHub 正式 APK [v0.0.14](https://github.com/Hhhhenrry-HA/Dalapp/releases/tag/v0.0.14) 和 [v0.0.15](https://github.com/Hhhhenrry-HA/Dalapp/releases/tag/v0.0.15) 提取建表语句和 Room 标识，作为升级测试的冻结结构。复核配置列、密文格式、主库打开顺序和读写路径；连接资源 XML 解析、旧折叠引用检查与 `git diff --check` 通过。已补覆盖升级、重开、配置冲突、提交中断重试、未知版本、独立保留、备份回滚和滚动行为的回归源码。
- **待验证。** 没有本机编译或运行测试，未启动模拟器、连接手机或真实 VPS，未推送、未触发云端或发布。授权后走[正式主线](DECISIONS.md#101-个人开发阶段直接走正式发布主线2026-12-20)验证。仍需在实际更新后核对原有模型、设备、凭据和聊天，以及持续输出长文本、思考和工具卡时贴底、上滑阅读与滑回底部的表现。

## 2026-12-20 · 正式发布 v0.0.15

- **发布完成。** 提交 `d5036ccbbd2c9da2eb247656e6d7827fe9468671` 的[正式工作流](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50571692134)成功，2026-12-20 10:47（上海时间）发布 [v0.0.15](https://github.com/Hhhhenrry-HA/Dalapp/releases/tag/v0.0.15)，附件 `dalapp-v0.0.15.apk`，49,047,672 字节。
- **最终验证。** 76 份 JUnit 报告共 498 项：497 通过、0 失败、0 错误、1 跳过；跳过项只适用于隔离不可用环境，本 runner 隔离可用，因此不把该反向分支算通过。网页通知另外 6 项全通过。旧库重建与重开保留、同版异常不误删、服务器隔离、发行包配对与重启回归均通过。
- **正式包核验。** 下载的 APK 通过 `apksigner verify`；包名仍为 `com.henry.dalapp`，版本由旧正式包 `0.0.14/14` 增至 `0.0.15/15`，签名证书 SHA-256 与 v0.0.14 相同（`08967721a93017163186317039c533550b3f6faaf95ad9cf2549cec66ef1f28d`）。APK SHA-256 为 `25eb75b6b9ede2130f4dc39622e8305aaacd317afe3c93adbc8a8d0e18796b8a`，与 GitHub 附件摘要一致。
- **未做。** 未在本机编译或执行应用测试，未连接手机、模拟器或 VPS，未代替主人安装更新。包级覆盖条件已核对，手机上的更新下载安装、实际启动、后台通知及真实 VPS/长时性能仍需实机结果。

### 发布过程记录

- 主人已授权直接发布，按[决策 #101](DECISIONS.md#101-个人开发阶段直接走正式发布主线2026-12-20)使用 `main` 正式签名包作为个人开发与更新验证入口。本次包含下方此前未提交的整理与修复；下方「未提交／未验证」是各次静态复查当时的记录，当前发布结果以本节为准。
- 已补[发布说明](../releases/v0.0.15.md)，正式发布流程接入既有网页通知用例，并在成功或失败时保留测试报告以核对跳过项。首个提交 `4073872` 已推送 `main`；[首轮发布](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50568582162)通知测试通过，按主人新要求主动取消，未生成正式发布。
- 主人明确要求删除旧库，现按[决策 #102](DECISIONS.md#102-个人开发更新时重建旧版本机库2026-12-20)改为更新时重建旧版本机数据库，不做迁移，也不再因旧库卡住启动。补充旧版重建、当前库重开保留、同版校验失败与新版拒绝回归。
- 提交 `46b8019` 的[第二轮云端](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50568997346)通知测试通过，Kotlin 在 SSH 连接准入的默认嵌套 suspend lambda 上触发 IR lowering 内部错误，尚未进入完整测试。改为无默认 suspend lambda 的明确调用与重载，保持准入和连接顺序。
- 提交 `a6a08b5` 的[第三轮云端](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50569654128)已越过 SSH 编译，发现服务器 JSON action 的 `when` 缺少穷尽分支；补上其他 action 继续既有解码的分支。后续 Gradle 用 `--continue` 一次收集各独立任务失败，任何失败仍阻止发布。
- 提交 `dd204ce` 的[第四轮云端](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50570232634)：本机存储 `AssistantStorageTest` 的 10 项均通过，包括旧库重建、重开不丢新助手、同版损坏与新版不误删。发现命令授权选择行的 Compose `selectable` 参数位置错误，已改为具名参数。
- 同轮服务器隔离三项失败来自 CI 前提：[对应镜像](https://github.com/actions/runner-images/blob/ubuntu26/20261214.36/images/ubuntu/scripts/build/configure-system.sh)将 `/usr/share` 递归设为可被任何用户写入，生产路径校验因此正确拒绝 Git 工具链。两条工作流共用准备脚本，仅在临时 runner 收紧相关写权限，不改所有权、不跳过用例、不放宽产品隔离；错误补充具体路径。
- 提交 `de32bb0` 的[第五轮云端](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50570882656)：Release APK 编译完成；发行包启动、配对、强停与重启两项通过，隔离正常环境六项通过，一项只适用于隔离不可用环境的反向用例因前提不符跳过。剩余两项聊天回归失败：SSH 配置的私有 companion 阻止运行时获取 serializer，已开放编译器生成的 companion 并显式选 serializer；工具摘要误把旧别名的展示规则带给 `ls`，已恢复仅显示原有允许的目标。未改测试断言，待云端重跑。本机未编译、未运行测试或连接手机、VPS。


## 2026-12-20 · 第四项静态复查：通知和审批时序（开发分支，未提交）

- **已改。** 按[决策 #100](DECISIONS.md#100-审批提醒随请求结束断线不算答复2026-12-20)修复审批卡片早于任务登记、答复后还等写库才撤回提醒、切换对话误清上一页结果，以及网页观察断开后仍用旧状态提醒的问题。未新增常驻服务，也未提高轮询频率。
- **静态自检。** 追踪本机交互、委托和任务日志审批，核对工作线程投递、前后台切换、通知点击、服务状态和唤醒锁、网页端口释放、断线基线和已发去重。已补答复与取消、过期点击、断流后复核、迟到事件、缺失和畸形状态的回归源码。通知脚本及其用例 `node --check` 语法检查通过；`git diff --check` 通过。
- **未验证。** 没有编译、运行用例、连接设备或 VPS、提交或推送。待测审批答复后立即锁屏、任务状态慢写入、点击其他聊天通知、并发服务和实际 WebView 断线。网页已被系统回收、未列出会话或没有收到有效快照时无法确认请求是否仍在；不能据此断言提醒不丢不重。

## 2026-12-20 · 第四项静态复查：长对话与 SSH 桥接（开发分支，未提交）

- **已改。** 发现文本草稿列表哈希仍可能遍历全部行，工具参数增量还会复制并重新分组全部历史。按[决策 #99](DECISIONS.md#99-流式草稿与桥接帧的边界2026-12-20)改为复用已提交的索引和列表前缀。修正手机误用回复上限发送请求、丢失帧尾仍可接受 JSON 的问题；手机读取 SSH 标准输出时不再复制完整字节数组。
- **静态自检。** 复核两端聊天和本机任务日志的调用点、草稿与落库重叠、重复工具编号、委托独立行、分页锚点、交付与中断。核对手机编码、SSH 通道、桥接和守护进程以及失败处理。已补增量与全量展示结果对照、列表相等与哈希、草稿遮挡旧答复、多字节上限、缺帧尾及解码错误回归源码。`git diff --check` 通过。
- **未验证。** 尚未编译或执行测试，未使用设备或 VPS，未提交、推送或发布。已提交历史变化时仍需重建索引，最后一组工具很长时仍有投影成本。未实测掉帧、内存峰值、SSH 重连或与 Codex 的差距；第四项仍按下方验收清单执行。

## 2026-12-20 · 本机上下文卡片（开发分支，未提交）

- 已按[决策 #98](DECISIONS.md#98-本机上下文卡片的缓存命中2026-12-20)精简面板并加入缓存读数。OpenAI 兼容、Responses、Claude、Gemini 和 Vertex 中转的新消息区分零命中与未上报。此前已落库的零值无法反推是否曾缺报，未重写旧记录。
- **静态自检。** 解析聊天资源 XML，通过 `git diff --check`，核对删除项无残余引用、回执到消息的存取链路、累计分母和手动压缩确认。已补协议解析、零值与缺报、加权统计、工具与摘要、长对话计数回归源码。未编译、未运行测试、未调用服务或上机，未提交或推送。待云端验证与真机核对窄屏、大字号、切换会话及模型、重启、生成与压缩中显示。

## 2026-12-20 · 第四项追加验收：资源与通知（开发分支，未提交）

**第四项尚未完成，当前只有源码改动和静态自检。** 已检查跟踪改动和 27 个新文件的空白与冲突标记，未发现问题。下列实测与已有的构建、隔离部署、断线重连、授权及数据保护检查一起由助手执行。没有可比数据不能断言比 Codex 轻；历史版本的构建或截图不作为本次证据。

### 已实现及静态发现

- **VPS。** 到期调度按助手和计划主键取单条记录，查询运行状态不再连带解码原问题；发送重试仍取原问题核对。SSH 桥接按块读取并校验整帧，转发不再复制整份字节数组。仍然是每次 RPC 一次 SSH exec 并启动一个桥接 JVM；复用 SSH 会话不等于复用进程。聊天长轮询最长 12 秒，流式变化可能频繁唤起新进程。模型启动仍读完整历史，服务并发限制不是总内存、CPU 或进程数上限。
- **手机。** 消息、旧回复和重答草稿的订阅解码移出主线程，草稿与旧回复分开查询。去掉聊天页未使用的技能扫描，保留技能页与模型所需能力。两端聊天按历史与草稿编号查重，普通文本增量复用已提交的工具分组和列表前缀。Room 仍按当前对话整段查询，后台写入也可能触发重查；不靠常驻第二份完整历史或丢弃记录换取速度。
- **通知。** 已按[决策 #97](DECISIONS.md#97-业务通知只在离开应用后发送2026-12-20)调整本机聊天、计划结果、DSH 网页和本机生成服务。从应用可见性追到通知发布、点击、撤回、去重、网页释放及服务停止。没有给原生服务器助手新增推送。
- **自检。** 静态核对 Room 查询与备份全量读取、草稿落库重叠、工具回执、运行归属和桥接大小边界。新增通知生命周期、远端待处理变化、草稿与旧版本并存、桥接截断及字节上限回归源码。21 份变更 XML 解析通过；两份网页通知脚本仅做 `node --check` 语法检查。网页通知用例已接入[云端验证](../../.github/workflows/verify.yml)。未运行用例、编译、连接设备或 VPS，未提交、推送、发布。

### 待执行与判定

1. **VPS 与 Codex 同机对照。** 记录提交、JDK、Codex 版本与常驻启动方式、系统、CPU/内存、资源限额、负载和采样间隔。在同一隔离主机分开跑，两边用相同历史长度、输入、可复现的流式输出、工具负载和并发数；不同能力单列，不混比。分别测冷启动、预热后空闲、打开聊天无操作、流式回复、审批等待、并发助手与定时任务、停止或断线后回落、重连和长时间循环。每组重复至少 3 次，保留原始时间序列。记录服务及其子进程、服务组外 SSH 会话、桥接 JVM 和工具的同步合计 PSS、分项 RSS、CPU 时间、进程启动数及并发峰值，配合 cgroup 当前与峰值、I/O、响应延迟。避免重复计算共享页或相加各进程不同时刻的峰值。逐场景对照稳态中位数、P95、峰值和退出后回落；常驻高于 Codex、负载停止仍持续增长或出现残留进程，须定位并复测，不能以守护进程单值判轻量。
2. **手机存储与流畅度。** 记录机型、Android、内存、刷新率、构建类型、数据量和附件字节数。用隔离数据对照短会话、千条和万条历史，含工具、旧版本、图片与共享附件。测冷开、切换、滚动、搜索、重答、持续流式、并发任务、退出与再打开；分离本机、服务器聊天及保留 DSH 网页的开销。记录首屏和读写耗时、掉帧与帧时 P95/P99、进程及 WebView PSS、堆与 GC、后台 CPU/唤醒锁/网络、数据库与 WAL、附件目录实际占用。核对无关写入触发的查询和解码次数、任务和请求日志裁剪、最后引用释放与文件回收；删除行不等于文件缩小，服务器只列最近 30 次也不等于日志已裁剪。卡死、持续增长、丢记录、误删仍有引用的附件或空闲仍持锁均需修复复测。
3. **通知与前后台。** 按[决策 #97](DECISIONS.md#97-业务通知只在离开应用后发送2026-12-20)逐事件记录系统通知数量、声音、振动、应用内入口和点击目标。覆盖同一聊天、其他助手、设置、网页、分屏、旋转、切后台、锁屏、快速往返、重连、冷启动和拒绝权限。前台新增业务系统通知为 0；前台已结束的事件离开后不补发，仍待处理的审批或输入只提醒一次，已解决不再提醒。后台核对完成、失败、定时提醒和变化各自去重，返回不误清其他目标。并发生成时另查强制服务通知静默、停止只影响对应运行、完成后清理和唤醒锁释放。区分网页未连接、系统限制与实际收到却漏发；未观测到的场景不得算通过。

## 2026-12-20 · 输入栏与回底提示（开发分支，未提交）

- 按[决策 #96](DECISIONS.md#96-只有整轮结束才提示新回复2026-12-20)统一按钮尺寸和两端的未读判定。修正协议图标从 SVG 转成 Android 矢量资源时圆弧参数连写的问题；Gemini 的四个色层引用同一轮廓，保留原配色、Claude 图形和 OpenAI 主题着色。
- **自检（静态）。** 从资源渲染三枚图标的离线预览，核对了轮廓边界；追查本机运行登记、服务器分页确认、审批、交付、停止和错误处理。已补回归源码，覆盖正文已落库但仍在运行、成功与失败交付、流式草稿、工具进度和中断。未编译、未执行测试，静态预览不是 Android 实机截图。待上机核对输入栏和回看历史时从普通箭头到「新回复」的切换。

## 2026-12-19 · v1.0 前整理（开发分支，未提交）

- **第一项，本体。** 按[决策 #91](DECISIONS.md#91-v10-前不保留向后兼容包袱2026-12-19)和[决策 #92](DECISIONS.md#92-手动管理设备授权助手和查看任务是三件事2026-12-19)整理助手、设备、手动维护、逐助手授权和任务日志。废弃的原生 DSH 聊天已移除；保留独立网页、登录和设备管理。当前数据边界见[架构](ARCHITECTURE.md)：Room 11 不迁移、不自动清库，便携备份仅接受 V5。任务日志不进主聊天、草稿、搜索或备份。
- **第一项自检（静态）。** 已沿界面和后台唤醒两条路径核对启动检查，回查通知、日志返回、授权撤销、备份归属冲突和失败回退；补了不支持的库版本、凭据不可读、日志隔离、同编号冲突和恢复失败补偿等回归源码。静态检查发现并修正：设备簿失败阻断本机、离开网页保存失败后重复处理通知、查看任务详情切掉服务器助手、跨服务模型编号冲突。附件按内容复用；跨 Room、设置与文件的恢复遇到普通错误会尝试撤回，不保证强杀或掉电时原子回滚。当前改动未编译、未运行测试、未推送，不沿用下方历史构建结论。定时任务没有实测记录。
- **第二项，VPS 后端。** 依[决策 #93](DECISIONS.md#93-服务器采用单进程分助手运行与增量读取2026-12-19)完成源码拆分，SQLite 取代整份快照；聊天按助手订阅和补页，独立复用 SSH 会话，部署前检查数据目录。见[架构](ARCHITECTURE.md#dalapp-服务器上的助手2026-12-19)。
- **第二项自检（静态，2026-12-20）。** 沿手机页面、连接池、安装、Unix 套接字、共享配置、助手准入、存储和重启路径核对。修正了长读占满请求线程、应用过期读结果、启动探活过早、过大消息卡住翻页和跨页工具合并定位等问题。新增数据库拒绝与回滚、协议与重连、审批与停止、分页、连接失效回归源码。检查已有改动及 11 个新文件的空白，解析 12 份变更资源 XML。未实际验证 SQLite 驱动与发行包、Android 页面、并发时序、网络重连或部署；未编译，未运行测试。每次 RPC 仍有一次 SSH exec 和桥接进程；长轮询只在打开页面时工作，不是系统推送。
- **第三项，两端共用运行时。** 依[决策 #94](DECISIONS.md#94-共用运行规则权限与结果归执行助手2026-12-20)，共用上下文处理、工具装配、审批详情、日历与委托规则。服务器补上受控非交互命令、按回执交付文件、助手自己的定时计划和同机委托。当前能力与限制见[服务器架构](ARCHITECTURE.md#服务器上的权限任务和交付)，入口见[移动交互](MOBILE_UX.md#功能入口与返回)。
- **第三项自检（静态，2026-12-20）。** 从手机选择模型到服务端准入、工具开始与回执、停止和重启逐项核对。修正了任务文件误查主对话、委托结果未绑定发起人、待批命令缺少完整参数、工具无回执却报普通停止等问题。离线撤销再分享即使只送达内容相同的新版本，也会取消旧运行并暂停相关计划；同一版本的重复确认不重复暂停。已增加对应回归源码，未执行。
- **第四项，助手侧验收（只做了静态部分）。** 核对当前协议、数据库版本、手机与服务器请求、界面资源引用和发行包接线。`git diff --check` 无空白错误；另查了新增源码和资源的行尾空白与冲突标记，15 份变更或新增 XML 语法解析通过。`ServerDistributionTest` 已接入服务端测试，设计为在 Linux 临时主目录从发行包启动、配对、强停、重启并核对身份、鉴权和权限；未执行。当前只有一位使用者，手机和服务器定时任务都没有实测过。
- **部署链路复查（静态，2026-12-20）。** 按[决策 #95](DECISIONS.md#95-缺少服务器数据库时区分首次启动和数据异常2026-12-20)修正数据库缺失时可能误建空身份的问题，核对了升级停服前、提交部署、回滚和服务启动的检查顺序。补了 `ServerStoreTest` 回归和 `DalappDeploymentTest` 隔离脚本用例；后者使用临时主目录、模拟的服务管理器和启动器，覆盖安装、启动失败、恢复、过期确认、数据异常与卸载重装，不能替代真实 systemd 或 SSH 验收。[云端验证](../../.github/workflows/verify.yml)改为成功时也保留测试报告，便于核实跳过项。以上用例和工作流均未执行。
- **待执行，不计为通过。** 本次没有编译或运行任何测试，没有连接真实设备或 VPS，也没有提交、推送或发布。获准后在开发分支按本次提交核对 `Verify Dalapp` 的测试与两种 APK 构建；另在隔离 Linux 环境检查安装、升级、卸载保留数据、断线重连、命令隔离与撤权、并发和长时运行。需要 Bubblewrap 和用户命名空间的用例若跳过，仍算未验证。

以下为历史工作记录，按对应版本与提交理解。

## 2026-12-19 · 答复交付提示对齐小白助手（v0.0.14 已发布）

- 按[决策 #90](DECISIONS.md#90-答复交付提示与小白助手对齐2026-12-19)改交付文字、空回复提醒、清单位置（移到系统提示末尾，每轮历史只存 4 条预演）、回执 JSON 和 `delivery-` 预演编号；同步历史投影、时间线折叠、删除、检索（去掉邻近消息查询）、压缩与相关测试，并同步内置 `dalapp_catalog.json` 中的 `deliver-response` 插件快照至 `0.1.1`（公开分发仓 `Hhhhenrry-HA/dsh-plugins` 提交 `6233464` 已推送）。
- 首轮云端 `Verify Dalapp`（`50490009518`）遇到 Maven Central 对 Robolectric 运行时 SDK 下载的 HTTP 429 限流；随后在 `build.gradle.kts` 将 Robolectric 下载源切至 Google Maven Central 镜像并在工作流中缓存 `~/.m2/repository/org/robolectric`。提交 `592657e5ebef2c6f6551ff92e54769ba5772dcea` 的 [Verify Dalapp](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50491187320) 已通过单测、未签名 Release 与 Debug 构建；随后推送 `main`（提交 `394356b96b56439f223aa15f8b1b361125095e16`），[Release 工作流](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50491881784)通过，已发布 [v0.0.14](https://github.com/Hhhhenrry-HA/Dalapp/releases/tag/v0.0.14)（`dalapp-v0.0.14.apk`）。
## 2026-12-19 · 输入栏模型按钮改为协议图标（未编译）

- 本机聊天输入栏不再显示模型全名，按当前模型的协议显示一个圆形图标：OpenAI（兼容 / Responses，跟随主题色）、Claude、Gemini（含 Vertex 中转），未选模型时显示原通用图标。点按行为不变（支持思考强度时弹菜单，菜单内显示全名），读屏仍朗读模型名与思考强度。底排顺序改为：「+」（最左）、权限、用量环、（语音，宽度够时）、模型、发送。图标由主人提供的 SVG 转为矢量资源 `feature/chat/src/main/res/drawable/ic_protocol_*.xml`。未编译、未上机查看。

## 2026-12-19 · Dalapp 服务器上的助手（云端已编译测试，待真机验收）

- 按[决策 #86](DECISIONS.md#86-助手创建时定家2026-12-19)–[#88](DECISIONS.md#88-按设备单向同步配置2026-12-19)实现，结构见[架构](ARCHITECTURE.md#dalapp-服务器上的助手2026-12-19)。新增 `:core:host`、`:server`；在已保存的 SSH 设备上检查、安装、配对、升级、卸载和恢复部署；按设备共享模型服务、用户资料、技能与 MCP，以设备回执确认同步与撤权；侧栏统一列出本机与服务器助手，可在指定设备上创建；服务器助手使用原生聊天页（审批、停止、编辑、删除）；本机助手可委托服务器助手，聊天里可请求打开安装向导（设备选择、指纹核对和授权仍由用户确认）。DSH 网页登录仍为独立入口，SSH 工作区选择不改变助手所在设备。
- 已补回归源码：`ServiceGrantTest`（删除、乱序、迟到回执）、`ServerEngineTest`（版本跨重启、撤权中止运行、按运行编号审批与停止、重启不重放、技能/MCP 同步墓碑与运行内撤权）、`DalappSshHostTest`、`TaskRepositoryTest` 中的跨设备委托重启核对。只做了静态调用链核对与空白检查（另由独立审查核对了调用签名、模块依赖、资源引用、`HostedId` 路由和存储就绪判断，未发现可证实的缺陷）；按审查疑点补上：同一台服务器已由另一条 SSH 记录配对时拒绝重复配对并提示，避免侧栏列表键冲突和聊天页找不到设备。主人要求直接发布 v0.0.13。云端首轮修了三处构建错误（服务器安装包改用 Variant API 打进资产、服务器聊天页的 setter 与属性同名、记忆页重试回调类型），提交 `1c4e943a30b7e2415059d17ac08a08fe522a17ec` 的 [Verify Dalapp](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50477293597) 已通过单测、未签名 Release 与 Debug 构建；随后推送 `main`，[Release 工作流](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50478169738)通过，已发布 [v0.0.13](https://github.com/Hhhhenrry-HA/Dalapp/releases/tag/v0.0.13)（`dalapp-v0.0.13.apk`）。**仍未连接真实 SSH 验证安装与同步**。**未在本机编译或运行测试，未连接 SSH、未调用模型或其他业务服务，未提交或推送**。
- 上述验证只对应 v0.0.13。当前开发分支的能力和限制见[服务器架构](ARCHITECTURE.md#dalapp-服务器上的助手2026-12-19)，未执行的检查见本文开头。

## 本机助手与任务 · 历史开发记录

- [本机助手与委托](ARCHITECTURE.md#本机助手与委托2026-12-19)按[决策 #85](DECISIONS.md#85-一个本机助手就是一个会话2026-12-19)落地。回归源码包括同名助手、私有记忆、模型绑定、委托回执、进度归属和按运行编号停止。现行存储格式和验证状态以上方开发分支记录为准。

## 2026-12-19 · 本机任务

- [任务中心与调度](ARCHITECTURE.md#本机定时任务2026-12-19)按[决策 #84](DECISIONS.md#84-本机调度与前后台同权2026-12-19)实现。计划唤醒先登记、再发布版本，终态与待发通知一起落库，长任务只在完整批次边界交接。回归源码覆盖日历、重复领取、接续、停止、通知和日志隔离。
- 云端已通过：[首轮编译](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50444311874)发现任务编辑页缺少 Material 3 下拉菜单的扩展函数导入。修复后，`feat/deliver-response` 提交 `c757263cb74c2ca4bc85db11bb10b9a80b49573f` 的 [Verify Dalapp](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50444880751) 已通过单测、未签名 Release 和 Debug 构建；[Debug APK](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50444880751/artifacts/17291874687) 已上传（临时产物）。未推送 `main`，未打标签。

## 2026-12-19 · #81 / #82 开发分支验证

- `feat/deliver-response` 提交 `82db8c381b5ed6d3079efeaa81a739b80cba1b04` 的 [Verify Dalapp](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50334317308) 已通过单测、未签名 Release 与 Debug 构建；[Debug APK](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50334317308/artifacts/17243158628) 已上传（临时产物）。未推送 `main`、未打标签、未正式发布。
- 下一步用 Debug 包真机验收下列两项。云端通过不等于真实 SSH、锁屏通知或同设备升级路径已验证；升级验收需要同应用 ID 且同签名的新旧安装包。

## 2026-12-18 · 本机助手与默认工作区（待验收）

- 已按[决策 #82](DECISIONS.md#82-本机助手与默认工作区2026-12-18)接入按轮固定的默认工作区和同轮多目标文件、读图与命令工具。[逐台授权](DECISIONS.md#83-ssh-逐台授权给本机助手2026-12-18)、Room 7→8、在用保护和审批/回执分层见[架构](ARCHITECTURE.md#本机助手的工作区2026-12-18)。保留独立远程助手和手动 SSH 入口。
- 前台任务和可选审批通知区分等待确认与生成。点击只返回对应对话；审批结束清除提醒，冷启动清理失效的本机审批通知，沿用中断恢复机制。未新增常驻服务、定时或主动检查。
- 补了同路径不同根、审批中改默认值、目录替换、不可用目标、命令超时、主机指纹、中断后原目标回放与本机交付、迁移/备份、在用保护和通知生命周期的回归源码。已做源码静态复核、差异空白及资源 XML/重名检查；未在本机编译、运行测试、模拟器或业务接口，未连接真实 SSH。
- 真机验收：核对升级后授权、主机指纹变更、两台 SSH 同名路径、锁屏审批时切默认值、断线与杀进程后的提示和交付，检查窄屏审批详情。

## 2026-12-18 · 常驻资料与按需读取（待验收）

- 本机单助手已按[决策 #81](DECISIONS.md#81-稳定的记忆目录与按需读取2026-12-18)替换最近修改摘录。设置页能分别编辑常驻资料和普通记忆的目录介绍，助手修改资料时展示拟替换的字段。调用与存储见[架构](ARCHITECTURE.md#文件与记忆2026-12-18)。
- 已补回归源码：换话题或只改正文时常驻内容不变；介绍与路径变化更新目录；真实读取回执按渠道或本地调用编号入库、跨轮回放；资料冲突拒写、旧备份兼容。备份用例在导出后先改掉普通记忆，再核对恢复后的资料、原文件、Room 文档和目录。
- 已做静态复核、差异空白和聊天资源 XML 格式与重名检查。未运行本机构建、测试、模拟器或业务 API。
- 后续核对真机资料修改确认与冲突提示、不同模型的记忆读取回放，以及不支持工具时的表现。多助手后续进展见[本机助手与委托](ARCHITECTURE.md#本机助手与委托2026-12-19)。

## 2026-12-18 · [v0.0.12 正式发布](https://github.com/Hhhhenrry-HA/Dalapp/releases/tag/v0.0.12)

- 发行范围见[更新说明](../releases/v0.0.12.md)。发布提交 `93f792ce06daa74e5af1617a72c8e906371ab243` 的[开发分支验证](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50284507586)通过单测、未签名 Release 与 Debug 构建；同一提交的[正式发布流程](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50286041455)通过，已核实正式签名 APK 上架。下面同日条目记录发布前的开发过程。
- 尚未做真机或真实 SSH 验证。OpenSSH 目录重命名仍有[并发抢占目标的已知限制](DECISIONS.md#79-文件批次与读图回放2026-12-18)。

## 2026-12-18 · 通用文件工具与本机记忆（`feat/deliver-response`，未提交）

- 已按 LittleWhiteBox 3.4.3（SillyTavern 1.19.1）适配本机、SSH 和记忆，移除四个专用记忆工具的重复注册。工具与仓库归属见[架构](ARCHITECTURE.md#文件与记忆2026-12-18)，适配差异、读图与恢复边界见[决策 #79](DECISIONS.md#79-文件批次与读图回放2026-12-18)。未增加 DSH 连接工具。
- 本机工作区与记忆编辑器和工具共用文本校验及保存逻辑。旧稿冲突时保留草稿；回滚期间同名文件被外部改写时保留新稿和原件，详见[决策 #79](DECISIONS.md#79-文件批次与读图回放2026-12-18)。
- 已处理文件工具复核的十项问题：合并后的旧稿保护、SSH 编码与部分移动、记忆恢复冲突与大行读取、审批卡和完整操作按钮重叠、读图取消清理与整次请求预算、转码附件名、含冒号文件交付。具体处理与剩余边界见[决策 #80](DECISIONS.md#80-文件并发保护与读图资源边界2026-12-18)。
- 已补旧行号覆盖、SSH 权限拒绝与丢回复、恢复拒绝前后文件和双索引不变、大记忆跨块读写、读图取消与多渠道跨批预算、转码和交付路径等回归源码。仅做静态复核，未运行本机构建、单测、模拟器、业务 API 或真实 SSH；未推送，云端 `Verify Dalapp` 待验证。
- 后续优先验证：Android 私有目录硬链接和断线恢复；真实 SFTP 扩展、权限与超时；记忆拆合后检索、导出再恢复和旧稿冲突；长图、动图、压缩续跑与切换模型；旧会话交付和多文件审批在窄屏大字号下的可达性。

## 2026-12-18 · 本机联网与上下文用量（`feat/deliver-response`，未提交）

- 已接入按问题取搜索片段、本地解析、批量读取、运行内复用与追加续读，聊天工具详情按网页展示；同时区分主请求实测输入与实时估算。行为及边界见[决策 #70](DECISIONS.md#70-本机网页读取与续读2026-12-18)、[决策 #71](DECISIONS.md#71-本机聊天的实测输入与估算2026-12-18)。
- 已补渠道请求与回执、正文结构、分页与刷新、历史回放及用量匹配测试源码。未运行本机构建、测试、模拟器或真实业务 API，未推送，云端 `Verify Dalapp` 待验证。后续核对低版本 Android 的解析兼容性、同轮复用与续读详情、输入草稿和切换模型时的用量显示；无同题账单实测。
- 静态复审的 7 项问题均已修复并补回归用例，见[决策 #72](DECISIONS.md#72-搜索请求与网页读取的边界2026-12-18)、[决策 #73](DECISIONS.md#73-发送前预演与用量有效期2026-12-18)。已做差异空白与聊天资源 XML 检查。后续在云端运行新增用例，真机重点核对部分失败提示与读屏、开启交付时临近输入上限的草稿、固定目录下修改 SSH 配置和快速切换模型的过渡显示。

## 2026-12-18 · 本机聊天附件入口（`feat/deliver-response`，未提交）

- 已拆分加号菜单中的图片与文件入口，见[决策 #69](DECISIONS.md#69-本机聊天分开选择图片与文件2026-12-18)。待真机核对照片与文件选择器、多选混合追加、取消后保留草稿、旧设备图片筛选及返回后手动发送。未运行本机构建或测试，云端待验证。

## 2026-12-18 · 本机联网消耗对照（优化前的静态基线）

- 对照 LittleWhiteBox 3.4.3（SillyTavern 1.19.1）时，Dalapp 一次只能直接读取一个网址，下载整份响应后取前 512,000 字节解析，每页最多返回 16,000 字符正文；重新执行同网址的抓取会再次发起 GET。小白可按问题取片段、合并读取并在本轮续读。两者都可能在后续请求中再次输入已返回的工具结果。多页的字符上限比较不代表实际用量或费用差距。

## 2026-12-18 · 简化聊天楼层操作（`feat/deliver-response`，未提交）

- 已移除本机消息「…」菜单与选字弹窗，删除改用操作栏图标，交互见[决策 #68](DECISIONS.md#68-聊天楼层的轻点与长按2026-12-18)。待真机核对用户气泡和 Markdown 回复长按拖选、纯附件轻点、删除确认及撤销。未运行本机构建或测试，云端待验证。

## 2026-12-18 · 本机答复交付 + 按渠道独立保存配置（`feat/deliver-response`，云端待验证，未发布）

- 已完成本机答复交付全链路实现（协议/配置、三工具与轮次结束语义、预演持久化与历史投影、重答晋升/搜索/删消息适配、时间线折叠与主正文分离、复制/选字/翻译/朗读/版本/压缩适配，以及「设置 → 工具与扩展 → 答复交付」设置页）。见[决策 #65](DECISIONS.md#65-本机答复交付2026-12-18)。
- 已完成联网搜索、图片生成与语音（ASR / TTS）按渠道独立保存密钥与参数，移除切渠道清空凭据弹窗，适配加密存储与无密钥备份/恢复。见[决策 #66](DECISIONS.md#66-联网搜索图片生成与语音按渠道独立保存配置2026-12-18)。
- 已补充协议/执行循环/压缩单测、时间线单测、Room 仓库与偏好集成测试、按渠道保存与无密钥备份回归测试及导航归属测试。未在本机跑 Gradle/模拟器，未推送开发分支，**云端 `Verify Dalapp` 待验证**，未合并 `main` 或发布。
- **静态复审 8 项已在工作区修复，尚未编译或运行测试**。修正跨模块可空偏好写入与 Robolectric 对 AndroidKeyStore 的依赖；渠道输入归属、配置读取失败保护、独立搜索条数、空白交付、正文检索及工作要求保存规则见[决策 #67](DECISIONS.md#67-渠道写入保护与答复交付校验2026-12-18)。
- 已补回归用例：迟到的输入、单渠道升级、读失败后保护与重试、无密钥备份、空白交付失败后重试、转义正文检索及跨页结果排序。下一步由云端确认 Kotlin / Room 编译与测试；真机检查快速切换、密钥库异常恢复、编辑后返回与保存失败重试。

## 2026-12-18 · 前台更新检查（开发分支，未发布）

- `e6222e2` 已通过[云端验证](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50121064156)。见[决策 #64](DECISIONS.md#64-前台更新检查2026-12-18)。时间间隔有单元测试，前后台切换及新版提示仍待真机验证。

## 2026-12-18 · 本机断流恢复（开发分支，未发布）

- `e28af0d` 已通过[云端验证](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50110748207)。策略见[决策 #63](DECISIONS.md#63-本机模型断流恢复2026-12-18)。回环 HTTP 与模拟模型覆盖缺失结束标记、截断续写、工具批次纠错、先写入后断流、重试耗尽及取消。未复现用户当时的模型服务中断，未知确切成因。

## 2026-12-18 · 回底入口（开发分支，未发布）

- `44afc92` [云端验证通过](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50103592386)，见[决策 #62](DECISIONS.md#62-回看历史时才显示回底入口2026-12-18)。待真机检查浮现动效及新回复提示。

## 2026-12-18 · [v0.0.10 正式发布](https://github.com/Hhhhenrry-HA/Dalapp/releases/tag/v0.0.10)

- `main` 的 `9bc8899` 已通过[签名发布](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50097723435/attempts/2)。首次 Maven 依赖获取失败，原提交重跑成功。包含下述本机助手循环与侧栏、聊天导航改动。

- `68ba37b` 已通过[云端验证](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50095220980)。规则见[决策 #61](DECISIONS.md#61-本机助手工具循环2026-12-17)。模拟模型覆盖连续 20 轮后正常完成、重复提醒与回执保真。未在真实 VPS 上执行任务。

## 2026-12-17 · 侧栏导航修复（已随 v0.0.10 发布）

- `f78fc02` 已通过[云端验证](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50084663083)。本机与原生远程消息列表增加上下跳转，本机主动打开对话定位到末尾。定位规则有单元测试，未实测超长会话、手势与按钮，未修改 DSH 网页。
- `ece75b7` 已通过[云端验证](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50081833365)。本机对话右侧恢复「…」菜单，保留长按、原有单列表排序与图钉标记。未真机验证，未发布。
- `fix/drawer-navigation` 的 `1434d55` 通过[云端验证](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50079370006)。工作区整行可点，底部左设置、右更新。导航测试覆盖返回和显式打开聊天的区别，真机点击响应与转场待验证。
- [v0.0.9](https://github.com/Hhhhenrry-HA/Dalapp/releases/tag/v0.0.9) 已通过[正式发布](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50072005728)，用户已完成更新。停止额外下载核验，后续仅在更新异常时排查附件。

## 2026-12-17 · 界面细节打磨（已随 v0.0.9 发布）

- 模型服务：使用模型改为卡片上的独立「使用」按钮，编辑和移除收进 ⋮ 菜单，移除可撤销。底部固定「保存」栏，有改动时提示未保存，离开前确认；模型子编辑页同样有离开确认。
- 侧栏执行环境卡片：只显示环境名和类型（未就绪时标红），不再拼接「手机 · SSH · 切换 DSH 设备」。执行环境页远程助手卡片标题改为「电脑上的助手」，去掉 DSH 术语。
- 上下文圆环和详情进度条：浅色轨道、主色填充，加粗，接近阈值或已满时变色。
- 举一反三：人设、记忆编辑、SSH 表单、MCP 表单离开时确认，不再静默丢失；删除记忆、SSH 服务器、MCP 服务、恢复备份、清空日志前确认；终端连接中返回时确认；NovelAI 数值可清空重输；远程状态点区分连接中和失败；文件编辑页「未保存」不再被截断；空状态补添加按钮；触控高度补足 48dp。
- 提交 `60bd0e4` 已通过 [Verify Dalapp](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50059712061)（测试、未签名 Release、Debug 构建）。尚未真机检查，未合并 main，未发版。
- 侧栏改版 `1b4e849` 已通过 [Verify Dalapp](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50066633162)，未真机检查：顶部一行显示助手名（点按切换本机或远程）和新建按钮，取消彩色大按钮；底色用最浅的表面色，选中和搜索框用中性灰；对话行单行、无 ⋮，长按出置顶、重命名、删除（读屏可用自定义操作）；底部执行环境改为无底色的一行。
- 已定：执行环境页分组保留「本机助手」，与「远程助手」按 AI 运行位置区分。

## 2026-12-17 · DSH 定时检查与会话提醒

- main 仅推送监控及发布排除配置 `eec8838`，[首次云端运行](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50039080852)通过。rc.3 六个候选包安装、Web 启动、插件清单及前端预加载资源均通过。未发布插件或 APK。公开 v2 目录尚未上线，暂以固定提交的候选生成脚本验证。
- 普通构建与发布只跟踪当次任务。当前会话每 6 小时检查 DSH 新版本和兼容测试结果，执行本机 `.uitest/watch-actions.ps1`，状态保存在 `.uitest/actions-watch.json`。历史运行回放可识别失败步骤、恢复和去重，尚未实测真实新故障的定时投递。保留这两个本地文件。

## 2026-12-17 · 开发分支云端验证

已增加 [Verify Dalapp](../../.github/workflows/verify.yml)，日常流程见[构建与验证](../../AGENTS.md#构建与验证)。`dev/cloud-verify` 的提交 `69f04ff` 已通过[首次 GitHub Actions 验证](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50030004415)。单元测试、未签名 Release 和 Debug 构建均成功，调试包已上传，保留 3 天。本次未在本机启动 Gradle、模拟器或运行项目测试。开发分支已含下方 DSH 客户端改动，未合并 main 或发布插件。

## 2026-12-17 · DSH 0.3.0-rc.3 服务提示（本地未发布）

- 改动见[远程服务版本提示](DECISIONS.md#54-远程服务版本提示2026-12-17)。Android 35 只读模拟器以回环页面和模拟目录复现 rc.3 连接 rc.1 目录，验证首次自动提示、顶部按钮、重新检查、重启去重、模拟目录更新后出现授权且可稍后再说。未接入用户设备。
- `gradlew.bat test :app:assembleRelease --console=plain` 成功，222 项通过，8 项跳过。隔离官方 rc.3 实装发现线上移动端、工作区、重发包锁定 rc.1 被拒绝，原压缩模型包可安装。早期逐版候选已由下面的范围包取代。未推送或更改公开目录。

## 2026-12-17 · [插件兼容范围](DECISIONS.md#55-dsh-插件按兼容范围分发2026-12-17)（本地未发布）

- 已准备 `build/range-feed` 双目录及六个安装包，随包快照已同步。独立插件源码仓库不在本机，基于发布原包生成。未推送插件仓库或客户端。部署方式见[远程说明](DSH_REMOTE.md#首次连接与增强功能)。
- 官方 0.3.0-rc.3 独立环境六项已安装、已启用，清单无错误，Edge 实际页面加载无报错。未逐项验证业务流程，未连接用户设备。测试模拟后续 RC 和补丁版的匹配、已授权旧包更新计划及拒绝未授权更新。完整 `gradlew.bat test :app:assembleRelease --console=plain` 通过，224 通过，8 跳过。

## 2026-12-17 · [v0.0.8 正式发布](https://github.com/Hhhhenrry-HA/Dalapp/releases/tag/v0.0.8)

- 主人已授权发布，包含以下本机后台任务、聊天精简、设置导航、自动重试及统一执行环境的全部已验证改动。正式版本名与版本码更新为 0.0.8 / 8，[发布说明](../releases/v0.0.8.md)列出变更和已知验证边界。
- 正式版本运行 `gradlew.bat test :app:assembleRelease --console=plain` 通过。44 组 229 项，221 通过，8 项独立 DSH 实例验证跳过，零失败。设备、回环模型与大字号实测沿用下方同实现预览记录，未新增真实服务兼容性声明。
- 已推送发布提交 `6a98c13`，[GitHub Actions](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/50018070546) 首次运行测试、签名构建与发布成功。v0.0.8 标签指向该提交，latest 为本版，中文正文与[发布说明](../releases/v0.0.8.md)保持一致。
- 从 GitHub 下载正式附件核实版本名 0.0.8、版本码 8、19,109,230 字节，SHA-256 `CA52D8A6FE58F83DC0A5B666E719E36DB6D89A9BFEC42FAE7F473C203B29954A` 与附件 digest 一致。正式云端 APK 未另跑模拟器。
- **签名更正**：本次直接比较 GitHub v0.0.7 与 v0.0.8，正式证书 SHA-256 均为 `08967721a93017163186317039c533550b3f6faaf95ad9cf2549cec66ef1f28d`，可正式版覆盖升级。当前本地构建/预览使用 `CN=Dalapp Local Test`，证书 `9964b75b34615d705c9294e1f213ab3977204809bdc7ed8b26d377a3a2df9ac2`，与正式签名不同，不能直接覆盖。先前泛称预览可覆盖正式版的表述不适用于这些本地测试签名包；安装测试版的用户应先保留数据、备份后再规划迁移，不能为升级直接卸载。

## 2026-12-17 · 统一执行环境入口（本地，未发布）

- [决策 #52](DECISIONS.md#52-统一执行环境入口2026-12-17) 记录了分组与未来扩展边界。保留此前的本机重试、通知和对话改动。未提交或推送。
- `gradlew.bat test :app:assembleRelease --console=plain`、Debug 和签名预览构建通过。44 组 229 项，221 通过，8 项独立 DSH 实例测试跳过，零失败。WebView 导航脚本已兼容统一入口和旧版路径，`node --check` 通过。
- API 35 只读模拟器验证了新装入口、添加与选择 SSH、切回手机、文件、终端和[设备往返](DSH_REMOTE.md#登录与设备切换2026-12-17)。360 dp 宽、100% 和 200% 字号截图在 `.uitest/environment-final-*`。SSH 使用离线配置，未连真实服务器，未测真机。
- 签名预览 `build/Dalapp-0.0.7-preview-environments.apk`，版本 `0.0.7+preview.environments`，版本码 7，19,109,330 字节。APK 签名验证通过，交付文件与模拟器安装包 SHA-256 均为 `084912CD08D9920E33598282D8D90B1CD0B4BDC0C7ED95CFC9FED11B23E79709`。

## 2026-12-17 · 侧栏 DSH 登录入口（本地，未发布）

- [决策 #51](DECISIONS.md#51-侧栏的-dsh-登录与设备切换2026-12-17) 记录入口与设备状态的关系。沿用先前的本机聊天重试和后台任务改动，未提交或推送。
- `gradlew.bat test :app:assembleRelease --console=plain`、Debug 与预览构建、APK 签名校验通过。44 组 229 项，221 通过，零失败，8 项独立 DSH 实例测试跳过。新增 3 项覆盖无设备、已保存设备及可导入连接。更新 WebView 导航回归脚本兼容新旧入口，`node --check` 通过，未运行完整 DSH 实例回归。
- API 35 只读模拟器上验证 [DSH 入口](DSH_REMOTE.md#登录与设备切换2026-12-17)、未发送本机草稿保留、执行环境和新建对话。360 dp 宽及 200% 字号下检查侧栏和设备列表，截图在 `.uitest/dsh-entry-*`。未测真机。
- 本地签名包 `build/Dalapp-0.0.7-preview-dsh.apk`，版本 `0.0.7+preview.dsh`，版本码 7，19,092,942 字节。模拟器实测包和交付包 SHA-256 都是 `0FA496DE05C0904C704B2C3CAC7AEC3798FFE9FFB159E773B810BF376E06150B`。

## 2026-12-17 · 本机模型重试与设备首次连接（本地，未发布）

- [决策 #50](DECISIONS.md#50-本机模型重试与设备首次连接2026-12-17) 记录自动重试与防重复执行的边界。保留之前的本地改动，未提交或推送。
- `gradlew.bat test :app:assembleRelease --console=plain`、签名预览构建和 `apksigner verify` 通过。JUnit 共 43 组 226 项，218 通过，零失败。8 项 `LiveDshVerificationTest` 需要独立实例，本轮跳过。新增 19 项，包括真实回环 HTTP 请求计数、等待中取消、审批和工具各执行一次、错误分类及远程首次加载策略。
- Android 35 只读模拟器覆盖安装。回环模型先返回 502、再返回 503 并要求等待 6 秒。首次验证遇到空闲连接已关闭，缩短客户端空闲连接保留时间后复测，3 次请求体指纹相同，仅显示 1 条回答。持续 502 共 4 次请求，等待期间停止仅 1 次。工具回执后 504 恢复未增加工具轮数，后台等待后恢复，流内代理 502 自动恢复。额度耗尽或已收到半段正文再遇 503 均只发 1 次，已收到正文保留。[设备首页验证](DSH_REMOTE.md#设备首页自动重连2026-12-17) 使用临时 HTTP 页面。未连接真实模型、真机或实际 DSH 服务。测试记录在 `.uitest/retry-*`。
- 交付 `build/Dalapp-0.0.7-preview-retry.apk`，版本 `0.0.7+preview.retry`，版本码 7，本地签名，19,092,106 字节。设备与交付件的 SHA-256 均为 `477AF6F3F51ACB84CF8872BC70CB2F0105F67B2943B7DD58FD707C8E1A8B293D`。

## 2026-12-17 · 本机导航与设置（本地，未发布）

- [决策 #49](DECISIONS.md#49-本机导航与配置归属2026-12-17) 记录导航层级及服务切换的取舍。沿用前两轮本地改动，未提交或推送，未改远程 DSH 页面。
- `gradlew.bat test :app:assembleRelease --console=plain` 和定制预览包构建通过。40 组 207 项，199 通过，零失败、零错误。未配置 `DSH_VERIFY_URL`，8 项独立 DSH 实例验证跳过。新增设置归属和返回路径 2 项、服务切换 3 项回归。
- Android 35 只读模拟器，360 dp 宽，检查了设备入口、侧栏和工作区返回路径。聊天快捷入口可直达语音设置后回到草稿，设置页打开任务通知再返回时列表位置保留。200% 字号下设置摘要另起一行，绘图表单标签和上一排选项互不遮挡。截图与日志在 `.uitest/navigation-*`。
- 上一版预览包保存了 Tavily 测试密钥及 Gemini 绘图配置。覆盖升级后两项和原会话保留。取消更换保留密钥，确认更换清除密钥，分别改为 Exa、GPT 绘图后冷启动两项独立保留。未发起实际搜索、绘图或语音请求，未测真机。
- 交付 `build/Dalapp-0.0.7-preview-navigation.apk`，本地签名，版本 `0.0.7+preview.navigation`，版本码 7，19,091,222 字节。设备与交付件的 SHA-256 均为 `E82D86D0DBB619F5A0C4E82FF81B5D9887D099895E62C73304FE4D6901D646DF`。仅通过构建参数指定预览标记，手动检查更新已确认不会把 v0.0.7 当作更高版本。

## 2026-12-17 · 聊天与应用精简预览（本地，未发布）

- [决策 #48](DECISIONS.md#48-聊天记录与移动操作精简2026-12-17) 记录工具计数、阅读定位和操作入口的取舍。同步精简了聊天引导、搜索、压缩设置、设备与侧栏、模型、技能、语音、记忆、工作区、SSH 等页面。保留此前未提交的本机后台任务改动，未提交、推送或发布。
- `gradlew.bat test :app:assembleRelease --console=plain`、Debug 和指定版本的 Release 构建通过。JUnit 去重后 39 组 202 项，194 项通过，零失败、零错误。未配置 `DSH_VERIFY_URL`，跳过 8 项独立实例测试。新增并行调用、无配对回执和置底显隐回归，复核失败后重试与跨轮复用编号。
- Android 35 只读模拟器，360 dp 宽。合成对话的 7 步含一次失败，折叠显示 4 轮，能打开失败详情。已核对更多菜单的模型与用量、键盘开关和 200% 字号下五个图标同排。90 段长回复的置底按钮显隐前后列表边界均为 y=238–1446，手滑与点击置底后末段中心均为 y=1387。回环模拟模型流式输出时，翻阅的第 59 段保持 y=343，点箭头后恢复跟随直至第 120 段。截图与日志在 `.uitest/polish-*`，未接线上模型，真机手感及厂商输入法待复核。
- 签名预览包 `build/Dalapp-0.0.7-preview-polish.apk`，版本码 7，19,074,826 字节，SHA-256 `D398F0446D584EBAEF0DC470F4331310D38874147EDF6D392FB10188514DEC56`。在模拟器覆盖 0.0.1 后首次安装时间不变，旧对话和工具记录保留，设备 APK 指纹与交付包相同。已核对压缩阈值同排、设备添加表单、模型服务及 SSH 添加入口。

## 2026-12-17 · 本机后台任务（本地开发，未发布）

- 已从远端快进同步到 `b954b32`，包含 v0.0.7 及发布核验记录。本轮按现有待办接入本机前台任务，状态与生命周期边界见[决策 #47](DECISIONS.md#47-本机任务的前台服务与状态归属2026-12-17)。改动未提交、未推送，版本号未变。
- `gradlew.bat test :app:assembleRelease --console=plain` 通过，Debug 构建通过。合并报告 38 组 198 项，190 项通过，零失败、零错误；未配置 `DSH_VERIFY_URL`，8 项独立实例验证跳过。远程通知脚本 3 项测试及 `git diff --check` 通过。
- 新增 7 项 Android 35 服务回归：前台启动前不提交请求、通知返回来源会话、通知停止与收尾、审批时释放唤醒锁、前后任务交接、系统超时与通知权限关闭、启动失败和无任务重启。现有设备存储测试改用 Android 35 环境，避免普通 JVM 的 SDK 0 让 DataStore 在 Windows 使用不支持替换已有文件的旧分支；未改设备存储业务实现。
- Android 35 只读模拟器接本地模拟模型：通知权限关闭仍可回桌面完成；用清空任务栈的方式强制销毁并重建 Activity，进程不变，回复继续流式输出；锁屏期间继续推进，最终 120 段完整落库。通知可回原会话，直接停止时保存 7 段与停止提示，随后服务和唤醒锁均退出；下一轮正常发出。等待审批时不持有唤醒锁，通知可返回并拒绝，模型收到真实拒绝结果。
- 生成中强制停止后重开，恢复 5 段已落盘正文与一条中断提示；数据库中该问题只有一条，运行中标记清空，模拟服务只收到一次请求。无自动重发。未连接线上模型，厂商后台限制和真实手机锁屏仍待真机验证。测试证据与日志在 `.uitest/background-*`（不入库），未操作对照项目。

## 2026-12-17 · [v0.0.7 正式发布](https://github.com/Hhhhenrry-HA/Dalapp/releases/tag/v0.0.7)

- 已按主人授权提交并推送本轮全部预览功能。正式标签指向 `c7c2621`，[GitHub Actions](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/49953913281) 测试、签名构建和发布通过，中文正文与[发布说明](../releases/v0.0.7.md)一致。首次云端运行在 Robolectric 下载运行库时发生 HTTP 错误；补充失败报告留存后重试通过，没有跳过失败测试或修改业务实现。本地全量测试与签名构建、3 项远程通知脚本测试也通过。
- 已从 GitHub 下载 `dalapp-v0.0.7.apk`：版本名 0.0.7、版本码 7，19,087,294 字节，SHA-256 `24E92635419EB33F759E6F53096A0C6E852E64B075F58ACD720DD9EE4701A76C`，与附件元数据一致。签名验证通过，证书与此前预览和正式版一致。已确认 latest 指向本版及 APK 直接下载地址。正式云端附件未另跑模拟器；覆盖升级与草稿保留沿用下方同实现签名预览包的实测记录。

## 2026-12-17 · 本机技能与输入区预览

- 技能生成、更新、编辑和初始文档的升级策略见[决策 #45](DECISIONS.md#45-本机技能生成与输入区2026-12-17)。在本机聊天点「+ → 技能」即可查看生成指南与 VPS 教程。压缩设置入口已移到输入框下方的用量环。
- `gradlew.bat test :app:assembleRelease --console=plain`、Debug 和指定版本的 Release 构建通过。37 组共 191 项，183 项通过，零失败、零错误。未配置 `DSH_VERIFY_URL`，8 项独立实例验证跳过。技能回归覆盖旧包样本迁移、改名冲突、删除后重启、过期更新、异常参数与完全权限下逐次确认。
- API 35 只读模拟器实测旧示例替换、教程预览、修改名称和标识、重启恢复。接回环模拟模型验证追加现有草稿、拒绝和允许保存、生成后默认关闭、启用后读取、聊天更新后保留标识与开关。完全权限下可收起、重开并拒绝确认。另查模型与思考强度菜单、权限切换、用量、系统附件选择、语音设置、360 dp 宽和 200% 字号下键盘布局。已走到「我的设备 → 添加设备 → 保存并连接」，未在公网 VPS 执行部署或调用线上模型。
- 签名预览包 `build/Dalapp-0.0.7-preview-skills.apk`，版本码 7，19,087,322 字节，SHA-256 `93C9C376FF071E0B856FDCE66089A975834E3C2859086E35A991BBCFA83C377E`。与压缩预览包签名一致，覆盖安装前后首次安装时间不变。重启后保留未发草稿，两个初始技能和教程预览均可用，设备 APK 与交付文件指纹相同。未修改对照项目，未提交、推送或发布。

## 2026-12-17 · 小白助手压缩对照预览

- 对照 LittleWhiteBox 1.19.1 本机聊天压缩。预算、回放、模型选择和存储边界见[决策 #44](DECISIONS.md#44-本机上下文压缩2026-12-17)。从输入框上方的用量百分比进入设置。未修改参考工程，未提交、推送或发布。
- `gradlew.bat test :app:assembleRelease --console=plain` 通过。36 组 185 项中 177 项通过，零失败、零错误。未配置 `DSH_VERIFY_URL`，8 项独立 DSH 实例测试跳过。压缩测试覆盖工具续跑、分块与响应校验、重复调用编号、签名回放、取消、无收益跳过、编辑分支、重答与过期摘要。
- API 35 只读模拟器通过 Debug 数据库 4 → 7 升级，四条原文长度与角色保持一致。接回环模拟服务实测模型选择、取消、手动压缩、展开与重启续聊。测试会话的手动压缩估算由 4,872 降到 1,642，最近一轮仍在主请求中。另一例在 10,000 输入上限下用独立模型分三次折叠，估算由 13,343 降到 1,627，随后收到回复。待发草稿未进入摘要请求。无效提交和模型删除都保留草稿，删除后未向其他模型发请求。未调用线上模型评估摘要质量。
- 签名预览包 `build/Dalapp-0.0.7-preview-compaction.apk`，版本码 7，19,046,724 字节，SHA-256 `AE22D4FD938F075322E425BD2260E32C44A8AACC885A1C93A9D19B5D67063F4C`。与上一份预览包签名相同。API 35 模拟器覆盖安装后首次安装时间不变，强停重启后草稿依然存在，设备上的 APK 与交付文件指纹相同。另在 840 × 1580 的 Debug 模拟环境点「更改模型」并选回「跟随聊天模型」，原草稿发送成功并收到回复。

## 2026-12-17 · 六项功能本地预览

- 实现了应用内听写与朗读、上下文占用与自动压缩、任务计划、任务通知、文件交付和最新一问原地重答。数据归属见[决策 #43](DECISIONS.md#43-本机对话与文件交付2026-12-17)。改动留在本机，未提交、推送或发布。
- `gradlew.bat test :app:assembleRelease --console=plain`、Debug 和指定版本的 Release 构建均通过。另在隔离 DSH 实例上补跑协议测试。合并 JUnit 报告为 34 组 163 项，含 8 项 DSH 实测，零失败、错误和跳过。远程事件脚本 3 项 Node 测试及 `git diff --check` 通过。
- API 35 只读模拟器上的 Debug 包接入回环模拟服务，实测录音授权、取消后草稿不变、确认时只发一份 WAV、识别文字追加到草稿、重启恢复、播放暂停与继续、停止和清除语音配置。未接入真实语音服务，真机收音效果和音色质量待验证。
- 同一测试环境实测计划展开、审批与完成提醒、点击通知返回、工作区文件预览、分享选择器和系统另存。保存后的文件与原始内容 SHA-256 一致。重答后会话数不变，重启后仍能查看旧答。占用达到 85% 后，下一问发出前创建了一条检查点，摘要请求不含草稿。历史中段变化后拒绝过期摘要另有存储回归测试。[远程 WebView 实测与限制](DSH_REMOTE.md#任务提醒与文件交付2026-12-17)。
- 本地签名预览包 `build/Dalapp-0.0.7-preview.apk`，版本码 7，18,980,916 字节，SHA-256 `18ED030B74C7101B390A54892183157BDDE67905B06C5F5E06D055825859F729`。证书与 v0.0.6 相同。API 35 模拟器从正式版 v0.0.6 覆盖安装，首次安装时间不变，原提问、重试入口和未发送草稿保留，强停重启后复核通过。设备上的 APK 与交付文件指纹相同。

## 2026-12-16 · [v0.0.6 正式发布](https://github.com/Hhhhenrry-HA/Dalapp/releases/tag/v0.0.6)

- 发布提交 `06ec7d3`，[GitHub Actions](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/49821745728) 测试、签名构建和发布通过。已核对最新正式版接口、中文更新说明和 APK 下载地址。本版包含下方的本机工具摘要、聊天恢复与 DSH 设备体验改进，以下预览包记录保留作验收历史。
- 从 GitHub 下载 `dalapp-v0.0.6.apk`，版本码 6，18,698,401 字节，SHA-256 `8706497639ED38C1BB51C05A6A8461B25E77190DEE567A364B33514140A4895B`，与发布附件指纹一致。签名证书与 v0.0.5 相同。
- API 35 只读模拟器实测 GitHub v0.0.5 → v0.0.6 覆盖安装。首次安装时间不变，旧标题、提问、重试和修改入口可见。可进入设备列表并返回，强停重启后未发送的草稿仍在输入框。已安装 APK 指纹与 GitHub 附件一致。

## 2026-12-16 · 本机工具记录折叠

- 按[决策 #41](DECISIONS.md#41-本机工具执行摘要2026-12-16)更新本机聊天。API 35 模拟器通过隔离的模拟模型，按查看记忆列表、浏览工作区、读取记忆、写入记忆、再次查看记忆的顺序实际执行五次调用。四批复用了同一个工具编号，写入经允许一次后只执行一次，最终自动收成一条摘要。点开能逐步查看路径、内容、回执和原始数据。
- 已验证拒绝写入不生成文件，后续成功不掩盖先前失败。360 dp、深色和 200% 字号复核展开与详情。将旧阅读位置指向第三步，重启后回到摘要，21 条消息的正文、工具参数和状态未改写。
- `gradlew.bat test :app:assembleRelease --console=plain` 及隔离 DSH 实测通过。合并 JUnit 报告共 25 组、136 个不同用例，含 5 个新增本机工具展示用例和 8 个 DSH 实测用例，零失败、错误或跳过。
- 当前签名预览包 `build/Dalapp-0.0.5-preview-Tools.apk`，版本码 5，SHA-256 `0D970ABF8ECB6E129D9D1AD44242CE4B210675C075314C8EB261893D9B40CE65`。已覆盖上一份 UX 预览包，首次安装时间、旧标题、提问、重试入口与未发送草稿保留。已安装 APK 指纹与交付文件一致。未推送或发布。

## 2026-12-16 · 移动端七项体验回归与本地预览

- **内容保护和任务连续性**按[决策 #37](DECISIONS.md#37-本机恢复与内容保护2026-12-16)实现。API 35 模拟器验证 Room 4 → 5、5,120 字符草稿重启前后逐字一致、附件跟随会话、移除两份附件后立即发送不夹带附件、翻阅位置恢复、锁屏返回、进程中断后只保留一份回复片段和提示。审批中断未自动执行，撤回完全权限后重新询问，拒绝后未写文件。
- **首次使用、阅读和输入**用全新 Android 用户从欢迎页进入本机设置，获取并选择长模型名，点建议仅填入，主动发送后收到第一条回复。旧问题取消修改、继续编辑、模拟分支写入失败后保留原文和修改均通过。消息和对话删除撤销、工作区文件和记忆撤销、退出取消删除、超时后实际删除、同名创建和外部改写冲突均已验证。
- **异常恢复**验证丢失响应、流式截断、服务不可用、停止后继续发送。补充了半行 SSE 停止及 503 携带 `Retry-After: 0` 的回归。修正后服务只收到一次 POST。远程配对、断线、同一审批在电脑处理后手机同步、设备切换和文件发送见[设备页恢复](DSH_REMOTE.md#设备页恢复2026-12-16)。
- **视觉和动效**采用共享页面宽度、触控按钮、开关行、可滚动弹窗与 Material 3 Expressive 主题。模拟器复核本机 360 dp 手机、700 dp 折叠宽度、960 dp 平板和 800×360 横屏，含深色、两倍字号和软键盘，切换后输入保留。设置子页和工作区可正常返回。
- **验证与交付** `gradlew.bat test :app:assembleRelease --console=plain` 通过。另用隔离宿主运行 8 个 DSH 协议测试，合并 JUnit 报告共 24 组、131 个不同用例，无失败、错误或跳过。远程同名会话、深色大字和审批触控结果见[设备页恢复](DSH_REMOTE.md#设备页恢复2026-12-16)。
- 本地签名包 `build/Dalapp-0.0.5-preview-UX.apk`，版本码 5，SHA-256 `EFE348ADB088603D730AA3B5AA2ADC9B7CB5DA388A169971FAD6D7114BE7A96E`。与 GitHub v0.0.5 签名一致。API 35 只读模拟器从 0.0.1 升级至 GitHub v0.0.5，再覆盖安装 0.0.5-preview，首次安装时间不变。旧标题和原提问保留，历史错误显示重试入口，打开设备列表后能返回。预览包强停重启后未发送的草稿仍在输入框。未推送或发布。
- 真机复核保留给实际厂商后台策略、输入法候选交互、真实无线网络切换与触控绘制流畅度。本文以下同日条目为较早轮次的记录。

## 2026-12-16 · 本机聊天体验与设备恢复

- [决策 #36](DECISIONS.md#36-本机聊天的历史草稿与运行归属2026-12-16)。首屏提供连接电脑和配置本机模型两条路径，建议只填入输入框。侧栏分开打开与管理，支持置顶、重命名和删除确认。消息可长按，编辑和重答保留原对话，失败后可查看详情、修改提问或确认重试。
- Android API 35 模拟器使用本地测试服务复核。60 条原消息在重答后全部保留，分支继承前 39 条。切换聊天不停止生成，完整回复只写回来源会话。翻阅时第 46 条在生成结束前后均位于 y=317，未读提示可直达末尾，置顶后只留置底。验证取消删除消息和对话、多附件随草稿切换、待审批切走再返回、360 dp 宽与两倍字体下输入及拒绝操作可达。
- 复现并修复多轮复用工具编号导致历史记录变为待审批的问题。第三轮申请时前两轮仍显示已拒绝。存储测试覆盖按轮删除、共享附件最后引用、翻译写入及首问事务回滚。全量 `test`、Debug、Release 构建通过。未推送。
- API 35 模拟器从已存的 GitHub v0.0.5 发布包覆盖安装本地 0.0.5-preview。版本码均为 5，签名相同，应用 ID 和首次安装时间保持不变。旧会话重新打开，旧网络错误可重试、修改提问和查看详情。仅本地预览，未发布。
- [设备页恢复](DSH_REMOTE.md#设备页恢复2026-12-16)已在模拟器验证。真实手机的家庭网络 DSH 登录、SSH 主机、锁屏与第三方输入法仍需真机验证。

## 2026-12-16 · 浮动跳转与内网设备

- [决策 #35](DECISIONS.md#35-消息滚动与局域网连接2026-12-16)。API 35 模拟器验证 60 条消息置顶、置底、接近末尾隐藏、末条 90 段时跳到最后一段。[正式版内网请求验证](DSH_REMOTE.md#局域网直连)。Debug、全量 test 和 Release 构建通过。未实测持续生成期间翻阅，未推送。

## 2026-12-16 · 本机聊天和插件状态检查

- [决策 #34](DECISIONS.md#34-本机聊天与当前工作区2026-12-16)。API 35 只读模拟器用 40 条离线消息复现底部遮挡。修复后 1080×2400、780×1700 点末条自动上移 115、252 px，一行和两行操作均完整显示。复核收起、工具菜单返回、本机工作区导航。全量 test 和 Release 构建通过，未推送。
- [清单兼容](DSH_REMOTE.md#插件清单参数2026-12-16)已按两版接口修正。未连接实际 VPS 或 SSH 主机，真机动画流畅度待验证。

## 2026-12-16 · [v0.0.5 正式发布](https://github.com/Hhhhenrry-HA/Dalapp/releases/tag/v0.0.5)

- `05e220b` 已推送，见[决策 #33](DECISIONS.md#33-远程设备进入正式版2026-12-16)。全量 test、Release 构建及 GitHub Actions 通过。下载发布包核对 SHA-256、版本码 5 和签名，与 v0.0.4 同证书。旧记录中关于本机仅测试签名的说明已过时。
- Android 35 只读模拟器用线上 v0.0.4 覆盖升级到本地签名 v0.0.5，原会话保留，侧栏可进设备列表与添加页，拒绝调试回环 HTTP。未在真机复核切网、锁屏和第三方输入法。

## 2026-12-16 · 卡顿归因与小白盒对照

同机对照小白盒，并对 DSH 做主线程归因（[记录](DSH_REMOTE.md#dsh-主线程归因2026-12-16)）。工具执行期卡顿主要来自官方聊天视口的滚动几何读取与整页布局；插件替换工具行无法解决。未改产品代码。

## 2026-12-16 · 屏幕外回复渲染

完成[工具型会话对照](DSH_REMOTE.md#屏幕外回复渲染对照2026-12-16)，保留现有产品样式。

## 2026-12-16 · 手机性能第二轮

- 修复第一轮引入的远程发送丢失：提前收起键盘的范围缩回加号与调节，发送不再在 click 到达前被移走。查清 ANR 来自模拟器软件渲染；剩余卡顿主要在官方提交、投影和长历史渲染。见[第二轮记录](DSH_REMOTE.md#android-远程交互性能回归)。全量 test 与 Release 构建通过。未推送，未发包。

## 2026-12-15 · 手机性能第一轮

- 远程 Debug 已按[决策 #32](DECISIONS.md#32-远程页面先减少本机等待不另造第二条消息链路2026-12-15)处理轻触、IME 高度、发送状态和短时切回。见[延迟基线、复测及 ANR 记录](DSH_REMOTE.md#android-远程交互性能回归)。无插件的 `--layout --landscape-ime --files`、Debug 构建、全量 test、Release 构建通过。未推送，未发包。后续优先真机绘制和长会话；不以模拟器中位数代表 VPS 的真实体验。

## 2026-12-15 · 手机聊天工具和软键盘

- [决策 #31](DECISIONS.md#31-手指选择操作时不进入打字状态2026-12-15)。Android API 35 只读模拟器、WebView 124.0.6367.219、LatinIME、官方 DSH 0.3.0-rc.1 临时实例，旧包复现加号弹键盘。新包 `--regression --layout --landscape-ime --files` 通过：本机草稿→工具→模型→返回；远程空白和输入中点加号、返回、点回继续输入、模型菜单、工作区手势返回、360/700/960 dp 与 800×360 横屏、系统双文件选择返回不弹键盘且仅发送一次，核对两份附件哈希。
- Debug、全项目 test、Release 构建通过；未分发。待真机验证中文候选、第三方键盘、读屏和不同 WebView 版本。

## 2026-12-15 · Dalapp 服务覆盖升级

- [服务与可选功能](DSH_REMOTE.md#首次连接与增强功能) 已取代单次推荐引导。Android 35 只读模拟器、回环分发目录、临时官方 DSH 0.3.0-rc.1：用上一版 Debug 跳过后原地覆盖升级，保留登录，授权前无写入，确认后四项启用、两项可选未安装，冷启不再弹，远程明确停用工作区再重连仍停用，原会话消息数不变。单独用隔离版本样本验证了官方 RPC 归档替换，未发布样本。
- Debug 编译、全项目 test 和 Release 构建通过，两版 Debug 签名一致。未发布 APK 或变更公网目录。手机公网环境及网络中断恢复尚待复测。

## 2026-12-15 · 远程设备增强功能体验版

- Debug 已接入[首次连接与增强功能](DSH_REMOTE.md#首次连接与增强功能)。官方 DSH 0.3.0-rc.1 隔离环境与 Android 35 模拟器验证了首次连接、跳过后冷启动、从菜单装入两项推荐插件、停用、启用、卸载、重新检查、只补装工作区、返回对话。服务端核对了插件版本与启用状态，原会话消息数量未变。
- `:app:assembleDebug`、`test :app:assembleRelease` 和 Debug APK 签名校验通过。Release 保留既有原生协议入口。已发布插件目录（分发提交 `7069931`）并验证六包匿名下载及哈希、临时官方 DSH 公网安装两个推荐项、Debug APK 内置地址。未发布新版 APK，公网手机端全流程和服务中断恢复待复测。

## 2026-12-15 · 输入栏与工作区返回修订

两种模式默认显示一行输入栏，远程系统返回不再切回本机。见 [决策 #27](DECISIONS.md#27-手机输入栏按需展开系统返回不切设备2026-12-15) 与 [Android 实测](DSH_REMOTE.md#android-体验版与尺寸验证)。

## 2026-12-15 · 移动体验版

- 交付 Debug。共用应用主题，远程基础布局随包携带。本机输入区按可用高度和宽度重排，正文上限 760 dp，矮屏首次使用直接展示配置模型入口。模拟器检查了本机四档宽度和横屏引导。
- [如何上手与远程验证结果](DSH_REMOTE.md#android-体验版与尺寸验证)涵盖有、无插件和深浅色路径。未推送、未部署。

## 分支与提交

- `main` 已同步到 `origin/main` 的 `b954b32`；本轮工作区改动见本文顶部，尚未提交。推送到 `main` 会自动发布，需主人同意（见 AGENTS.md）。
- Metro 已在真机上验证能启动、能聊天，`spike/metro` 已快进合并进 `main` 并删除。
- 当前数据库版本 7，已随 v0.0.7 发布；本轮没有新增数据库迁移。
- 协议层改动只用模拟响应测过，没连真实官方接口或中转验证。

## 已修复，待真机复测：「切换模型清空聊天记录」

- **现象（主人真机）**：聊一句 → 去模型页切模型 → 回来后聊天记录没了；侧栏也找不到原会话。
- **原因**：`ConversationDao.upsert` 用的是 `INSERT OR REPLACE`。SQLite 的 REPLACE 是「先删旧行、再插新行」，删旧行触发 `messages` 的 `ON DELETE CASCADE`，该会话的消息全被删光。任何更新会话的操作（切模型、改思考强度、改审批模式、置顶、改名、首条消息改标题）都会触发。
- 这个问题从提交 `08502a6`（Milestone 1）起就存在，不是 Metro 引入的。供应商表 `upsertProfile` 同样问题：会级联删掉 `provider_models`，但目前所有调用方都会重写模型，所以暂未表现出来。
- **已丢失的数据无法恢复**：消息行已从数据库删除，原会话行仍在。
- **修复**：两处改为 Room `@Upsert`（`INSERT … ON CONFLICT DO UPDATE`，不删旧行）。其余 `REPLACE` 的表没有子表，不受影响。
- **回归测试**：`core/data/src/test/.../ParentUpdateKeepsChildrenTest.kt`，Robolectric + 内存 Room，验证更新会话保留消息、更新供应商保留模型。首次运行需下载约 210 MB 的 Robolectric Android 运行库。
- **验证**：旧代码下 2 个回归测试都失败（更新会话后消息从 2 条变 0 条，更新供应商后模型从 1 个变 0 个）；修复后通过。全量 70 个测试通过，release 打包通过。

## 输入栏模型/强度/权限改版（待真机确认）

- **问题（主人截图）**：模型胶囊和强度胶囊并排横滑，强度被挤到看不见；点哪个都打开同一个底部大弹窗，模型和强度混在一起；权限按钮一点就直接切换，看不出现在是哪种、切了会怎样。
- **改成**：
  - 模型和强度合成一颗胶囊「🧠 模型名 · 强度」，模型名太长就省略，强度始终可见；不再横滑。
  - 支持思考的模型：点胶囊弹出小浮层，上面滑条调强度（松手生效、浮层不关），下面一行「切换模型 ›」进模型列表。不支持思考的模型：点胶囊直接进模型列表。
  - 模型列表底部弹窗只负责选模型，强度部分删掉。
  - 权限按钮点开下拉菜单，两项各写清后果，当前项打勾；「完全权限」时按钮底色高亮。
- 只改了 `ChatScreen.kt` 的输入栏，ViewModel 与数据没动。
## 界面自测（模拟器）

- 当时使用 Android 35 Google APIs（x86_64）模拟器，无窗口冷启动约 30 秒。
- 安装：`adb install -r app\build\outputs\apk\release\app-release.apk`。
- 操作：`. tools\ui.ps1` 后用 `Ui`（列出元素和坐标）、`Tap '文字'`、`TapXY x y`、`TypeText`（仅 ASCII）、`Key 4`（返回）、`Swipe`、`Shot 名字`（截图存 `.uitest/`，不入库）。
- 局限：不能输入中文；不能测真实模型回复（模拟器里没配真实密钥）。可用假模型：`node tools\dsh-verify\mock-llm.mjs` + `adb reverse tcp:47900 tcp:47900`，在模拟器里加「OpenAI 兼容」供应商，地址 `http://127.0.0.1:47900/v1`，任意密钥；消息含 `RUN_TOOL` 会触发 shell 工具审批。

### 2026-12-12 自测结果

- 输入栏：长模型名被省略，强度始终可见；浮层滑条拖到「低」后松手生效、浮层不关、胶囊同步；「切换模型」进列表；切到不支持思考的模型后胶囊不显示强度；权限菜单两项带说明、当前项打勾，切到完全权限后按钮高亮并有提示。
- 数据：发一条消息 → 在对话里切模型 → 消息仍在；杀进程重开 → 侧栏有该对话、记录仍在。
- 已修：开关行整行可点（模型能力、设置页、备份「包含密钥」），点文字即切换。
- 已修：冷启动后打开侧栏必弹键盘（3/3 复现，原因是抽屉打开时焦点落到搜索输入框）。侧栏改为「搜索聊天记录」入口，进搜索页才聚焦；搜索页同时匹配对话标题和消息内容。修后 0/3。
- 手感：主题换成 ``MaterialExpressiveTheme`` + ``MotionScheme.expressive()``（弹簧动效）；开启系统预测性返回；强度滑条每跨一档轻震；侧栏对话列表增删/置顶有位移动画。

## 远程模式技术验证：完成（2026-12-12）

- 7 项全部实测通过，结果、接口、协议要点见 [DSH_REMOTE.md](DSH_REMOTE.md) 第 3 节；决定见 DECISIONS #11、#12。
- 新增模块 `dsh-client`（纯 Kotlin）：`DshHttp`（登录、RPC）、`DshMux`（WebSocket 多路复用）；会话与审批封装后来拆为 `DshRpc` / `DshLink`（DECISIONS #15）。离线协议测试随 `gradlew test` 运行；7 个真实实例测试默认跳过。
- 测试实例：`tools/dsh-verify/start-dsh.ps1` + 假模型 `tools/dsh-verify/mock-llm.mjs`；使用独立测试数据目录。

## 架构迁移（第 1–3 步）：完成（2026-12-12，本地提交未推送）

- 第一阶段（4 个提交）：`bf7b169` 拆 `agent-core`；`ebe5b6e` 设计系统模块；`53b3060` Navigation 3；`13d2d7e` 拆 ViewModel（切法见 DECISIONS #13）。
- 第二阶段（`cbf98a0`）：建 6 个独立功能模块（`:feature:chat`、`:feature:providers`、`:feature:memory`、`:feature:extensions`、`:feature:environment`、`:feature:settings`），只依赖 `:core:data` 与 `:core:designsystem`；拆分两个合并页面文件；公共 UI 组件进 `:core:designsystem`，`MediaServices` 进 `:core:data`；`:app` 只剩组装、外壳与更新（见 DECISIONS #14、ARCHITECTURE）。
- 测试：88 个全过（7 个真实 DSH 实例测试默认跳过），release 打包通过。
- 模拟器全流程自测通过（行为与改版前一致）：逐级返回、侧栏先关、子页面禁用侧栏手势；加供应商并拉取模型、流式回复、工具审批卡片与拒绝、搜索跳转到消息、侧栏对话列表、设置总页摘要、全部 9 个设置子页逐一打开、切主题、终端执行命令、工作区新建文件并引用到聊天。
- 一处细节变化：终端改由自己的 ViewModel 管，切换执行环境时自动断开（原来是选环境的函数顺手断开），效果相同。
- 顺带记录一个原有小现象（未改动，保持迁移行为不变）：聊天页软键盘展开时直接打开侧栏，软键盘不会自动收起，会遮住侧栏底部的「执行环境」和「设置」，后续可单独立项在打开抽屉时收起键盘。

## 远程模式第一版：完成（2026-12-12，本地未提交、未推送）

- 设计与边界见 [DSH_REMOTE.md](DSH_REMOTE.md) 第 1 节「已实现」、DECISIONS #15。
- 测试：全量单元测试通过（`gradlew test`，真实 DSH 实例测试默认跳过），debug / release 打包均通过。真实 DSH 实例测试（8 项，含模型列表与历史翻页）在 0.2.20（桌面版自带）和 0.3.0-alpha.1 上均 8/8 通过。
- 模拟器全流程（debug 包，连本机 DSH 0.3.0-alpha.1 + 假模型）：粘贴登录地址起名连接 → 自动切到远程；侧栏显示远程会话列表；打开旧会话看历史；新建会话发消息看流式回复；回复中切到别的会话再切回，回复已完成（切走没停止）；点停止显示「已停止」；工具审批卡片允许后工具完成并继续；提问卡片选答案提交后继续；杀进程重开回到上次远程会话；回复中关 Wi-Fi 显示「正在重连」，恢复后回复补全、停止按钮正确消失；模型选择列出远程模型；切回本机侧栏恢复本机对话与执行环境卡片。
- 自测中发现并已修：① 重连后「停止」按钮残留（断线期间的状态变化不补发，见 DSH_REMOTE）；② 审批/提问卡片收起后列表没贴底，改为只由用户滑动决定是否跟随最新内容。
- 未在真机上试；未测「远程多台之间切换」和「登录失效后重新登录」的界面路径（逻辑走同一入口）。

## 蓝图定稿（2026-12-13）

- 长期产品定位、唯一技术路线（本机 Kotlin Agent + Compose UI，远程复用官方 DSH Web + Dalapp Mobile UI 插件 + Android 原生外壳）与 Phase 0–4 路线图已写入 [BLUEPRINT.md](BLUEPRINT.md)，决定记入 [DECISIONS.md](DECISIONS.md) #16。
- 现有远程模式第一版（`:feature:remote`、`:dsh-client`）代码未动，暂保留作对照与后续复用参考。

## Phase 0 验证记录（2026-12-13）

官方 DSH 0.3.0-rc.1、独立临时 DSH_HOME、本地模拟模型，未改官方核心和真实会话。复测入口：在移动插件仓库构建后运行 `node tests/integration/revision-probe.mjs <次数>`。

- 默认 JSONL：同会话重答与编辑 1,000 次，单日志 11,867,516 字节。冷启动后续聊只带保留的前文和最新版，未混入旧版。短文本测试，不代表大历史性能。
- SQLite：设置 `$env:REGEN_SQLITE='1'` 后运行 20 次，冷启动续聊上下文正确。停机只读核对 `sessions / segments / events` 为 `1 / 1 / 217`。仅验证新增会话，不切换生产存储，不推断历史迁移或分支共享已通过。
- 浏览器桌面与触屏视口同步、展开旧版、过期请求和重复提交保护已测。模型拒绝时能查看旧回答，不会自动恢复旧上下文。仅最近一轮单条纯文本；测试会话已手动命名，未验证自动标题调用次数。不能代替 Android 真机验收。

## 已完成的前置事项（2026-12-12）

- [x] 主人真机确认新输入栏、切换模型不清空记录、架构迁移日常回归，未发现问题。
- [x] 远程模式第一版接入 UI，暂保留作对照。

## Phase 1 · Android 承载验证

[移动交互规范 v1](MOBILE_UX.md) · [决策 #17](DECISIONS.md)。验证入口仅在 Debug 包；正式版导航与旧原生实现未变。

### 2026-12-13 · 模拟器证据

Android 35 只读模拟器、WebView 124.0.6367.219、官方 DSH 0.3.0-rc.1、临时 DSH_HOME 与本地模拟模型。入口 `adb shell am start -n com.henry.dalapp.debug/com.henry.dalapp.RemoteWebCheckActivity`。在安装调试包的全新只读模拟器上，设置 `ADB` 为 adb 路径，运行 `node tools/dsh-verify/webview-fixture.mjs <官方 bin.js 路径> <emulator-序号>`；脚本创建旧会话并在英文登录页提交临时登录表单，之后手动操作、宿主核对。只在模拟器使用此脚本。

- [x] 设备列表、未登录页、返回设备列表、首次加载失败后手动重试。登录后页面一度白屏，根元素高度为 0；WebView 明确使用 MATCH_PARENT 后，未注入页面样式即可正常显示。
- [x] 官方表单登录后打开 `MobileFixture`，读到手机登录前的 `BEFORE_PHONE` 问答；软键盘弹起时可发送并观察增量输出。宿主最终只有一个会话、9 轮、10 步。
- [x] 工具审批点拒绝，测试文件未创建，回到原会话继续回答。系统选择器取消无发送；再次选择合成文本并发送，原会话收到 `file+PHONE_FILE`。
- [x] 后台和熄屏期间宿主完成任务。流式第 12 段强停调试包，重新进入并**手动选回设备**后，官方页面恢复原会话并显示第 40 段；宿主未收到重复输入。
- [x] 仅模拟浏览器离线未中断已有流，未据此判定通过。实际断开模拟器测试通道后页面停在第 9 段，宿主独立完成，恢复映射后页面自动补齐至第 40 段并恢复发送按钮。非真实 Wi-Fi / 蜂窝切换。
- [x] `:app:assembleDebug test :app:assembleRelease` 通过。

### 2026-12-14 · 真机验证包

- [x] Debug 包 `com.henry.dalapp.debug` 与正式版并存。模拟器已验证长按「Dalapp 测试」→「远程验证」→ 设备列表；非回环 HTTP 地址被拒绝，测试宿主不可达时显示重连。已复跑 Debug、全量测试和 Release 构建并校验 Debug APK 签名。Release 清单不含验证 Activity。
- 旧验证包未保存临时地址，升级后按下方新版设备列表添加一次。
- [x] 修复旧验证包拒绝启动链接的问题，见 [决策 #18](DECISIONS.md)。3 项合成链接单测通过，覆盖首次加载、重试、纯根地址和非法输入。全量测试、Release / Debug 构建和 Debug APK 签名校验通过。
- 主人报告：已在 Android 真机使用腾讯云 DSH 的带 token HTTPS 启动链接首次进入官方页面，简短试用没发现问题。只确认首次登录，不据此认定原会话、流式聊天或其他真机验收项通过；勾选见 [Phase 1 清单](BLUEPRINT.md#phase-1打通最小闭环android-真机验证)。

### 新版设备列表

2026-12-14 · [统一主入口决策 #21](DECISIONS.md)。普通图标默认进入本机或恢复上次设备。本机侧栏点「本机 · 切换设备」，远程页点顶部设备名，均打开「我的设备」。旧版「远程会话」桌面入口仍可用。远程根页按返回切回本机，直接回桌面则保留远程选择。

- [x] Android 35 模拟器上复现旧版主图标显示本机、单独入口显示 MyVPS。直接覆盖安装后，从普通图标找到同一条 MyVPS，离线也能返回本机。本机冷启动、旧快捷方式、从本机侧栏重登隔离官方服务、远程返回本机再进保留 KeepDraft、强停后用普通图标恢复 MobileFixture 均已验证。新旧 APK 签名一致，全量测试和 Release 构建通过。待用户真机复核，未操作线上 VPS。

- [x] Android 35 只读模拟器、官方 DSH 0.3.0-rc.1、独立测试网关和模拟模型。完整链接首次成功登录，401 后可重登。ADB 快速逐字模拟输入曾将 73 字符截为 55 个，分段核对长度后通过。另实测剪贴板粘贴域名、重复添加去重、重命名、取消和确认移除、固定及点击桌面入口。
- [x] 系统返回收起网页侧栏。在 MobileFixture 输入 DraftCheck 后依次收键盘、返回列表，点继续仍在原会话且草稿保留。停在会话页强停再开自动回到原设备和原会话。断开专用转发冷启动后有错误提示，恢复通道点重连重新打开原会话。
- [x] 全量测试、Debug 和 Release 构建、签名与清单检查通过。未在用户真机复验新版，未测多台真实主机、不同桌面、系统大字体及网页所有弹层。

- [x] 2026-12-14 自动回归通过。使用未安装调试包的只读 `dalapp_test`，设置 `ADB` 和上一版设备列表 APK 的 `DALAPP_PREVIOUS_APK` 路径，构建当前 Debug 后运行 `node tools/dsh-verify/webview-fixture.mjs <官方 bin.js 路径> emulator-5554 --regression`。自动完成旧版添加、登录、覆盖升级、从普通入口恢复、远程草稿返回本机再切回、强停后恢复原会话。独立官方宿主仍只有一条预置用户消息。后续由开发端执行常规回归，真机特有项集中验收。

### 2026-12-15 · 远程可靠性

- [x] 修复 Debug WebView 拦截配对页、配对后立即强停丢失登录和多选附件丢失。浏览器与 Android 模拟器配对通过，双端审批、断线补齐、多文件连续回归通过。环境、运行命令与断言见 [官方 Web 隔离回归](DSH_REMOTE.md#官方-web-隔离回归2026-12-15)。全量测试、Debug 和 Release 构建通过。未部署。

## Phase 2 · 移动插件

[移动操作与面板决策 #22、阅读与编辑区决策 #23](DECISIONS.md#22-移动消息操作与面板2026-12-14)。`@hhhhenrry/dsh-plugin-dalapp-mobile` 0.1.0-alpha.3 仅在窄屏启用，沿用官方 DSH 0.3.0-rc.1。未部署到腾讯云。

- [x] 插件构建、类型检查、24 项测试及五插件同装、重启、移除通过。独立压缩包解开后，`tests/integration/mobile-ui.mjs` 在隔离宿主通过。设置 `DALAPP_MOBILE_PLUGIN` 可直接指定解包目录。
- [x] 触屏浏览器验证发送、字号往返、48px 操作区、用户与回复长按选字、滑动取消、复制上一轮回复、打开抽屉、切换模型保留草稿。360、839、840、1280px 断点和展开菜单时转为宽屏通过。独立样式测试还验证双会话高亮、长标题最多三行、21 个模型的搜索滚动与选择、矮屏和 200% 根字号下的推理强度操作。
- [x] Android 35 只读模拟器，WebView 124，412 CSS px。以上述导航回归为基础设置 `DALAPP_MOBILE_PLUGIN` 指向解包目录并追加 `--reply-menu`。实测字号 16 → 20 → 16px、700ms 长按回复和点击更多、切换到 mock-2 后按返回保留已选模型与草稿、切回本机再进保留草稿、覆盖升级和强停恢复。官方宿主仍只有预置消息。浏览器回归用 `MOBILE_LOCALE=zh-CN` 另跑中文。未在用户真实服务器、平板和折叠屏验证。
- [x] Alpha 3 解包后在中英文触屏 Edge 上调用官方 read 读取隔离工作区，验证 48px 步骤和工具行、展开收起、点文件名进入预览。手势横滑宽表、关闭换行后横滑长代码、恢复换行，正文标题横坐标保持不变。覆盖 320×500 的多行草稿、360×800 深色 200% 根字号、840px 同帧启停样式时输入区位置和尺寸一致。
- [x] 独立浏览器样式对照验证 280×430、320×360 大字矮屏下 24 行草稿内部滚动、长模型名与推理强度、底部统计、权限菜单、添加和移除 TXT、换模型保留文字、Shift+Enter 换行、单次发送和流式停止。
- [x] 同一 Android 模拟器加载 Alpha 3 解包产物，`--regression --reply-menu --rich-markdown` 合并通过。ADB 横划中文段落不移动正文，六列表格和关闭换行后的代码各自横滑，再次开启换行生效。系统键盘弹出后可视高度从约 767 降至 472 CSS px，编辑器与发送按钮均可见。切回本机再进入仍保留草稿，两个会话各只有预置消息。Dalapp 测试与 Release 构建通过。

</details>
