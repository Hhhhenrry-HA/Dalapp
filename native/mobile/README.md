# P3 · Android 隔离嵌入宿主

## 原版应用入口

云端验证按[决定 #281](../../docs/dev/DECISIONS.md#281-安卓候选云端验证2026-12-30)，手动目标 `android-candidate` 使用[候选入口脚本](verify-product.ps1)。下文独立面板的本机双架构说明不适用于原页产品候选。

[隔离装配](product/build.gradle.kts)使用 `com.henry.dalapp.localcandidate`，入口为原 MainActivity。构建与验证按[仓库规则](../../AGENTS.md#构建与验证)执行，历史离线命令仅供获准时复现。[候选入口](product/src/main/kotlin/com/henry/dalapp/MainActivity.kt)引用原设计系统及原页面资源。编译与运行依赖图由 `checkProductGraph` 检查。参见[安卓终态](../../docs/dev/ANDROID_END_STATE.md)及[本轮证据](EVIDENCE.md#原入口与共享内核)。

- [服务编辑器](product/src/main/kotlin/com/henry/dalapp/feature/providers/ProvidersViewModel.kt)和原聊天页使用[逐助手选择](product/src/main/kotlin/com/henry/dalapp/mobile/AssistantModels.kt)。原服务目录、选项归属和权限见[决策 #248](../../docs/dev/DECISIONS.md#248-每位助手在自己的私聊圆环里选模型2026-12-29)，新增模型见[能力建议](../../docs/dev/DECISIONS.md#268-新增模型的能力建议归-rust2026-12-29)。圆环和更多菜单指向原私聊，服务管理页不代选。
- [共享执行器的手机绑定](product/src/data/kotlin/com/henry/dalapp/storage/PrivateChat.kt)经同一 AndroidResident 读写主聊和工作，支持按原轮次续做、插话、停止、查回执、翻页和压缩。`frames(TurnRef)` 订阅单次运行，`DeviceMail.pending` 读取内核核对后的本机发件。主聊和工作在宿主里的关系见[架构](../../docs/dev/ARCHITECTURE.md#android-原页隔离候选发件工作和插话)。操作见[原页路径](../../docs/dev/MOBILE_UX.md#原页候选发件后台任务与插话)。
- [私聊圆环](product/src/chat/kotlin/com/henry/dalapp/feature/chat/ContextControls.kt)将压缩和新话题分开，删除记录移至好友资料，见[决定 #294](../../docs/dev/DECISIONS.md#294-私聊压缩与新话题2026-12-30)。[记忆提示](product/src/chat/kotlin/com/henry/dalapp/feature/chat/MemoryNotice.kt)读取 Rust 自动整理结果，提供原文跳转、费用核对和逐条撤销，取代逐份保存摘要的入口；见[决定 #296](../../docs/dev/DECISIONS.md#296-原文记忆与七天精简2026-12-30)和[操作路径](../../docs/dev/MOBILE_UX.md#原页候选新话题与自动记忆)。
- [后台唤醒](product/src/main/kotlin/com/henry/dalapp/MaintenanceWorker.kt)使用 WorkManager 的唯一单次任务，进入后台安排，长回复结束和唤醒完成后按 Rust 给出的下一到期时间补排。冷启动、进程内处理和系统唤醒共用[同一调度](../resident/src/pump/maintenance.rs)，空闲压缩与发送前补压见[决定 #295](../../docs/dev/DECISIONS.md#295-空闲压缩与发送前补压2026-12-30)。Room 仅供 WorkManager 保存系统任务；`checkProductGraph` 拒绝绕过 WorkManager 的 Room 依赖，聊天、记忆和处理进度均归 Rust。合批验收见[私聊压缩与记忆](EVIDENCE.md#私聊压缩与记忆待验)和[写代码长聊](EVIDENCE.md#写代码长聊待验)。
- [群聊](product/src/chat/kotlin/com/henry/dalapp/feature/chat/GroupBinding.kt)与[任务中心](product/src/chat/kotlin/com/henry/dalapp/feature/chat/TaskBinding.kt)共用此连接。参见[操作路径](../../docs/dev/MOBILE_UX.md#原页候选群聊与定时任务)与[数据归属和系统入口](../../docs/dev/ARCHITECTURE.md#android-原页隔离候选群聊与任务中心)。本机旅程用临时家和拦截响应。
- [网络页](product/src/main/kotlin/com/henry/dalapp/network/NetworkPage.kt)、联网搜索、图片生成、MCP 和浏览器用[同一套路由与授权](../../docs/dev/DECISIONS.md#272-手机网络外部工具和任务网页2026-12-29)。[线路、匿名网页和工具开关](../../docs/dev/DECISIONS.md#276-手机线路和网页读取2026-12-30)在 Rust 侧处理。默认无联网权限；获准构建可联网候选时用 `native/mobile/android.ps1 -Product -Tests -WithNetwork -ProxyArchive <本地组件包>`。组件和设备设置边界见[决定 #273](../../docs/dev/DECISIONS.md#273-手机的网络组件声音和外观2026-12-29)。
- 原设置中心进入语音、外观、答复交付。附件由系统选择器交给[当轮读取](../../docs/dev/DECISIONS.md#275-当轮附件和答复交付2026-12-29)。通讯录详情确认删除的影响见[决定 #274](../../docs/dev/DECISIONS.md#274-删好友与保留收件人的凭据2026-12-29)。
- [资料、记忆与技能](../../docs/dev/MOBILE_UX.md#原页候选资料记忆与技能)及[工作区](../../docs/dev/MOBILE_UX.md#原页候选好友工作区)使用同一 Rust 家，绑定和数据归属见[架构](../../docs/dev/ARCHITECTURE.md#android-原页隔离候选资料和工作区)。[设备发件](../kernel/src/outbox/local.rs)统一存件、交接和核对，页面不按显示状态推断是否重发。
- 退出路径：移除 `product/` 装配及 `android.ps1` 的 `-Product` 分支即可停用此入口；临时库与测试图不参与正式应用升级。未经批准不得复制真实数据或切换实现。

## 独立面板（底层探针）

候选应用 ID 为 `com.henry.dalapp.mobile`。[本轮离线验证记录](EVIDENCE.md)。独立 Gradle 工程只共用仓库版本目录，不接正式应用、旧 Kotlin 业务、P1 或 DSH，没有 `INTERNET` 权限、对外接单或内置模型替身。

## 本机面板旅程

1. [启动页](android/kotlin/PanelActivity.kt)只打开本机窗口，不把启动 Intent 的目标、URI 或指令交给宿主。解锁后明确选择在本机开始或打开原家；已有文件缺件时不显示重新建家来覆盖。退到后台让旧窗口票失效；关窗不关家，单独确认停止才取消后台唤醒并关闭会话。
2. [助手列表](android/kotlin/HomePanel.kt)读取此家的原联系人，可新建后直接进入[原私聊](android/kotlin/Conversation.kt)。按服务与模型实际可用性显示选择、发送和停止；默认没有绑定模型，只能读聊天和管理文件。收据不确定应先核对原记录，不替用户重发。此面板不是完整的产品消息页或系统级悬浮窗。
3. [工作文件](android/kotlin/DocumentPanel.kt)按助手选择项目或新建私有项目，查文件名、版本与大小。只读项目不提供保存。先给出新名称再打开 Android 文档选择器，只请求本地文档，要求返回临时读取授权。逐块复核授权，实际读取最多 8 MiB；用户确认助手、项目、名称和大小后再检查授权并保存已读的副本，不改原文件，不保留 URI，不自动覆盖同名文件。宿主在同一事务检查助手、项目修订、授权代次与文件基版；失效后重新选择。系统授权检查与 SQLite 提交不属于同一事务。
4. 助手申请写文件时，从原私聊点「查看助手的请求」。[核对页](android/kotlin/ReviewPanel.kt)列出助手、专属或共享项目、文件名、旧版与准备写入的全文和字节数；新建时没有旧版。可以返回、拒绝或仅同意这一笔。同意提交后仍要等原工作结果，不能把选择当作写入成功。离开窗口须重新查看，关窗不代替决定。
5. 对写文件的请求，只能同意内核能完整提供的[纯文本写入](../kernel/src/resources/tools.rs#L203)，旧版和新版各不超过 64 KiB。项目名有歧义、内容不适合展示或要求写入其他格式时只可拒绝或返回；同意时再次核对原目标与项目名。点击后目标已变就回原聊天核对，不自动重试。快捷回复和联系人列表均不能审批。
6. 助手准备把文件发到私聊时，另行[核对并接收交付](#转达与私聊交付)。同一条回答下可以分开查看这次交付和这次写入的文件。
7. 明确允许后台提醒后注册唯一周期工作，可再选择本次进程允许通知回复。关停或取消登记会撤销卡片。未获通知许可、频道关闭、有可见页面时不发系统通知；系统限制仍可能延迟或阻止投递。

### 转达与私聊交付

在原助手的私聊里，转达来的提问会标明来源。点「停止这个入口的转达」要再确认一次。已经收到的提问会保留，核对页先列出转达的原话。[进程内转达入口](android/src/com/henry/dalapp/mobile/MobileApplication.java#L149)由可信的本机代码签发；权限和收件人见[决策 #241](../../docs/dev/DECISIONS.md#241-转达工作统一回原私聊转达方只能提交2026-12-28)。候选没有接入外部系统助手。

点「查看助手的请求」，按顺序读完文字和各份文件的名称、版本与全文，再决定是否「允许发到这条私聊」。[交付核对](../kernel/src/resources/tools.rs#L219)限于可完整展示的文字和文本文件，合计至多 64 KiB。缺件、超限或不能展示时不给出同意按钮。拒绝发送会保留项目里已经写好的文件。

等这次工作完成并有有效交付后，点「查看这次交付的内容」。[交付页](android/kotlin/PrivateReply.kt)按回执顺序列出文字和文件，可直接「查看正文」或「另存到本机」。交付撤回后不能再凭回执下载；「查看这次写入的文件」仍按[原写入版本](android/kotlin/WrittenFiles.kt)读取。两处取件都核对长度和 SHA-256，查看正文严格按 UTF-8 读取。

[另存到本机](android/kotlin/SaveAttachment.kt)用系统「新建文档」选择位置，文件名只是建议。取消就回到交付页。窗口重新获得焦点后，按原回执和文件序号取回原件，通过校验才打开目标。每次写入最多 32 KiB，写下一块和刷新前复查窗口、解锁和写权限。没有写权限会提示换位置；中断时目标可能是空文件或只写了一部分，请先检查再决定是否重选。应用不保存目标地址、不自动重试，也不会因另存重新请求模型。

工作中断时，按[当前操作](android/kotlin/WorkRecovery.kt)处理。出现「查看可继续的工作」时可确认重试这一次失败的模型请求。出现「核对这次操作」时先查明外部结果，再记录已核实的回执；不会重复执行或补写回答。离开窗口后须重新核对。

### 前台网页交接

[前台入口](android/kotlin/ForegroundBrowser.kt)已能向当前聚焦的原私聊提议展示一份离线静态页。要求同一家、助手、工作和[主人发起的当前操作](../kernel/src/chat/runner.rs#L504)。主人可跳过，或打开后明确交回。页面未显示就不能交回；关闭、失焦、停止或撤回都不算交回。没有符合条件的原聊天时向调用方返回需要回到聊天，不排队等另一个窗口接手。

目前只有[主机测试](tests/android/PanelScreenTest.kt#L516)调用这个入口。仍需接上助手工具和后台提醒。对照[现有 BrowserHost](../../feature/chat/src/main/kotlin/com/henry/dalapp/feature/chat/browser/BrowserHost.kt#L44)，候选只重建静态内容，不提供多标签、站点登录、交互接管、上传、联网或 JavaScript。下方的待写网页预览独立于这条路径。

### 核对待写网页

联系人列表读取时，原私聊有请求的助手旁显示「等你确认」。这只是一条提示，不携带操作号、文件名和正文。点进助手、重新聚焦或从工作文件回来时，[私聊](android/kotlin/Conversation.kt)都向宿主重查这位助手最近的私聊工作，不拿旧列表或通知选定操作。点「查看助手的请求」，先核对助手、项目和原文。

对待写的 `.html` 或 `.htm` 可以点「预览网页排版」查看文字、标题、列表和表格。预览里没有同意或拒绝按钮。「返回核对原文」和系统返回都回到原操作的阅读位置，重新确认当前仍能完整核对，再由主人选择是否写入。实际写入的是待核对的原文，包括预览中不显示的内容；预览不是对文件的安全检查。目标已变、操作已失效或无法展示时，不从预览恢复批准权。

[文档生成](android/kotlin/StaticHtml.kt)用版本目录已有的 jsoup 解析，不把未经处理的字符串直接交给浏览器。只重建静态标签与转义文本，不复制任何属性、作者样式、表单、脚本、图片或外部来源。输入最多 64 KiB，正文遍历最多 2,048 个节点、深度 32，含固定样式的输出最多 128 KiB。没有可见文字或超限就请主人看原文，不提供截断版。[显示窗口](android/kotlin/ReviewPreview.kt)不允许脚本、跳转、联网或读取文件与内容地址，没有原生桥。失焦、暂停、熄屏或离开原操作即关闭；新窗口要重新从聊天进入。不会保存标签页、发给模型、触发写入或产生交付。这不是助手的前台网页工具。

### 拍照保存到工作文件

从原私聊打开「工作文件」，选一个可写项目，填入新名称（可以省略 `.jpg`），点「拍照」。没有系统相机时可改为选择已有文件。拍完先核对照片、助手、专属或共享项目、文件名和大小，再点「保存副本」。项目中保存的是原图，可能含时间、地点等信息；不会把照片发成消息。取消拍照、放弃预览或在确认前离开窗口都不会保存。

[系统相机入口](android/kotlin/CameraOutputProvider.kt)不申请相机或媒体库权限。非导出提供器只允许本次随机 URI 在解锁状态下打开一次写入，不接受读取、追加或替换目标。返回只认结果码，不读取外部回传的地址或缩略图。返回、取消或退出即撤销授权；撤销不保证让相机已打开的描述符失效。[面板](android/kotlin/PanelImport.kt)重新核对原项目、版本和权限后，最多读取 8 MiB 到内存，从同一份字节生成[有方向的缩略预览](android/kotlin/PhotoPreview.kt)，确认时只交这份快照。只接受可解码的 JPEG（最长边不超过 16,384 像素、至多 1 亿像素），不把解码成功当作文件安全审计。

输出暂存于候选应用专用缓存，正常返回在展示预览前删除；取消或出错同样清理。进程中断后不能继续写或恢复旧结果，残留文件在新进程首次拍照前清理。系统相机是否另存原图由该应用决定。文件选择与拍照都在准备和提交时由[内核](../kernel/src/resources/files.rs#L200)检查当前助手可见的全部项目名；出现重名就不能凭原选择保存。

### 在原私聊听答复

在一条已完成的文字答复下点「用系统语音朗读」。[朗读器](android/kotlin/PanelReader.kt)只把这条答复的可见原文分段交给 Android 系统语音，不把提问、草稿、工具步骤或附件传给它。可就地停止；滚动后仍能暂停、继续或停止。继续时从被打断的小段开头读。切换答复会结束前一次；换页、进入工作文件或核对页、退出私聊、失焦或锁屏都不自动续播。没有绑定模型也能听已有答复。

只使用系统当前声明不需要联网且已安装的音色，逐段复查；缺少、变化、初始化或播放失败时停止并提示。不调用模型或云端合成接口，不安装语音包，不保存音频或进度。系统语音由独立服务实现；检查其音色声明不等于审计第三方服务的实际网络行为。

### 在原私聊听写草稿

选好可用的模型后点输入框上方的「本机听写」。第一次只申请麦克风权限，允许后再点一次才开始。看到「请说话」再说，停顿后等手机识别，或点「说完了」。只有最后一次识别给出的首选文字才会追加到原来那份草稿；检查和修改后仍须自己点「发送」。听写会停止朗读，期间不能发送或同时朗读；取消、返回、失焦或锁屏都会结束采集，不把中间结果填进聊天。

[听写器](android/kotlin/PanelDictation.kt)只在 Android 12 起提供系统设备内识别且麦克风获准时启动；不调用普通识别器，不下载模型，不提供录音上传。系统结果到达时再检查本次窗口、权限、编辑器和原稿，拒绝过期或重复回调。缺少能力时提示改用键盘。退出聊天即丢弃本面板的临时草稿，不跨进程续录。

## 从应用内调用

- [MobileApplication](android/src/com/henry/dalapp/mobile/MobileApplication.java) 持有进程级会话，菜单、页面和系统作业只排队调用。首次初始化必须明确调用 `createHome()`，默认再次进入调用 `openHome()`。关闭页面不关家；明确 `stop()` 取消后台唤醒、清除候选通知并停止本地宿主。调用返回异步结果；界面在主线程异步接收，不要同步等待或在宿主线程上从回调再等待。[窗口](android/kotlin/PanelActivity.kt)通过 `fromView` 携带本次可见期票据提交 Resident 所有者意图；`exchange` 为可信应用内部接口，不得把原始意图接口暴露给网页、广播、对端或 IPC；窗口和系统作业的寿命不是工作回执。
- [OwnerVault](android/src/com/henry/dalapp/mobile/OwnerVault.java) 只在 `noBackupFilesDir/dalapp-mobile` 新建时随机产生 32 字节 owner，用当前 Android 用户下应用专属 AndroidKeyStore AES-GCM 密钥包裹。先写包裹记录，再建家。重开要求现有家、有效包裹记录和原 KeyStore 别名；任何缺件、损坏、解封或原家验证失败都不创建、不覆盖、不换钥。初始化中断可能留下不能打开的隔离目录；没有隐式修复或重置。owner 仅用于本地宿主，包裹密钥不可导出。系统非直接启动组件，未承诺首次解锁前可运行。
- [JNI](src/lib.rs) 用互斥单槽和非指针递增令牌实现进程内单实例。关闭先失效句柄，在不持槽锁的情况下等待 Resident 线程退出；完全释放 writer 前不允许重开。普通创建、重开及系统作业不安装模型端口，缺少选定/可用模型时发送被拒，不切换供应商、不生成回执。
- 两种导出只写 `noBackupFilesDir/dalapp-mobile/exports` 下由应用生成的独立目录，不自动分享或恢复。两者皆为明文；样本的 `seal` 要在样本之外可信保留，不是登录凭据或接管证明。候选移除前若要保留样本，须先由可信调用方处理；清除候选应用数据/卸载会删除其私有库和凭据，不会迁移正式家。
- [MobileWakeJob](android/src/com/henry/dalapp/mobile/MobileWakeJob.java) 是 WorkManager 的唯一周期 Worker，用 `KEEP` 去重；工作登记由 WorkManager 保存，不另存业务时钟、游标或授权。停止、过期或旧编号回调不能重开。Android 允许时注册可跨重启，不承诺精确唤醒或保活。
- 后台先读[待处理引用](../kernel/src/channels/notices.rs)，系统 `notify` 返回后才按原批确认。拿到系统调用返回不保证展示，进程被杀、权限变化或旧批失效可能没有可见通知；不把确认当作业务完成。默认卡仅显示通用提示，点开是不可变的启动入口，不自动执行意图。
- [快捷回复](android/src/com/henry/dalapp/mobile/NotificationReply.java)仅在明确开启、单条可回的原私聊答复时附带名字和一次性 RemoteInput。锁屏隐藏；动作仅进非导出接收器，目标只存在进程内。已撤销、过期、同名歧义、锁定、权限丢失、卡片被替换或进程重建都不能凭旧卡发消息；已接单、明确拒绝和待核对分开显示。不是审批入口。

## 显式绑定本进程模型传输

现有候选应用不带模型实现。只有可信应用代码能在明确停止后，通过 `provisionModelService(home, definition)` 调用 Home 的服务登记；这是独立管理入口，不是 `exchange` 意图。`definition` 只含 `id`、`revision`、`models`，模型只含 `name`、`window`、`reserve`、`tools`、`reasoning`。登记不安装传输。`openHomeWithModel(new ModelBinding(home, service, revision, protocol, transport))` 只重开已有家，核对家身份与当前有效服务修订，再用共享 `Ports::cancellable_stream` 装配一个回调。`models`/`choose`/`send` 仍只接受原 Resident 协议，不接受地址、请求头或回调对象。默认重开（含系统作业）不恢复回调，不从配置查找端点，也没有网络权限或 IPC。

[ModelBinding](android/src/com/henry/dalapp/mobile/ModelBinding.java) 在进程内最多允许一个正在执行的回调；它只接收共享适配器生成的操作号、可选模型资源名和请求字节。请求和返回的完整原始协议帧缓冲各最多 8 MiB，不是逐块下传到 Java；等待截止 10 秒，期间按至多 25 ms 的单次等待检查 Resident 停止信号。超时或停止会对回调发线程中断；回调不得重入或等待宿主，也不得将仍在运行的操作另开线程后提前返回。忽略中断的回调可能继续运行，但退出前仍占用全局槽，不会与新会话的回调并发。Java 异常、取消和缺失或不完整回执不证明远端未执行，绑定不会重发。协议解析和工作记录仍由共享内核负责。

## 可选 Linux 供包

默认候选 APK 不带 Linux 包；[AndroidLinuxPackages](android/src/com/henry/dalapp/mobile/AndroidLinuxPackages.java) 返回 `UNAVAILABLE`，不从其他位置查找。已有真正候选时，把 [发行工具](../distribution/release.py) 生成的精确 `apk/assets/dalapp-host-linux` 输入树与**独立可信**的清单 SHA-256 一起交给打包脚本；不能用从待核对 APK 自己算出的摘要当信任依据：

```powershell
.\native\mobile\android.ps1 -LinuxApkRoot $verifiedApkInput -LinuxManifestSha256 $independentManifestSha256
```

脚本用共享 `verify-assets` 验证精确树、固定格式清单和两个 Linux ELF，核验并暂存将入包的字节，从同一份固定清单生成 Java 索引。对齐后重新打开 APK，流式核对实际三个 ZIP 条目（路径、未压缩长度、SHA-256）；无供包时只允许 AndroidX 基线配置文件，不允许 Linux 资源或其他资产。Java 不重复实现 ELF 或清单解析：索引记录经过验证的两份摘要和长度，运行时仍须对照调用方独立的清单摘要，流式复核包内清单以及目标架构的固定资源。目标按可信调用方给出的 Linux `uname` 语义选择（`x86_64` / `amd64` 或 `aarch64` / `arm64`），不是手机自己的 ABI。只返回通过核对的架构、长度与摘要；不提取、执行、联网、读设备或作 SSH 部署。

供包探针不需要 Cargo 或 Android 设备。JVM 样本不是 ELF、不进 APK；负向脚本验证独立 pin 即便与非 ELF 文件的清单相符也拒绝入包：

```powershell
$out = 'native/mobile/target/linux-package-jvm'
New-Item -ItemType Directory -Force $out | Out-Null
& "$env:JAVA_HOME/bin/javac.exe" --release 8 '-Xlint:all,-options' -Werror -d $out `
  native/mobile/android/src/com/henry/dalapp/mobile/LinuxPackageAssets.java native/mobile/tests/LinuxPackageProbe.java
& "$env:JAVA_HOME/bin/java.exe" -cp $out com.henry.dalapp.mobile.LinuxPackageProbe
.\native\mobile\tests\android-assets-negative.ps1
```

## 离线复现（Windows）

需要缓存 Cargo 依赖、现成 Rust MSVC 和两个 Android target、NDK 28.2.13676358、Android SDK 37.2/Build Tools 36.0.0、JBR、已解包的 Gradle 9.6.0 和缓存的 AndroidX/Compose 依赖。`-Tests` 还需本地 Robolectric API 35 运行库和对应平台的原生图形运行库；API 35 目录可用 `-AndroidTestRuntime` 指定。只使用本机缓存，不由 wrapper 下载。构建产物在本目录 `target/`。

```powershell
.\native\mobile\jvm.ps1
.\native\mobile\android.ps1 -Tests
```

[Android 脚本](android.ps1)构建未签名 Release，核对 Kotlin/Java 入口、APK 内两种 ABI 的原生字节和对齐、DEX 不含测试替身。`-Tests` 同时从本次源码构建 Windows JNI 供主机联合测试。独立 [JVM 探针](jvm.ps1)开启 `-Xcheck:jni`，使用临时家与本地协议帧，不调用真实推理。

[既有代理 ABI 表](../../app/build.gradle.kts#L44-L49)列出 `arm64-v8a`、`x86_64`、`armeabi-v7a`、`x86`。本机只装了前两种 Rust Android 目标；后两种缺目标库，未打包、未确认能否退役。未实测 Android 系统的加载、密钥失效与解封、强停/回收、锁屏、JobScheduler、SystemUI、文件授权、语音服务和硬件。尚未接异地接单、应用内录音上传、代理和完整的[前台浏览器工具](#前台网页交接)；无真实模型、跨设备和正式应用权限 UX 验收。未启用 R8，正式接合时须核对 JNI 入口保留。没有安装、签名、部署或联网。
