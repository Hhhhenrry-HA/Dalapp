# Dalapp Rust 工作区

[应用结构](../docs/dev/ARCHITECTURE.md#当前实现) · [当前交接](../docs/dev/STATUS.md#当前交接) · [构建与发布](../AGENTS.md#构建与验证)

- [共享内核](kernel/src)管理助手、私聊、群聊、记忆、工具、工作区、计划、委托和可移交的资料；[常驻执行器](resident/src)负责调度、审批、停机和重开。
- [Android](mobile/README.md)由 Kotlin 原生界面、系统能力和 JNI 绑定连接 Rust；两种 64 位架构打入同一个正式 APK。
- [Linux 与 Windows 宿主](host/src)复用同一套用例，平台实现各自处理凭据、进程和文件访问。[Linux 管理入口](host/src/management)提供安装与服务管理，[Windows](windows/README.md)由 Tauri 2 外壳接入本机宿主。
- [跨语言契约](../contracts)生成各端绑定，[Windows / VPS 共享前端](../web)生成一份网页产物，随两个平台的宿主交付。

## 历史验证索引

以下 P1–P3 记录在隔离工作区得到的结果，保留其测试条件、原始结果和缺口。命令和模块名只适用于当时的[源码快照](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/native/README.md)；现行构建、验收与单包安装请从上面的各平台入口进入。

## P3 平台宿主

[原隔离范围](../docs/dev/DECISIONS.md#240-三端宿主与平台入口只在隔离候选接合2026-12-28)。当时各平台均使用临时样本，下面的结果不计作当前版本真实设备联合验收。

| 责任与实际入口 | 已核对 | 仍缺 |
|---|---|---|
| [Resident](resident/src/lib.rs) / [本机意图](resident/src/api.rs) | 一个家一名写者；[唤醒与领取](resident/src/pump.rs)、模型绑定、审批竞争、重复提交、通知发布与快捷回复、关停及重开见[生命周期测试](resident/tests/lifecycle.rs)。 | 所有者意图**不是**跨设备接口。默认无模型，需宿主明确绑定实际服务和修订。外部模型、设备间运输和系统助手未接。 |
| [Android](mobile/README.md) | [逐项构建与运行环境](mobile/EVIDENCE.md)。Application 持有 JNI 会话；系统作业只唤醒；文档和拍照只把确认的副本交给内核，不传 URI。Compose 从原私聊提交意图，窗口持有临时语音操作。 | 缺 Android 系统实跑，不能以桌面 JVM 或 APK 代替。 |
| [Windows x64](host/package/README.md) | 普通用户、离线 Release 独立镜像、真实管道、重开和停机导出。另在工作区测 [受限进程](host/tests/process.rs)、[文件边界](host/tests/workspace.rs)、[本机服务与模型流](host/tests/service/model.rs)。 | 未在干净系统安装；无跨账户实跑、登录自启、托盘、窗口、扫码或升级证据。W02 只有宿主片段。 |
| [Linux](distribution/README.md) | [第二批源码](../docs/dev/ARCHITECTURE.md#linuxvps-隔离候选)接通双架构供包、本机管理与常驻服务；本批仅静态检查。此前的 NTFS、WSL 文件演练及 unit 解析单列。 | [双架构工作流](../.github/workflows/linux-host.yml)待运行；真实 VPS 重启、退出登录、手机关机、账号隔离待验。手机管理与跨设备另批。 |

### Windows 离线工作区检查

2026-12-28，使用 Rust 1.101.0。在仓库根运行：

```powershell
cargo fmt --manifest-path native/Cargo.toml --all --check
cargo clippy --manifest-path native/Cargo.toml --workspace --all-targets --release --locked --offline -- -D warnings
cargo test --manifest-path native/Cargo.toml --workspace --release --locked --offline --no-fail-fast
```

Release **145 通过、0 失败、2 忽略**；两项忽略为父用例专门拉起的[宿主子进程](host/tests/process.rs#L35-L39)和[命令子进程](probe/tests/command.rs#L80-L84)，不计为独立通过。含本机 IPC 2、进程树集成 4、停止判据 1、服务 3、工作区 3、[生命周期](resident/tests/lifecycle.rs) 10、资源 16（含[选择前后同名项目复核](probe/tests/resources.rs#L82)）。格式与 Clippy 通过。模型只用本机显式安装的测试传输；测试有实际 SSE 字节、SQLite、文件和子进程，不证明真实推理或系统安装。

- [原私聊核对](resident/tests/lifecycle.rs#L561)覆盖同名助手越界、基版被替换、非文本、超限及查看后新增同名项目。联系人只标记自己的待核对请求，操作失效时标记消失；`latest_private` 只返回目标助手最近的私聊工作编号，未有工作返回空。文件授权撤回后，旧选择不能写入或继续取清单；重新授权不复活旧选择。
- [转达与原私聊交付](resident/tests/lifecycle.rs#L164)：重复转达仅接一次，撤销入口后主人可分别批准写入和交付。项目出现新版并重开后，原回执仍取回旧版；撤回交付后该回执失效，主人仍能从写入历史读回原版。聊天仍有引用时删项目返回 `busy`，移除该提问后才可删除。[空文件](resident/tests/lifecycle.rs#L291)也须按原回执、文件序号和零偏移取件，撤回后同样拒绝。
- [原操作续接](resident/tests/lifecycle.rs#L410)：重开后只续接主人看到的那次失败，旧操作号不能用于下一次。回执不明时仅能按原号核对，重复核对被拒，未重发。
- [真实宿主中断](host/tests/service/model.rs)同时留下待决写入和一笔已发但回执不明的模型请求。杀掉进程再重开，旧请求号仍指向原工作，待决写入中断、旧预览和批准失效、文件未生成，另一笔仍待核对，没有重发。仅允许核对文本的入口不能批准办公文件生成。
- [Windows 进程树](host/tests/process.rs#L180-L207)早前在停止后按 PID 观察到孙进程仍活动。改为提前捕获同步句柄后曾连续通过 100 次，但本轮全量回归在同一对象的零等待检查再次失败，不能再把问题归于 PID 复用。此前的停止分支只要求首进程退出、Job 活动数为零；不等于孙进程对象已触发退出信号。
- [停止确认](host/src/process/windows.rs#L76-L152)现在在取消、超时时先取完整作业成员清单，逐一打开后代同步句柄并复核作业归属，再向整个私有 Job 请求终止。在原确认期限内要求首进程退出、作业已空、累计进程数未增长且捕获的句柄全部触发。快照不完整、超过 1,024 个成员或结果仍不明时不出具停止回执。用当前测试进程的未触发句柄固定复验活动数为零、快照后新增进程两种反例；真实孙进程用原断言定向 **200/200**，随后完整回归通过。该证据只覆盖 Windows，不能代验 Linux 进程组。

### 启动和移除边界

- [无窗口入口](host/src/main.rs)只接受本机可信调用者的绝对隔离根。`init` 只建新家，`serve` 重开，`identify` 读身份，`request` 从标准输入取本机意图，`shutdown` 仅确认受理，调用方另等进程退出。`export` / `sample` 要求独占停机家，只写本根下独立目录。`register-models` 登记元数据，`serve-local-model` 只连接[另一个同账户通道](host/src/local/model.rs)，先核对同家、服务、修订和协议，再送一次请求；不能将命令行或模型参数变成任意程序或地址。
- Windows 使用受保护目录、当前用户 DPAPI 与私有管道；Linux 实现要求当前 UID 的 0700 根与 0600 独占普通密钥文件，另验套接字权限和对端 UID，不声称密钥文件是系统密钥库。命令注册和工作区快照只能由平台提供，不把客户端路径当授权。进程结束不明不报成功，未确认的外部调用不重发。
- 这些模块没有接到正式 APK、安装程序、旧 Kotlin/Go 宿主或后台注册项。不再使用时先停独立写者并核对回执，按需保留独立导出与摘要；丢弃临时样本不等于迁移或删除正式资料。P4 合流、P5 共用网页与桌面、P6 切换均不由上述局部结果放行。

## P2 隔离业务内核

[施工范围](../docs/dev/IMPLEMENTATION_PLAN.md#p2-按完整功能移交) · [授权与边界](../docs/dev/DECISIONS.md#239-隔离业务内核做到-p2d恢复只供核对2026-12-28) · [本机逐项记录](evidence/p2-windows.txt)

**2026-12-28，Windows x64，离线 Release。** 按下方[复现](#复现)的前三条检查。格式和 Clippy 通过，工作区 **120 通过、0 失败、1 忽略**，包含原周报与中断回归 15 项。唯一的 [ignored 项](probe/tests/command.rs#L80-L84) 是[由父测试单独拉起](probe/src/command.rs#L91-L111)的子进程入口，不另计为通过。使用临时目录、真实 SQLite、文件与进程；外部服务只喂本地协议字节或使用可计数的替身。P1 在其他平台的结果不算 P2 证据。

| 范围 | 已核对的结果 | 退出或失效时 |
|---|---|---|
| [2A 私聊](kernel/src/chat/mod.rs) · 40 项 | [模型修订、重答、接续、10,005 条历史与压缩](probe/tests/chat.rs)；[Chat Completions / Responses](probe/tests/protocol.rs)、[Anthropic](probe/tests/anthropic.rs)、[Gemini](probe/tests/gemini.rs) 的流、回执和工具配对。 | 断流草稿不替换旧答；格式重试不重复工具。原问句改写成功才存旧措辞，单纯重试不添空版本。删除问题时清掉版本及效果记录，保留请求号防重放；有委托引用须先处理委托。 |
| [2B 资源与交付](kernel/src/resources/mod.rs) · 37 项 | [私有与共享记忆、技能、项目授权](probe/tests/resources.rs)、[MCP](probe/tests/mcp.rs)、[检索](probe/tests/search.rs)、[受限子进程](probe/tests/command.rs)、[文件格式](probe/tests/formats.rs)、[有序成品与按块取件](probe/tests/resources/products.rs)。 | 审批、发出、提交及取件分开核对。撤回后不得凭旧回执完成重答；删除有交付引用的项目先被拒绝。命令未确认退出仍占用项目；未知操作按原号逐项核对，不自动重发。 |
| [2C 多入口](kernel/src/channels/mod.rs) · 19 项 | [群记录和成员工作](probe/tests/channels.rs)、[任务领取和接续](probe/tests/channels/tasks.rs)、[委托与跟进](probe/tests/channels/delegation.rs)、[按渠道审批及发布](probe/tests/channels/tools.rs)。 | 群成员重入不带回此前记录。失败后写入成功不等于修复。取消跟进不停止接手方；重启不重派。删除群、计划或委托按其工作记录清理，不删原助手私聊。 |
| [2D 导出和只读重建](kernel/src/portable/mod.rs) · 9 项 | [导出、核对原件、重建索引、缺件和篡改拒绝](probe/tests/portable.rs)。另在 [2C 的已交付样本](probe/tests/channels/tools.rs#L393-L409)核对群及委托图片、序号与原接收方。 | 重建不会复活已删记录；助手、接收方或版本不一致时即使清单摘要匹配也拒绝。只读副本可脱离原家和样本重新打开、取原件、再导出。 |

### 逐项核对与未测范围

编号对应 [Kotlin 行为对照表](../docs/dev/ASSISTANT_PARITY.md#逐项核对)。以下结论只针对同一隔离内核，不代表手机与 VPS 已各自运行通过。

| 对照 | 已在本机验证 | 不由本轮证明 |
|---|---|---|
| A1 / A2 | [同权重复确认与撤后重授](probe/tests/resources.rs)、[审批前与实际发出后的进程中断](probe/tests/resources/effects.rs)、[候选失效](probe/tests/resources/products.rs#L104-L144) | 跨设备同步、真实计费核销 |
| A3 / A4 | [重复事件静默、明确解除、后续报告修复、单次接续及核对后禁写](probe/tests/channels/tasks.rs) | Android 跨窗、系统唤醒 |
| B1 / B2 / B3 | [受托方只交本次放行的图](probe/tests/resources/products.rs#L327-L412)、按版本重取与撤回、[停止后由人确认补发且不再点名](probe/tests/channels/tools.rs#L231-L349) | 跨家收件、消息页缩略图、手势、缓存与断网重连 |
| C1 / C2 | [原回执跟进和取消](probe/tests/channels/delegation.rs)、[私聊旧压缩快照失效与置顶保留](probe/tests/chat.rs#L467-L545) | 人设与端侧偏好变更、群手动压缩。预算按序列化字节，不是厂商分词计费 |
| C3 / C4 | [计划审批上限、暂停和手动执行](probe/tests/channels/tasks.rs)、[固定工具优先与超额服务整批排除](probe/tests/resources.rs#L231-L322)、纯文本模型不发现工具 | 系统提醒、实际凭据和 HTTPS；MCP 和网页搜索只验协议，命令只开放登记的文本统计子程序 |
| C5 | [选定视觉模型才附有效 PNG](probe/tests/resources/products.rs#L247-L325)；[本适配器生成的 DOCX、XLSX、PPTX](adapters/src/formats/mod.rs) 可回读和追加，检查 PNG、WAV 与 MP4 样本 | 任意办公文件、字体和最终排版、完整媒体播放或真实生成服务 |

### 只读样本与移除演练

- 在可信私有父目录下分别新建目录。`Home::export_readable` 供人查阅正文、清单和原件，不能恢复；`Home::recovery_sample` 返回 `Seal`，必须**在样本之外可信保存**。`restore` 核验后创建另一身份的只读副本，重开用该副本自己的 `Restored::seal()`，不是原样本回执。两种目录都是明文，摘要不提供加密或身份认证。没有迁移真实账户、恢复写入、接管设备或测试断电和磁盘写满。
- [清单](kernel/src/portable/package.rs)上限 32 MiB，所列文件合计与重建的项目 BLOB 合计各限 128 MiB，单个项目文件限 8 MiB。超限报错，不截断。只在隔离内存库重建，保留原内容、来源、效果记录和已用序号，不恢复凭据、审批票、活动授权、自动任务或接续游标。
- 在仓库根目录按顺序执行。第一条编译带 Gemini 与传话入口的[建样程序](probe/examples/seed.rs)；第二条编译不含两者的[核对程序](probe/examples/retire.rs)，由它在同一构建目录启动前者，再打开同一个临时家。**不要单独给建样程序传真实目录。** [实测结果](evidence/p2-windows.txt#L247-L251)：原问答及来源可读，旧凭据被拒绝；换用离线 Chat Completions 继续原私聊，最终两条回答。不是删掉正式产品里的模块。

```sh
cargo build --manifest-path native/Cargo.toml --offline --locked --release -p dalapp-probe --example seed
cargo run --manifest-path native/Cargo.toml --offline --locked --release -p dalapp-probe --no-default-features --example retire
```

## 第一批验证 · 无界面周报与续改

这是隔离候选，不接正式应用。自有提交与仅能传话的测试身份共用[周报输入与独立期望](probe/fixtures/week.json)，验证目标见[第一批](../docs/dev/IMPLEMENTATION_PLAN.md#第一批)。在不同的数据根分别建立同名助手；旧格式仅存在目标家的历史，纪要仅在其工作区。预留一份客户端草稿，不交给宿主。模型替身只从收到的请求提取标题、段落和续改对象，不接收期望答案。核对实际交付字节、旧版本、写入次数、原料和调用者可见范围，不靠截图或日志文案判定。

[结果与限制](../docs/dev/P1_RESULTS.md) · [Kotlin 对照](../docs/dev/P0_BASELINE.md) · [本轮证据](evidence/)

## 责任与数据

- [kernel](kernel/src/lib.rs) 只负责一个家。宿主提供可信的私有父目录与凭据；创建必须用新目录，重开只认原家。SQLite 记录身份、授权代次、接单原文、操作号、回执与版本归属；原料和成品字节分区保存。交付的消息指向同一份只读版本，未完成的预览不入库。没有后台服务、网络监听、窗口或厂商入口。
- [probe](probe/src/lib.rs) 提供样本、独立测试身份、内存协议服务和两条旅程。[无窗口入口](probe/src/main.rs) 在程序旁新建临时目录，结束即释放；请在可写、隔离的构建目录中运行。[进程中断探针](probe/src/recovery.rs) 只在专门的测试进程中退出；未加密的测试密钥和计数日志仅在一次性测试根内模拟客户端和外部观察者，绝非产品凭据方案。
- [embedded](embedded/src/lib.rs) 只给测试包提供 JNI。Java 调用、退订、停止和按块校验，不再实现准入与交付规则。撤掉这个工作区不需要迁移正式数据，也不影响现有 Gradle 工程。不要把本探针链接到正式应用。

## 复现

在仓库根执行。需 Rust 1.89 或更新版本、目标系统的 C 编译器与链接器（SQLite 随库编译）。先备齐锁文件对应依赖；干净环境可在允许联网时用 `cargo fetch --locked --manifest-path native/Cargo.toml`。以下构建和测试均离线。

```sh
cargo fmt --manifest-path native/Cargo.toml --all --check
cargo clippy --manifest-path native/Cargo.toml --workspace --all-targets --release --offline --locked -- -D warnings
cargo test --manifest-path native/Cargo.toml --workspace --release --offline --locked
cargo run --manifest-path native/Cargo.toml --release --offline --locked -p dalapp-probe
cargo run --manifest-path native/Cargo.toml --release --offline --locked -p dalapp-probe -- --measure
```

默认入口先走自有端，再从新样本走转达端。退出码为零且两行结果均确认两个版本、已重开，才表示两条旅程完成。另看 `cargo test` 中各组的实际执行数；子进程在指定点以 73 退出，由父进程重开核对，不把子进程再次计数。

### Android 隔离测试包

Windows 上需两个 Rust Android 目标、JDK 21、NDK、Android SDK 35 和 Build Tools 36.0.0。用新 pwsh 进程执行，每次打包都在构建目录下生成一次性测试签名。两个脚本都不会安装或启动设备。

```powershell
.\native\embedded\android.ps1 -Ndk "$env:ANDROID_HOME\ndk\28.2.13676358"
.\native\embedded\apk.ps1 -Sdk $env:ANDROID_HOME
```

仅在获准的新建临时 AVD 上运行。用专用调试端口，明确提供 `$serial`、`$avdName` 和脚本输出的 `$apk`，不使用默认设备。测试包无活动页和网络权限，`-t` 只允许这次测试安装。每个中断点使用一个新的样本根；整组重跑请另建临时实例，不覆盖旧样本。

```powershell
if ($serial -notmatch '^emulator-[0-9]+$' -or !$avdName -or (adb -s $serial shell getprop ro.boot.qemu.avd_name) -ne $avdName) { throw 'Wrong AVD' }
adb -s $serial install -t $apk
adb -s $serial shell am instrument -w -r -e step journey dalapp.probe/.ProbeRunner
foreach ($n in 0..4) {
    adb -s $serial shell am instrument -w -r -e step interrupt -e point $n dalapp.probe/.ProbeRunner
    adb -s $serial shell am instrument -w -r -e step verify -e point $n dalapp.probe/.ProbeRunner
}
```

`interrupt` 故意终止进程，不是验证成功。每个 `verify` 必须由不同 PID 返回同一个 `point`、`passed=true` 和 `INSTRUMENTATION_CODE: -1`；`journey` 同样要求通过和成功码。完成后卸下测试包、关闭临时模拟器与专用调试服务，移除测试根和临时签名。

## 本机探针的测量约定

- Windows x86_64、Release、无界面，不访问外网或真实模型。固定同机，先预热一轮，再独立取 20 轮，记录中位数与 P95（最近秩）。短档 1 条历史；长档 1,000 条历史；大文件档约 768 KiB UTF-8。每轮新建隔离样本，建样本本身不计入交互时间。
- 分别计时：提交到数据库确认、从已有记录读回最新状态、批准到成品可读、关闭后重新打开至核对完成、停止到状态确认。记录一次实际分块读取量、工作树磁盘字节、进程峰值工作集、独立宿主程序大小。样本不等价时不做新旧性能排名。
- 正式界面首屏、长期常驻、APK、MSI、内嵌 Linux 包和各目标设备的测量仍按[原计划](../docs/dev/IMPLEMENTATION_PLAN.md#第一批)单列。测试宿主的进程内调用不能代替真实跨设备接续；本地生成的协议流也不能证明外部供应商可达。
