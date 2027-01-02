# 好友的声音、外貌与聊天表达

> 用户旅程与验收标准保留。下文的实现记录、链接和进度为原版基线，当前进度以[交接](STATUS.md#当前交接)为准。

2026-12-24 · **已确认，四批代码已落地，尚未构建或实机验收。** 范围是手机与 VPS 好友在私聊、群聊里的日常回复。这里的「主动」指好友在一次回复中自己选择表达方式，不新增后台唤醒或主动发起对话。实现边界见[决策 #174](DECISIONS.md#174-好友资料与一次有序答复2026-12-24)，验证状态见[当前交接](STATUS.md#当前交接)。

## 先验收一段聊天

1. 主人打开小白的「好友设定」，看到名字、性别、声音、外貌、身份、性格。三项新增资料都可以不填。没有配置服务时仍能写外貌、存参考图、浏览收藏；需要试听或试画时，明确指出去哪配置、在哪台设备生效。
2. 主人问「你在干嘛？」。小白可以只打字，也可以先说「不要笑我」，发一张自己在厨房的照片，再用语音说「鸡蛋又煎糊了」。不用主人先说「生成图片」或「把这句话转成语音」。聊天里看不到绘图参数、工具卡或事后总结。
3. 主人长按这张照片，选择「设为外貌参考图」，核对目标好友后保存。下次小白出镜保留辨识特征，衣服、姿势和环境可以变。让她只拍锅里的鸡蛋时，不带她的脸。没设过外貌时可先由好友构想，不自动写入长期资料。
4. 主人从「我的音色」给小白和老陈选不同的声音，点名两人在群里说晚安。每人按自己的声音回答；点文字朗读也按发言人选声。换音色后旧语音仍播放原录音。
5. 主人重开聊天追问「刚才你说什么？」「上一张图里是谁？」。好友能接上已发出的内容，能引用原图；看不到原图的模型只依据已知信息回答，不把计划画的内容当成看图结果。

## 立项时的约束（实施前）

| 现有实现 | 对方案的约束 |
|---|---|
| [好友设定](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/feature/memory/src/main/kotlin/com/henry/dalapp/feature/memory/ProfileScreens.kt#L98-L150)共用页面；[手机保存](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/data/src/main/kotlin/com/henry/dalapp/storage/DalappRepository.kt#L322-L352)核对原值，[VPS 编辑](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/feature/memory/src/main/kotlin/com/henry/dalapp/feature/memory/HostedMemoryEditor.kt#L87-L104)还核对修订号。 | 扩展同一份好友资料。改名、改模型、审批人设变更，都不能用旧字段覆盖新设定。 |
| [Fish 音色库](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/feature/settings/src/main/kotlin/com/henry/dalapp/feature/settings/SpeechSettingsScreen.kt#L168-L184)选用写入全局草稿；[聊天朗读](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/feature/chat/src/main/kotlin/com/henry/dalapp/feature/chat/ChatSpeech.kt#L125-L158)读取当前服务；[合成工具](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/runtime/src/main/kotlin/com/henry/dalapp/agent/SpeechTool.kt#L20-L59)允许指定音色。 | 复用选择器和合成服务，增加明确的选用对象；好友说话时不开放任意换声。 |
| [绘图渠道](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/runtime/src/main/kotlin/com/henry/dalapp/agent/ImageGenClient.kt#L89-L103)中，GPT 绘图（Responses）和 Gemini 原生支持参考图。[原图校验](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/runtime/src/main/kotlin/com/henry/dalapp/agent/ImageGenClient.kt#L297-L312)拒绝不支持的请求。 | 先用这两个渠道做出镜闭环。不能把普通参考图、角色主图和聊天里的最近一张图混用。 |
| [主循环](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/runtime/src/main/kotlin/com/henry/dalapp/agent/AgentRunner.kt#L233-L251)记录工具结果，只有结束型调用成功才直接收尾。[本机可选交付](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/runtime/src/main/kotlin/com/henry/dalapp/agent/DeliverResponseTools.kt#L57-L94)要求文字正文，[群聊点名](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/runtime/src/main/kotlin/com/henry/dalapp/agent/GroupTurn.kt#L132-L166)另有结束路径。 | 将多媒体作为最终答复，不依赖先生成文件再让聊天模型补一句，也不强迫开启本机交付设置。 |
| [私聊记录](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/model/src/main/kotlin/com/henry/dalapp/agent/AgentContracts.kt#L202-L249)和[群发言](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/model/src/main/kotlin/com/henry/dalapp/agent/GroupThread.kt#L91-L97)分开保存正文和附件。[群界面](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/feature/chat/src/main/kotlin/com/henry/dalapp/feature/chat/GroupChatScreen.kt#L397-L407)正文排在附件前；[历史投影](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/model/src/main/kotlin/com/henry/dalapp/agent/HistoryProjector.kt#L85-L90)跳过无正文、无调用的助手记录。 | 单改界面无法保序。消息、历史、摘要与重答都要识别纯媒体。 |
| [服务授权](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/host/src/main/kotlin/com/henry/dalapp/host/HostServiceKind.kt#L8-L22)按设备和服务分开；[群交付](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/core/runtime/src/main/kotlin/com/henry/dalapp/agent/GroupTurn.kt#L178-L218)按工具回执筛选；[VPS 下载](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/server/src/main/kotlin/com/henry/dalapp/server/ServerGroups.kt#L66-L83)复核原运行。 | 扩展明确可公开的成品范围，不把所有附件都当作群消息。沿用已有授权、私有存储、回执和中断取回机制。 |

## 目标结构

### 好友拥有什么

- **性别**：未设定、男、女或自定义。写入本人身份上下文；可以辅助筛选音色，不推断长相或强制选择声音。
- **声音**：跟随默认，或绑定特定服务的音色。Fish 从收藏选，OpenAI 兼容服务用其预设或自定义音色。选用页明确显示「给小白使用」与「设为默认」的区别。收藏只是本机通讯录式的索引；改名、移出收藏不解除绑定。未绑定才用默认；渠道不匹配时保留绑定并提示切换或重新选择，不把旧 ID 发给新服务。系统朗读仍是手机功能，不能充当语音消息。
- **外貌**：一段固定描述，最多四张参考图，可设主图、替换、移除、试画。来源是相册、明确选择的头像副本、聊天图片或试画结果。确认前只作预览。保存后是好友独立持有的素材；清聊天、换头像、清缓存不应改变它。换图失败保留旧图，移除及删除好友时清理不再引用的素材。
- **权限**：主人直接编辑。好友可像现有人设一样提议修改性别和外貌文字，核对差异后才写入；绑定音色、选择照片和跨设备提供素材只由主人操作。图片和语音可分别跟随聊天权限、允许、每次询问或不允许。询问时按整条回复合并告知生成数量与服务；合照、主图附加费用及不支持参考图时改用文字都要单次确认。

### 一次回复如何产生

1. **先确定能力。** 按本轮发言人、宿主、当前模型、已授权服务和可用资料计算。普通文字保持流式。支持结构化调用的模型可直接提交有序的最终答复；无此能力时保留文字聊天，不从正文、代码块或用户粘贴内容中解析执行指令。
2. **模型给内容，程序绑定身份。** 文字段给正文；语音段给台词及渠道支持的语气、语速；图片段给场景、镜头以及谁实际出镜。首批区分本人出镜与无人脸绑定，两者都能独立出图。聊天模型不接触密钥、音色库、私有路径或参考图原件。程序只给出镜者附加固定特征，参考图直接交给获准的绘图服务。衣着、动作、表情跟随场景。
3. **统一收尾。** 借用现有模型协议的结构化调用能力传递有序段落，作为本次最终回复处理，不新增一个需要回传结果再续写的工作工具。普通聊天按需使用；本机开启交付模式时由原交付入口承载同一结构；群内需点名时共用同一正文结构并保留点名审批。一次只能有一个终稿，不能与未完成的工作混在同批执行。保留专业绘图、改图、制作配音文件的工具路径，与日常表达共享底层客户端。
4. **再生成和提交。** 模型输出完整后先校验整条回复、权限、生成次数和参考图，再请求媒体服务。每条最多一次出图、一次语音合成，文字可穿插。确认时提示可能计费，不把请求次数当作价格。按模型给出的顺序占位，先完成的语音不越过前面的图片。生成期间可停止；不对半截输出、恢复订阅或浏览历史启动生成。普通成功路径不再调用聊天模型总结。
5. **只保存实际交付。** 一次回复一个稳定标识，内部为有序文字段和附件引用。语音原文随音频保存，图片与音频沿用现有附件存储。界面可分成多个气泡，但未读、通知、引用、重答版本和群点名按一次回复处理。历史、搜索、摘要和上下文预算共用同一内容顺序；语音原文只出现一次，朗读只读文字段。纯图也保留可定位的图片记录，不把绘图参数当公开正文。
6. **部分失败有明确出口。** 私聊已成功的内容保留，失败处说明原因；语音失败可查看台词。结果未知时先核对，不能自动再付费。下载失败只重取原件。群聊正常回复整条公开，中断时成功媒体按原规则由主人确认是否单独公开；不发布草稿、不重复点名。重新生成与重新下载须清楚区分。

### 数据与模块边界

| 所有者 | 负责什么 |
|---|---|
| 好友所在设备 | 手机好友由本机持有，VPS 好友由对应服务器持有。按设备与好友标识解析资料，不按名字或当前打开的聊天找人。参考图分块传输、校验后才替换；给 VPS 好友保存前明确说明目标设备。改服务、改权限、换绑时重新核对，不能擅自改到另一设备生成。 |
| 语音与绘图设置 | 维护服务、凭据、默认值、本机收藏。好友只存音色绑定，不复制凭据或收藏别名。文字朗读在手机执行，按消息作者解析绑定；语音气泡播放已存成品。服务撤权不删除旧消息。 |
| `core:model`、`core:runtime` | 前者定义实际交付的有序段落与历史投影；后者负责当轮意图校验、渠道能力、生成及收尾。只保留必要的已提交结果和已有恢复记录，不新增第二套消息库；输入草稿、试听、试画与生成进度不是长期档案。 |
| `core:data`、`core:host`、`server` | 本地事务、远端协议、按好友保存、媒体读取与清理。手机备份包含本机好友的资料、绑定和已保存参考图，范围在导出前列明；不带 VPS 好友、本机收藏或语音密钥。历史格式只在受支持的升级/导入入口一次转换；手机与 VPS 配套升级，不清库、不靠新旧结构双写。 |
| `feature:memory`、`feature:settings`、`feature:chat`、`app` | 分别承接资料、服务、消息与路由。由应用传递选择目标和返回结果，避免功能模块互相依赖。复用[图片和语音组件](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/feature/chat/src/main/kotlin/com/henry/dalapp/feature/chat/ChatAttachments.kt#L173-L206)，不复制播放器或音色库。 |

## 执行与验收顺序

| 批次 | 能交到主人手里的结果 | 关键验收 |
|---|---|---|
| 1 · 手机私聊先发图 | 先定有序回复与资料归属，完成性别、外貌、试画、聊天图设为参考图。先接已有的 GPT 绘图和 Gemini 原生。 | 文→图→文、纯图都能接着聊；自拍带人、食物照不带人；重启、换头像、清原聊天不丢设定。纯文字流式不退化。 |
| 2 · 每人有自己的声音 | 接通 Fish 收藏与 OpenAI 音色、本人语音、文字朗读和混排。 | 同名好友不串声；语音可单发；图慢于语音仍保序；自动朗读不复读台词；改声后旧录音不变；非文字消息能搜索、重答、恢复备份。 |
| 3 · VPS 与群聊 | 扩展原协议、资料保存、公开事件、下载、授权及中断取回。 | 手机与 VPS 各一位同名好友并行发言；每人一条答复、一次计未读；断线恢复不重复扣费或点名；撤权、换绑、并发编辑、私有素材隔离可验证。 |
| 4 · 渠道与合照 | 对照小白X补 NovelAI 角色主图、OpenAI Images 编辑接口；按渠道能力处理多人合照。 | 只取获准且实际出镜者的资料，明确提示额外计费；不支持参考图的渠道明确选择仅文字或换渠道，不静默忽略图片。跨设备合照需单独确认素材去向，入群不算授权。 |

先用可控的模拟服务验证请求次数、乱序、部分失败、停止、恢复和原件访问；再按授权分别验证真实模型协议、语音/绘图服务、手机和 VPS。首轮不做生日、服装库、多形态、自动学习外貌、后台主动发言或工作工具重写。
