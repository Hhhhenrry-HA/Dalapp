# 当前状态

最后更新：2026-12-12（架构迁移 1–3 步完成）

## 分支与提交

- `main`：2026-12-12 已推送到 `origin/main`（仓库私有）。之后的提交**只在本地**，未推送；推送到 `main` 会自动发布，需主人同意（见 AGENTS.md）。
- Metro 已在真机上验证能启动、能聊天，`spike/metro` 已快进合并进 `main` 并删除。
- 数据库版本 4，3→4 迁移**尚未发布**，发布前还能改。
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

- 本机已装模拟器 `dalapp_test`（Android 35 Google APIs，x86_64），硬件加速用 Google 的 AEHD 2.2 驱动（2026-12-12 经主人同意安装，卸载：在驱动目录运行 `silent_install.bat -u`；安装包在 `E:\dalapp-dshtest\aehd`）。无窗口运行，冷启动约 30 秒。
- 启动：`D:\Android\Sdk\emulator\emulator.exe -avd dalapp_test -no-window -no-audio -no-boot-anim -gpu swiftshader_indirect -no-snapshot-save`（放后台）。
- 安装：`adb install -r app\build\outputs\apk\release\app-release.apk`。
- 操作：`. tools\ui.ps1` 后用 `Ui`（列出元素和坐标）、`Tap '文字'`、`TapXY x y`、`TypeText`（仅 ASCII）、`Key 4`（返回）、`Swipe`、`Shot 名字`（截图存 `.uitest/`，不入库）。
- 局限：不能输入中文；不能测真实模型回复（模拟器里没配真实密钥）。可用假模型：`node tools\dsh-verify\mock-llm.mjs` + `adb reverse tcp:47900 tcp:47900`，在模拟器里加「OpenAI 兼容」供应商，地址 `http://127.0.0.1:47900/v1`，任意密钥；消息含 `RUN_TOOL` 会触发 shell 工具审批。

### 2026-12-12 自测结果

- 输入栏：长模型名被省略，强度始终可见；浮层滑条拖到「低」后松手生效、浮层不关、胶囊同步；「切换模型」进列表；切到不支持思考的模型后胶囊不显示强度；权限菜单两项带说明、当前项打勾，切到完全权限后按钮高亮并有提示。
- 数据：发一条消息 → 在对话里切模型 → 消息仍在；杀进程重开 → 侧栏有该对话、记录仍在。
- 已修：开关行整行可点（模型能力、设置页、备份「包含密钥」），点文字即切换。
- 已修：冷启动后打开侧栏必弹键盘（3/3 复现，原因是抽屉打开时焦点落到搜索输入框）。侧栏改为「搜索聊天记录」入口，进搜索页才聚焦；搜索页同时匹配对话标题和消息内容。修后 0/3。
- 手感：主题换成 ``MaterialExpressiveTheme`` + ``MotionScheme.expressive()``（弹簧动效，与原项目一致）；开启系统预测性返回；强度滑条每跨一档轻震；侧栏对话列表增删/置顶有位移动画。
## 本机开发环境（2026-12-12 新电脑）

- JDK：Temurin 21（winget 安装，用户环境变量 `JAVA_HOME`）。Android SDK：`D:\Android\Sdk`（cmdline-tools + platform-tools，构建时 AGP 自动下载 platform 37.2 / build-tools 36）。
- 网络：Gradle 走 Clash 代理 `127.0.0.1:7897`，写在用户级 `~/.gradle/gradle.properties`，不入库。
- 签名：`local.properties` 指向本机临时测试密钥 `E:\dalapp-dshtest\local-test.keystore`（**不是正式密钥**，打出的包不能覆盖安装正式版）。正式包仍由 GitHub Actions 签。
- 这台电脑没有 `D:\rikkahub`。

## 远程模式技术验证：完成（2026-12-12）

