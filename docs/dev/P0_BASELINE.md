# P0 · 现有 Kotlin 定向基线

> 历史基线。原始日志路径与数值按当时环境保留，只用于对照。

基线 `fa3921d`；按[第 0 批固定对照](IMPLEMENTATION_PLAN.md#p0-固定对照)和[跨宿主验收](ASSISTANT_PARITY.md#回归入口与验收缺口)取证。本页的预期是独立判据；过去的报告、静态阅读、跳过和缺失报告均不算通过。以下原基线保持不变；后续结果单列在[第七批切换前对照](#第七批切换前对照)。

## 原测试结果

本次 Gradle 日志（当时路径 `../../.tmp/p0-kotlin-20261227/tests.log#L152-L158`）显示退出成功；以下计数来自这次隔离副本生成的 JUnit XML，而不是 Gradle 任务状态。**VPS 6/6，手机 3/3，合计 9/9；0 失败、0 错误、0 跳过。** 两个重答方法各自循环同一共享样本的三个独立反例／正例，各计一个测试方法。

| 现有测试 | 通过／执行 | 本次 XML 实际列出的覆盖 |
|---|---:|---|
| VPS · ServerChatHistoryTest（当时路径 `../../.tmp/p0-kotlin-20261227/src/server/build/test-results/test/TEST-com.henry.dalapp.server.ServerChatHistoryTest.xml#L2-L4`） | 1/1 | SQLite 重答候选晋升与归档 |
| VPS · ServerEngineTest（当时路径 `../../.tmp/p0-kotlin-20261227/src/server/build/test-results/test/TEST-com.henry.dalapp.server.ServerEngineTest.xml#L2-L8`） | 5/5 | 停止与重连、外部写未知不重发、同私聊周报和续改／冲突审批、二进制分块回执、审批重开不重放 |
| 手机 · PhoneHomeTest（当时路径 `../../.tmp/p0-kotlin-20261227/src/core/data/build/test-results/testDebugUnitTest/TEST-com.henry.dalapp.storage.PhoneHomeTest.xml#L2-L5`） | 2/2 | 准备阶段撤权和停监听不能接单；原回执、原私聊、草稿与配置隔离 |
| 手机 · ReplyVersionRepositoryTest（当时路径 `../../.tmp/p0-kotlin-20261227/src/core/data/build/test-results/testDebugUnitTest/TEST-com.henry.dalapp.storage.ReplyVersionRepositoryTest.xml#L2-L4`） | 1/1 | Room 同一组重答候选晋升与归档 |

### 隔离范围与复现

在新建的 `.tmp/p0-kotlin-20261227/src` 中复制当前受版本管理的源码和仓库 wrapper（Gradle 9.6.0）；从已有缓存复制依赖及完整 wrapper 分发，不复制用户级 Gradle 配置或项目 `local.properties`。`GRADLE_USER_HOME`、Android SDK／用户目录、Java `user.home`／`java.io.tmpdir` 和 Robolectric SDK JAR 均指向新根中的独立副本，设置 `robolectric.offline=true` 与 `robolectric.dependency.dir`。默认 Gradle 单次守护进程仅经本机回环通信；用例直接调用入口，不使用真设备、桌面或外部服务。

```powershell
$flags = @('--offline','--no-daemon','--no-build-cache','--no-configuration-cache','--no-watch-fs','--max-workers=2','--console=plain',
  '-Pandroid.builder.sdkDownload=false','-Pkotlin.compiler.execution.strategy=in-process',
  '-x',':server:distZip','-x',':app:packageProxy','-x',':app:packageServerAssets')
.\gradlew.bat @flags :server:test `
  --tests '*ServerChatHistoryTest.onlyASettledReplacementCanDisplaceTheOriginalAnswer' `
  --tests '*ServerEngineTest.desktop*weekly*' `
  --tests '*ServerEngineTest.restart*interrupts*a*recorded*approval*' `
  --tests '*ServerEngineTest.subscription*releases*control*' `
  --tests '*ServerEngineTest.an*unknown*external*write*' `
  --tests '*ServerEngineTest.present*binds*a*binary*' `
  :core:data:testDebugUnitTest `
  --tests '*PhoneHomeTest.sameHistoryAndReceiptSurviveReopeningWithoutExportingPhoneConfiguration' `
  --tests '*PhoneHomeTest.revokeOrStopListeningWhilePreparingCannotCommitOrRepeat' `
  --tests '*ReplyVersionRepositoryTest.stoppingAfterTheFinalRowOrLosingAReceiptNeverPromotesTheCandidate'
```

[服务器 Gradle](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/server/build.gradle.kts#L58-L63)声明归档是 `test` 的输入；为避免交叉编译／打包，在隔离副本放入已存在的归档，所选测试不读取、不启动它，归档不算本次证据。[应用打包](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/app/build.gradle.kts#L32-L73)和下载不进任务范围。首次 `--dry-run` 的 PowerShell `-P` 参数拆分导致 Gradle 在任务选择处退出（预检日志（当时路径 `../../.tmp/p0-kotlin-20261227/dry-run.log#L16-L30`））；上面用字符串数组传递原始参数，此预检不计测试结果。

## 行为对照与旧路径

| 对照与来源（均为隔离样本） | 独立期望与可观察结果 | Kotlin 原路径／当前缺口 |
|---|---|---|
| 私聊接单与草稿：手机写入客户端仅获指定助手发送权，另有只读客户端和另一位助手。预置 `existing` / `before` 和未发草稿 `phone only`；提交 `continue`，重开授权入口，按原号查询，再重投同号原文／改文。另在准备完成前撤权。见 [PhoneHomeTest:131–173](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/data/src/test/kotlin/com/henry/dalapp/storage/PhoneHomeTest.kt#L131-L173)、[PhoneHomeTest:341–359](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/data/src/test/kotlin/com/henry/dalapp/storage/PhoneHomeTest.kt#L341-L359)。 | 仅原私聊追加一次且生成计数为 1；原号只证明接单，不能当完成；改文拒绝，草稿不变，无权端不得取回执；准备时撤权不落库、不生成。 | [PhoneChats:42–61](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/data/src/main/kotlin/com/henry/dalapp/storage/PhoneChats.kt#L42-L61)、[PhoneChats:157–188](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/data/src/main/kotlin/com/henry/dalapp/storage/PhoneChats.kt#L157-L188)和 [DalappRepository:625–655](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/data/src/main/kotlin/com/henry/dalapp/storage/DalappRepository.kt#L625-L655)：客户／助手／run 绑定到原私聊问题；入口可读其授权历史，并非只可传话。普通新发送不接附件；原号已有接单时，当前入口仍鉴权，但快速返回分支只比对去首尾空白的正文，不能据此证明附件版本或完整载荷的幂等契约。测试用内存 Room 和入口直调，替换了实际 [LocalChat:685–725](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/feature/chat/src/main/kotlin/com/henry/dalapp/feature/chat/LocalChat.kt#L685-L725) 执行衔接，不是 Android 进程重启、真实断线或设备认证证据。 |
| VPS 私聊：给小林上传 `record.txt`，同号由两个授权入口一起提交；本机身份先批准、手机身份再拒绝；读取 `week.md` 后在手机身份续改。见 [ServerEngineTest:177–249](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/server/src/test/kotlin/com/henry/dalapp/server/ServerEngineTest.kt#L177-L249)。 | 原对话只有初交和续改两条问题；冲突审批第二项 `STALE`；首轮模型输入有原附件字节，续改模型收到先前答复，逐次取件内容应为 `full report`、`short`。 | [AssistantLane:635–661](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/server/src/main/kotlin/com/henry/dalapp/server/AssistantLane.kt#L635-L661)核对同号正文与附件， [AssistantLane:819–850](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/server/src/main/kotlin/com/henry/dalapp/server/AssistantLane.kt#L819-L850)在确认前经 [ServerStore:548–603](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/server/src/main/kotlin/com/henry/dalapp/server/ServerStore.kt#L548-L603)落原私聊／运行，再按运行和审批编号决策。测试里的 Windows 身份仅是进程内 RPC；替身按 `first`／`revise` 选内容，未证明读取旧周报约定，也未验证双家同名、同文不同意图、同号更换文件版本、入口撤销后主人续办，或旧批准遇目标修改失效。 |
| 重答：共享样本在原答后准备相同候选，注入停止、无回执、明确成功，检查正式记录与归档；手机 Room 和 VPS SQLite 各对独立预期。见 [AssistantScenarios:26–40](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/runtime/src/parityTest/kotlin/com/henry/dalapp/parity/AssistantScenarios.kt#L26-L40)、[ReplyVersionRepositoryTest:133–158](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/data/src/test/kotlin/com/henry/dalapp/storage/ReplyVersionRepositoryTest.kt#L133-L158)、[ServerChatHistoryTest:106–132](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/server/src/test/kotlin/com/henry/dalapp/server/ServerChatHistoryTest.kt#L106-L132)。 | 停止或已发出无确认时旧答仍是正式版本，失败候选留在中断归档；只有明确成功才切换，旧答随即归档。确认外部结果未知时不能凭后续文字替换。 | 两宿主独立落库/归档，见 [DalappRepository:924–968（手机）](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/data/src/main/kotlin/com/henry/dalapp/storage/DalappRepository.kt#L924-L968) 与 [ServerStore:767–805（VPS）](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/server/src/main/kotlin/com/henry/dalapp/server/ServerStore.kt#L767-L805)。这是聊天版本，不等于按版本留存成品。 |
| VPS 中断：预置已落库待审批 run 后关库重开；运行时在假模型挂起后停止，分开观察停止通知和实际收尾；另将外部写操作替身设为已发出但未确认。见 [ServerEngineTest:499–522](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/server/src/test/kotlin/com/henry/dalapp/server/ServerEngineTest.kt#L499-L522)、[ServerEngineTest:711–776](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/server/src/test/kotlin/com/henry/dalapp/server/ServerEngineTest.kt#L711-L776)、[ServerEngineTest:1396–1441](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/server/src/test/kotlin/com/henry/dalapp/server/ServerEngineTest.kt#L1396-L1441)。 | 重开按原号为 `INTERRUPTED`，旧审批 `STALE`、模型零重放；停止提示不能冒充收尾，收尾后原号 `STOPPED`、游标仅追已提交记录；未确认外部写不替换原答、不再请求，计数外部写 1、模型 1。 | [AssistantLane:347–384](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/server/src/main/kotlin/com/henry/dalapp/server/AssistantLane.kt#L347-L384)增量投影、[ServerStore:518–527](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/server/src/main/kotlin/com/henry/dalapp/server/ServerStore.kt#L518-L527)原号查询与[共用执行](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/runtime/src/main/kotlin/com/henry/dalapp/agent/AgentRunner.kt#L575-L644)。测试是库重开、进程内订阅和模拟外部回执，不是杀进程后的实际恢复，也不证明重开后外部待核对单独可查、文件写后提交前可回收。 |
| VPS 取件：按指定助手工作区回执读二进制，拆成 `1 MiB + 5 B`，然后原位置写入同长不同内容。见 [ServerEngineTest:1609–1634](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/server/src/test/kotlin/com/henry/dalapp/server/ServerEngineTest.kt#L1609-L1634)、[HostFile:102](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/core/host/src/main/kotlin/com/henry/dalapp/host/HostFile.kt#L102)。 | 首、尾分块等于预置真实字节；同名同长替换后首、尾都要返回 `FILE_UNAVAILABLE`，不能把新件当旧件。 | [ServerDownloads:11–25](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/server/src/main/kotlin/com/henry/dalapp/server/ServerDownloads.kt#L11-L25)按助手、回执和序号从工作区核对摘要；旧回执能拒绝错误版本，不能从已被覆盖的工作区取回旧成品。 |

第 0 批交叉标准仍是两端各对独立预期，不用旧实现的输出生成答案。P1 两家同名、只有目标家含旧格式和纪要、保原稿、撤除只传话入口后主人可续办、双写入防护与四个中断点，均须用[首批验收](IMPLEMENTATION_PLAN.md#L37-L51)另证，不用这些 Kotlin 测试拼出通过结论。上表原路径是以后替换的接单、读写、收尾与取件边界；本批不删除、不接管原路径。旧实现退出仍按[切换条件](IMPLEMENTATION_PLAN.md#L87-L96)验收，不准通过两套规则或真实数据双写来过渡。

## 测量口径与未测项

本机 Windows x86_64（系统版本 `10.0.26300`，Intel N150／4 逻辑核，约 16 GiB，JBR `21.0.10`）；Kotlin 只运行离线宿主 JVM／手机 Robolectric，不是产品 release 性能样本。候选 Windows x86_64 release 同机、同输入只作探针；同一个功能边界才可以并列。没有等价现版的指标标为未测，不用 JVM 单测时长、Gradle 构建产物、其他系统数据或估计值替代。

- 若建立产品配对测量，先冻结隔离根初始状态、模型替身动作和离线条件，分别记录短对话、长对话（记录实际条数／字节数）、大文件（记录实际字节数和分块）的输入规模；冷启动和常驻分组，不混算。每组先固定重复次数，用同一时间源及采样区间记录每次结果，再报次数、中位数与 P95；失败／超时单列。
- 首屏从进程启动到首屏实际可操作；首个可用反馈从提交到首条可查询、已提交的接单/进度；停止从发出到同号终态确认，不计停止按钮的即时回包；重连从恢复连接到原游标追平已提交尾部；内存分空闲常驻与相同操作窗口峰值，记实际进程口径；磁盘增量取隔离数据根操作前后实际字节差；Windows 可执行／APK／MSI／内嵌 Linux 包分别记录实际字节，不跨封装层比大小。
- 本次 Kotlin 未测首屏、首个可用反馈耗时、停止确认耗时、重连追平耗时、常驻／峰值内存、磁盘增量和安装／内嵌包大小。短对话／分块测试只有功能结果；前述 `1 MiB + 5 B` 是测试数据，不是发行包大小或吞吐量。长对话、对应系统启动、Android 实机和桌面界面均未测。

## 第七批切换前对照

### 成品体积

2026-12-31，按实际分发文件取字节。旧版为 [v0.0.37](https://github.com/Hhhhenrry-HA/Dalapp/releases/tag/v0.0.37)（`9d44bef`），候选为第六批 [Android 未签名包](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52784520674/artifacts/18258041136)（`0e90de7`，取出原 APK，排除外层下载 ZIP）。分别复核两个 APK 的 SHA-256，逐项按 APK 内实际压缩后长度汇总；其余用总长减已列项目，包括资源、ZIP 结构、对齐及签名差异。

| APK 内占用（字节） | 旧正式包 | 第六批候选 | 变化 |
|---|---:|---:|---:|
| 代理库 | 70,048,732 | 101,728,104 | +31,679,372 |
| 手机 Rust 库 | 0 | 46,784,296 | +46,784,296 |
| 内嵌服务器（旧 ZIP / Linux 双架构和清单） | 33,407,129 | 14,502,712 | −18,904,417 |
| DEX | 23,302,792 | 18,768,558 | −4,534,234 |
| 其余 | 3,369,445 | 3,768,511 | +399,066 |
| **总计** | **130,128,098** | **185,552,181** | **+55,424,083（+42.59%）** |

- 旧 APK：`6dc7b8b892a1bfee8828535117ab8e74738cfd133058faceca6938327784650e`。第六批 APK：`88ef0b2b09723a9a76eb24c5202a3b5903f7981a4edfb71b9707326ea1fd4b07`。
- **体积退步，待复验。** 旧代理库四架构压缩存放，候选双 64 位代理和手机 Rust 库原样存放。按[决定 #312](DECISIONS.md#312-各家隔离恢复与联合候选2026-12-31)调整；须重新取得同口径 APK、验证两种架构能安装并加载，另测安装后实际磁盘占用。
- 旧 Windows MSI 发布元数据：73,206,341 字节，SHA-256 `41414bce0b8dc42e1948aa739e281e775cd089b374166097623852d3a34a9d74`。[第六批 Windows](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52784519628) 在窗口编译阶段失败；修复后需取得实际 MSI。

### 用户路径与性能

[原行为样本](#行为对照与旧路径)取自 `fa3921d` 的 JVM / Robolectric，独立于上面的正式成品。下列为已有主机证据和必须复验的差异，不能据此给真实设备判通过。

| 同一件事 | 旧路径 | Rust 候选已有证据 | 仍需成套候选物复验 |
|---|---|---|---|
| 续聊、撤权、同号重连 | 原私聊只收一次，保留手机草稿 | [原聊天页](../../native/mobile/EVIDENCE.md#原入口与共享内核)重开核对发件、原件和中断，旧号不重发 | 换网络、换端、撤权后补齐，区分原号改文和附件版本变化 |
| 附件写周报、审批和续改 | VPS 进程内两身份核对审批及交付 | [两家同名样本](../../native/README.md#第一批验证--无界面周报与续改)核对归属、续改和原件 | Windows 窗口、管理手机及 VPS 浏览器实际交接和相反审批 |
| 重答遇停止和丢回执 | 保留旧答，成功后才晋升 | [已定的单份回答](../../native/mobile/EVIDENCE.md#单份回答)只显示当前尝试，保留操作回执 | 分别核对改问、重答、断流后的搜索、重开、成品及计费 |
| 停止、结果未知、重启 | SQLite 重开不重放 | [共享内核和宿主](../../native/README.md#p2-隔离业务内核)按原号核对，原页保留部分回包 | 实际关窗、锁屏及断电，核对原操作次数和未决状态 |
| 取回旧成品 | 工作区同名替换后拒绝取件 | [按版本交付](../../native/README.md#windows-离线工作区检查)可重取获准旧版，撤回不删原稿 | 断传后换端、撤权与改名替换，逐字节对照 |

[历史长聊测量](../../native/mobile/EVIDENCE.md#历史规模与原页接合)和[旧读取路径](../../native/mobile/EVIDENCE.md#私聊追加对照)的样本、观察位置不同。新[联合候选](../../native/mobile/EVIDENCE.md#联合候选的证据边界)单列内核耗时、建样后库大小、进程工作集和含建样的峰值。正式产品的冷暖首屏、首反馈、停止、追平、常驻及峰值内存、磁盘增量均待按[同设备同样本口径](#测量口径与未测项)复验。构建用时、单次内核耗时不参与产品速度比较。

### 第七批首轮云端对照

- [`faf95f7` 的 Windows 候选](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52797357048/artifacts/18261261448)完成实际打包。原 MSI 11,137,024 字节（解开外层 ZIP 后），SHA-256 `4cb5f4b3da1573a3d84369149343a71b71fd843538661934f02737a11731e87b`。较旧正式 MSI 减少 84.79%。旧包内置 JRE，候选依赖系统 WebView2，安装后占用和升级另验。
- [私聊、混合工作原始记录](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52797357048/artifacts/18259869009)：云端 Windows x64 各 3,000 个事件；库文件分别为 70,459,392 / 45,080,576 字节，内核重开单次为 9.95 / 10.26 毫秒，含建样进程峰值为 15,278,080 / 17,027,072 字节。仅记该提交的独立工作区测量；同轮 Linux ARM64 失败，整轮未通过。

### 第七批第二轮云端对照

- [`d20dafb` 的 Windows 候选](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52799699360/artifacts/18262560097) 11,145,216 字节，SHA-256 `e424c2632c515141f59133ad7815eedeb24085778529d43fe3875aeb136ceec0`，较 v0.0.37 的 MSI 减少 84.78%。
- [内核样本](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52799699360/artifacts/18261399304)：在该轮 Windows x64 临时主机，私聊、混合各 3,000 个事件。库文件 70,459,392 / 45,080,576 字节，重开单次 5.95 / 6.84 毫秒，含建样进程峰值 14,761,984 / 17,395,712 字节。按上面的口径仅作内核取样。

**Android 成品。** [未签名 APK](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52799699360/artifacts/18263823006) 88,251,641 字节，SHA-256 `a93cceceb13b7a58d952ff6048318561eee5ec2c46e59635bd396069b0e997e9`。相比旧 v0.0.37 正式 APK 减少 32.18%，相比第六批未签名 APK 减少 52.44%。下列为成品内条目（字节），不含解压后的其他应用数据。代理两库逐一与[目标清单](../../gradle/android-targets.json)核对，内嵌 Linux 与[对应云端原件](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52799699360/artifacts/18262875052)逐件同摘要。

| 文件 | 原始长度 | 在 APK 中 |
|---|---:|---:|
| `lib/arm64-v8a/libdalapp_mobile.so` | 23,182,704 | 8,097,373 |
| `lib/arm64-v8a/libmihomo.so` | 48,754,520 | 16,574,295 |
| `lib/x86_64/libdalapp_mobile.so` | 23,947,928 | 8,444,897 |
| `lib/x86_64/libmihomo.so` | 52,973,584 | 17,978,305 |
| `assets/dalapp-host-linux/dalapp-host-linux-amd64` | 19,487,032 | 7,530,702 |
| `assets/dalapp-host-linux/dalapp-host-linux-arm64` | 18,664,376 | 7,123,785 |

### 第二轮成品原物复核

[同机记录](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52807317644/artifacts/18264601876) · `2a9adc0` 复核 `d20dafb` 两份原始 APK。API 35、x86_64、隔离空账户、断网，首次单列；各五轮，系统启动等待毫秒（中位 / P95），打开「我」后系统 PSS（KiB）。只有本组可直接对照，P95 为五轮最大值。

| 包 | 首次 | 冷启动 | 回前台 | 个人页 PSS |
|---|---:|---:|---:|---:|
| v0.0.37 | 1604 | 1144 / 1544 | 170 / 191 | 130821 / 157029 |
| `d20dafb` | 1591 | 1901 / 2044 | 158 / 167 | 158846 / 166090 |

两边各轮系统均返回 COLD / HOT，进程连续且完成导航。冷启动中位慢 757 ms、个人页多 28,025 KiB，按退步处理。第一处可直接消除的空跑见[决定 #315](DECISIONS.md#315-安卓空账户启动不拉起网页组件2026-12-31)，修后仍用成套原包重验。

### 第七批第四轮云端对照

[原始测量](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52812196535/artifacts/18267097617) · `4d8509a`，Windows x64，私聊、混合各 3,000 个事件。建样后库文件分别 70,459,392 / 45,080,576 字节，内核单次重开 7.96 / 8.19 毫秒，含建样进程峰值 14,774,272 / 17,498,112 字节。第三轮因后台摘要场景失败，跳过取样，没有可合并的测量。

[Windows x64 MSI](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52812196535/artifacts/18266632175) 11,149,312 字节，SHA-256 `1ab2a7e4cee4fc299457f389abd708f9bec487ff5df7d6d45ead44aa012040b7`，较原正式 MSI 减少 84.77%。本次也已直接读取旧正式发布资产，核对文件大小及摘要与[切换前对照](#第七批切换前对照)一致。

### 第七批第五轮云端对照

- [Windows 采样](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52819970518/artifacts/18269058592) · `f564e6f`，私聊 / 混合各 3,000 个事件；建样后库文件 70,459,392 / 45,080,576 字节，内核单次重开 10.83 / 13.30 毫秒，含建样进程峰值 14,729,216 / 17,489,920 字节。各轮托管机器不同，不跨轮比较速度。
- [Windows x64 MSI](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52819970518/artifacts/18270181478) 11,153,408 字节，SHA-256 `1428fa0e3e0e9a3e99dfc84fa6a20524d0fb4b0396e01eabe85ebc13543cc3ed`。相对 v0.0.37 减少 84.76%，仅计安装包，不含系统已有或另装的 WebView2。

[新旧安装清单](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52819970518/artifacts/18270843884)按文件表计算，旧 Windows 包 338 个文件、190,467,395 字节，含 24 个 JAR 和 Java 启动器；候选 3 个程序、32,656,136 字节，无 JAR，目录内逐个文件名、大小与候选 MSI 一致，程序体积减少 82.85%。不含助手数据、系统缓存。两包升级系列不同。

[双 64 位安卓未签名候选](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52819970518/artifacts/18272356480) 88,249,965 字节，SHA-256 `e013f42cdf01ed94eb73962fc2ff5fd235c1e472004a759ccb8a1d67b1d6568b`，较 v0.0.37 正式包减少 32.18%。包内 Rust 库 arm64-v8a / x86_64 分别为 8,097,485 / 8,442,920 字节（解压后 23,186,208 / 23,938,784 字节），其余四份代理及 Linux 成品与[第二轮](#第七批第二轮云端对照)大小相同。实际摘要已分别核对本轮清单和原件。

[同机记录](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52819970518/artifacts/18273265882) · 第五轮原物，条件和单位沿用[第二轮](#第二轮成品原物复核)。先旧后新，各五轮均为 COLD / HOT，且完成导航。

| 包 | 首次 | 冷启动 | 回前台 | 个人页 PSS |
|---|---:|---:|---:|---:|
| v0.0.37 | 1832 | 1239 / 1682 | 104 / 415 | 129762 / 155050 |
| `f564e6f` | 1650 | 1870 / 1909 | 123 / 190 | 107494 / 114699 |

中位数：个人页少 22,268 KiB（17.16%），冷启动多 631 ms（50.93%），回前台多 19 ms。两包均有系统优化资料，旧、新各 7 / 6 份 DEX，未压缩合计 75,079,036 / 63,156,096 字节。按冷启动退步继续排查，不用首次单次值或跨轮原值代替。

### 第五轮原物冷启动分段

[原包复验](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52828298627/artifacts/18273581524) · 取证 `5847d00`，产品 `f564e6f`、v0.0.37。沿用前述五轮默认安装测量与单位，再按旧新 / 新旧顺序交替四轮，最后两包均由临时系统预编译，单列相同交替测量。每批次启动都核对原包、进程及导航。

| 包 | 首次 | 冷启动 | 回前台 | 个人页 PSS | 默认交替冷启动 | 预编译交替冷启动 |
|---|---:|---:|---:|---:|---:|---:|
| v0.0.37 | 3515 | 1706 / 1928 | 336 / 632 | 121400 / 123072 | 1754.5 / 2104 | 1752.5 / 1967 |
| `f564e6f` | 2639 | 2533 / 2669 | 413 / 550 | 103448 / 103544 | 2551 / 2728 | 2077 / 2184 |

交替后默认安装启动中位差 796.5 ms，预编译后差 324.5 ms。默认系统状态旧 / 新分别 `verify` / `run-from-apk`，进程启动到 Activity 创建完成中位 911 / 1521 ms；都变为 `speed` 后同段 844 / 472.5 ms。[旧版](https://github.com/Hhhhenrry-HA/Dalapp/blob/fa3921de312f375f9b6eea2e9a925bf669fc288f/app/src/main/kotlin/com/henry/dalapp/MainActivity.kt)首帧仅含等待指示，[候选](../../native/mobile/product/src/main/kotlin/com/henry/dalapp/MainActivity.kt)首帧已包含首页导航。首帧与可操作时间分别报告。

### 第五轮原物首页可操作对照

[旧版先装](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52829865650/artifacts/18274101980) · 取证 `290ec8a`，产品、机器口径、五轮及交替四轮同上。增加系统强制对两包做相同校验（`verify`）的分组。先测默认安装，再统一校验，最后统一预编译（`speed`）。后两组只供定位，不能当成用户直接安装的结果。两包刚装后的可用空间分别为 5,402,292 / 5,232,708 KiB，状态与前次复核一致。

[独立测量](../../tools/cutover/android/HomeProbe.java)只在云端临时系统另装一个观察程序，不改受测 APK。默认及统一校验后各做六轮，旧新 / 新旧交替。用设备单调时钟从发出冷启动命令起计（含调度），至系统返回、找到可见且可点的「新建」按钮、点击并找到可点的「添加好友」菜单项。控件轮询间隔 32 ms，另有查询与界面响应开销。均为累计毫秒，中位 / P95（六轮最大值）。

| 包 | 首次 | 冷启动 | 回前台 | 个人页 PSS | 默认交替冷启动 | 统一校验交替 | 预编译交替 |
|---|---:|---:|---:|---:|---:|---:|---:|
| v0.0.37 | 1720 | 1314 / 1633 | 284 / 505 | 130360 / 156674 | 1315.5 / 1550 | 1465 / 1698 | 1464 / 1488 |
| `f564e6f` | 2037 | 1857 / 2018 | 150 / 561 | 107739 / 114933 | 2073 / 2122 | 1722.5 / 1897 | 1593 / 1605 |

| 包 | 状态 | 启动命令返回 | 新建可点 | 菜单打开 |
|---|---|---:|---:|---:|
| v0.0.37 | 默认 | 1244.5 / 1296 | 2470.5 / 2698 | 2793 / 2983 |
| `f564e6f` | 默认 | 1916.5 / 2028 | 2351.5 / 2553 | 2900.5 / 3010 |
| v0.0.37 | 统一校验 | 1190.5 / 1262 | 2496.5 / 2612 | 2836 / 2908 |
| `f564e6f` | 统一校验 | 1435 / 1529 | 1754.5 / 1971 | 2387.5 / 2462 |

默认安装：候选首页按钮可点中位早 119 ms，打开菜单中位晚 107.5 ms。统一校验后两项分别早 742 / 448.5 ms。首次、系统首帧、可操作、菜单响应分列；未创建新好友，结果只适用于空账户本次操作。

[候选先装](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52831783568/artifacts/18273528742) · 取证 `f56a551`。对调安装与首批五轮测量顺序，保留后续交替取样。安装刚完成时，候选为 `run-from-apk`、旧版为 `verify`。先装候选没有消除系统状态差异。

| 包 | 首次 | 冷启动 | 回前台 | 个人页 PSS | 默认交替冷启动 | 统一校验交替 | 预编译交替 |
|---|---:|---:|---:|---:|---:|---:|---:|
| v0.0.37 | 1469 | 1605 / 1759 | 320 / 362 | 128926 / 154320 | 1636.5 / 1870 | 1548.5 / 1823 | 1424 / 1592 |
| `f564e6f` | 4310 | 2165 / 2256 | 408 / 431 | 107645 / 115216 | 2341.5 / 2549 | 1865.5 / 1990 | 1757.5 / 1961 |

| 包 | 状态 | 启动命令返回 | 新建可点 | 菜单打开 |
|---|---|---:|---:|---:|
| v0.0.37 | 默认 | 1243 / 1333 | 2551 / 2914 | 2930 / 3304 |
| `f564e6f` | 默认 | 1913.5 / 1999 | 2432 / 2523 | 3017.5 / 3087 |
| v0.0.37 | 统一校验 | 1386.5 / 1473 | 2907.5 / 3028 | 3292 / 3380 |
| `f564e6f` | 统一校验 | 1446.5 / 1658 | 1849 / 1963 | 2496.5 / 2723 |

本组候选首次等待 4310 ms，默认安装按钮早 119 ms 可点、打开菜单晚 87.5 ms。统一校验后按钮和打开菜单分别早 1058.5 / 795.5 ms。两次均见系统校验条件不同，单独核对随单个 APK 完整安装的路径。

### 第五轮两包完整安装

[同机回执](https://github.com/Hhhhenrry-HA/Dalapp/actions/runs/52833520401/artifacts/18273964196) · 取证 `903e69b`。按[决定 #316](DECISIONS.md#316-安卓成品安装与首页可操作对照2026-12-31)，沿用[上一组](#第五轮原物首页可操作对照)候选先装和全部测量口径，显式要求完整安装。两个产品都返回 `Streamed Install`，安装后均为 `verify / install`。旧正式包无增量签名文件，本轮临时签名的新包及独立观察程序均有。观察程序沿用自动选择，实际返回 `Incremental Install` 和 `run-from-apk`。前两组默认安装方式未直接留存，只能确认当时两者系统校验状态不同。

| 包 | 首次 | 冷启动 | 回前台 | 个人页 PSS | 默认交替冷启动 | 统一校验交替 | 预编译交替 |
|---|---:|---:|---:|---:|---:|---:|---:|
| v0.0.37 | 1538 | 1233 / 1534 | 205 / 271 | 129367 / 155761 | 1385 / 1647 | 1379.5 / 1587 | 1333.5 / 1419 |
| `f564e6f` | 1751 | 1694 / 1870 | 202 / 416 | 74882 / 94479 | 1451.5 / 1858 | 1616 / 1686 | 1566.5 / 1651 |

| 包 | 状态 | 启动命令返回 | 新建可点 | 菜单打开 |
|---|---|---:|---:|---:|
| v0.0.37 | 默认 | 1266 / 1393 | 2569 / 2746 | 2843 / 3051 |
| `f564e6f` | 默认 | 1294 / 1634 | 1600 / 1862 | 2212 / 2532 |
| v0.0.37 | 统一校验 | 1341 / 1378 | 2552 / 2655 | 2922 / 3067 |
| `f564e6f` | 统一校验 | 1317 / 1453 | 1615 / 1680 | 2272 / 2406 |

完整安装、无手动编译：候选首页可点中位早 969 ms，菜单打开早 631 ms，个人页 PSS 少 54,485 KiB（42.12%）。系统首帧仍慢：分组冷启动中位多 461 ms、交替多 66.5 ms；回前台中位少 3 ms，P95 多 145 ms。保留首次、分组、交替、控制组和原始尾部耗时，不代替 ARM64 真机、长聊或非空资料下的验收。
