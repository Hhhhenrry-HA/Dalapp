# P3 Android 离线平台证据 · 2026-12-29

## 原版应用入口

Windows x64，按[原版入口](README.md#原版应用入口)构建，使用临时样本、桌面 JNI 和 Robolectric API 35。无设备、对外连接或真实密钥。测试 Application 与模型替身只在测试中；没有启动正式应用。结果为主机验证。

- `android.ps1 -Product -Tests` 通过，原版变体 3/3。Release 检查、未签名包、DEX、权限、16 KiB 对齐和逐项摘要均通过。入口 MainActivity；原聊天、圆环、服务、任务及本机桥在包内，独立面板和测试替身不在包内，无 INTERNET。两种 ABI 各包括宿主、AndroidX graphics 和 DataStore 计数库。宿主 arm64-v8a 8,896,568 字节、x86_64 8,933,368 字节。APK 44,562,461 字节，SHA-256 `9d9eb22153e6261951a59c54bd9028a2a81404f96e84f47c84f702f0aad7aac5`。
- [模型旅程](product/src/test/kotlin/com/henry/dalapp/mobile/ProviderJourneyTest.kt)：临时家、同名助手、两条 JNI 请求及重开，模型记录、请求名、档位、服务变更和删除。桌面 `jvm.ps1` 三组通过。Rust 格式检查、Release Clippy 全目标拒警告和离线测试仅就 kernel、resident、adapters、mobile、probe 五个相关包复验：191 通过，1 个子进程 worker 入口忽略。首次并发读测试失败，因唤醒早于完成日志；[夹具](../probe/tests/plans.rs)改成显式握手，保留逆序完成和原调用顺序断言，增加两次读取重叠断言。没有跑含监听的宿主套件。
- [原聊天页旅程](product/src/test/kotlin/com/henry/dalapp/mobile/OriginalProvidersTest.kt)：真实原页面、私聊圆环、草稿、跨助手和过时服务修订；前台服务与模型传输使用测试替身，原 AgentRunner、ContextCompactor、Room、LocalChat 连续三轮。每轮先显示半句，完整答复只落一条，退出运行状态，再手动压缩，原文仍可查。最终一次从模型返回至页面状态收到答复且运行结束为 123 / 86 / 101 ms；从末次摘要返回至应用摘要且运行结束为 179 / 158 / 205 ms。每轮摘要调用两次（整理旧内容、结合保留内容）；这是此样本调用数，不能当作每次固定次数。含测试调度和轮询，不是屏幕实际出帧耗时。测试驱动按帧推进呼吸灯。生成图在 `target/product/previews/`。

### 私聊追加对照

[长聊旅程](product/src/test/kotlin/com/henry/dalapp/mobile/HistoryJourneyTest.kt)先写入 128 轮中文问答，打开私聊后交替插入三条构造的摘要和三组新问答；以下从发起写入开始计时。前为原读取路径首次实跑，后为最终包同一段操作，单位 ms。列表收到指仓库观察流发出，包含写入；不含真实模型、网络、Compose 绘制或首次全量打开。

| 操作 | 写入返回（前 → 后） | 列表收到（前 → 后） | 重新构造的旧消息（条，前 → 后） |
|---|---|---|---|
| 摘要 | 124 / 114 / 106 → 57 / 15 / 11 | 279 / 217 / 213 → 82 / 22 / 16 | 256 / 259 / 262 → 0 / 0 / 0 |
| 回复 | 7 / 3 / 3 → 9 / 4 / 4 | 122 / 123 / 106 → 15 / 16 / 11 | 258 / 261 / 264 → 0 / 0 / 0 |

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