- 7 项全部实测通过，结果、接口、协议要点见 [DSH_REMOTE.md](DSH_REMOTE.md) 第 3 节；决定见 DECISIONS #11、#12。
- 新增模块 `dsh-client`（纯 Kotlin）：`DshHttp`（登录、RPC）、`DshMux`（WebSocket 多路复用）、`DshConnection`（会话、审批薄封装）。8 个离线协议测试随 `gradlew test` 运行；7 个真实实例测试默认跳过。
- 测试实例：`tools/dsh-verify/start-dsh.ps1` + 假模型 `tools/dsh-verify/mock-llm.mjs`；数据在 `E:\dalapp-dshtest`（不入库）。

## 架构迁移（第 1–3 步）：完成（2026-12-12，本地提交未推送）

- 第一阶段（4 个提交）：`bf7b169` 拆 `agent-core`；`ebe5b6e` 设计系统模块；`53b3060` Navigation 3；`13d2d7e` 拆 ViewModel（切法见 DECISIONS #13）。
- 第二阶段（`cbf98a0`）：建 6 个独立功能模块（`:feature:chat`、`:feature:providers`、`:feature:memory`、`:feature:extensions`、`:feature:environment`、`:feature:settings`），只依赖 `:core:data` 与 `:core:designsystem`；拆分两个合并页面文件；公共 UI 组件进 `:core:designsystem`，`MediaServices` 进 `:core:data`；`:app` 只剩组装、外壳与更新（见 DECISIONS #14、ARCHITECTURE）。
- 测试：88 个全过（7 个真实 DSH 实例测试默认跳过），release 打包通过。
- 模拟器全流程自测通过（行为与改版前一致）：逐级返回、侧栏先关、子页面禁用侧栏手势；加供应商并拉取模型、流式回复、工具审批卡片与拒绝、搜索跳转到消息、侧栏对话列表、设置总页摘要、全部 9 个设置子页逐一打开、切主题、终端执行命令、工作区新建文件并引用到聊天。
- 一处细节变化：终端改由自己的 ViewModel 管，切换执行环境时自动断开（原来是选环境的函数顺手断开），效果相同。
- 顺带记录一个原有小现象（未改动，保持迁移行为不变）：聊天页软键盘展开时直接打开侧栏，软键盘不会自动收起，会遮住侧栏底部的「执行环境」和「设置」，后续可单独立项在打开抽屉时收起键盘。

## 下一步

1. 主人真机确认（本次本地提交推送发布前/后）：
   - 新输入栏手感（模型+思考强度合并胶囊、滑条浮层、权限菜单）。
   - 「切换模型不清空聊天记录」真机复测。
   - 架构迁移（Navigation 3 + 多模块 + 拆 ViewModel）真机日常回归。
2. 远程模式接入 UI：连接管理（粘贴登录地址）、会话列表、聊天页共用展示模型、审批卡片（见 DSH_REMOTE 第 1 节「现有代码需要改的地方」）。
3. 架构第 4 步：前台生成服务、Room FTS 消息搜索、Paging 3、拆分 `ChatScreen.kt` / `PresetsScreen.kt` 内部子组件。

## 待主人决定

- FEATURE_GAPS 里哪些功能要做、优先级。
- OpenAI Responses 是否发 `store: false`（之前讨论过，未定）。

## 暂不做

- 聊天请求 Bearer 鉴权（主人：没遇到）。
- 工具结果图片挪进 `tool_result`（DECISIONS #4）。
- 开 R8（DECISIONS #7，需先补 keep 规则并真机验证）。
- 修改 LittleWhiteBox 代码（只做了分析）。

- 侧边栏瘦身：只留新对话、搜索、对话列表、执行环境状态卡、版本更新与设置按钮。其余 11 个功能入口收进新的「设置」总页（模型与服务 / 智能体 / 工作区 / 通用 四组）。返回改为逐级返回（页面返回栈只在内存里，不持久化）。
