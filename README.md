<div align="center">
  <img src="docs/icon.png" alt="Dalapp 图标" width="100" />
  <h1>Dalapp</h1>

   你的个人 AI 助手，住在手机、Windows 电脑或自己的服务器上。
</div>

<div align="center">
  <img src="docs/img/poster.png" alt="Dalapp" width="840" />
</div>

点开一位助手，就能接着上次的话聊。换个话题也不用新建会话。想听听几位助手的意见，可以把他们拉进同一个群，@ 想请来回答的成员。

你可以把选中的文字、图片或文件分享给助手。助手不会自己打开其他手机应用，替你读消息或点发送。详见[手机应用代操作的边界](docs/dev/BLUEPRINT.md#手机应用代操作)和[跨设备与工作能力规划](docs/dev/BLUEPRINT.md#产品路线)。

## 下载安装

[前往 GitHub Releases 下载](https://github.com/Hhhhenrry-HA/Dalapp/releases/latest)。Android 8.0 及以上的 64 位手机使用同一份 APK；Windows x64 安装 MSI。VPS 可通过手机的 SSH 设备管理安装，网页由 VPS 宿主提供。

使用历史版本的用户请先核对[迁移顺序](docs/dev/IMPLEMENTATION_PLAN.md#现行交付顺序)。若好友、原聊天或文件无法打开，请保留应用和设备上的资料，不要卸载或清除数据。

## 主要能力

以下按当前开发工作区说明；已发布 版本 的范围见[更新说明](docs/releases/)。

- **模型对话**：本机支持 OpenAI 兼容、OpenAI Responses、Anthropic Claude、Google Gemini 与 Vertex 中转，可使用自定义网关、流式输出、多模态输入和上下文压缩。
- **本机助手**：直接在 Android 上运行，不需要额外安装 Linux 环境或配置 VPS。每位助手有自己的设定、Markdown 记忆和工作区；可使用技能、MCP、联网工具、语音和绘图与改图服务。
- **自己的设备**：从「设备管理」手动浏览 SSH 文件或打开终端；要让本机助手使用该服务器，需核对指纹并单独授权。也可在已配对、安装 Dalapp 的 Linux 设备上创建助手；其现行能力和限制见[服务器架构](docs/dev/ARCHITECTURE.md#linuxvps-宿主)。
- **跨设备协作**：手机与 VPS 上的助手在同一列表里。可以让助手把工作委托给另一位，也可以邀请他们参加群聊。群消息与各自的私聊分开保存。
- **兼容 DeepSeek Harness**：从设备管理打开官方 DSH Web，继续原有会话。Dalapp 优化手机上的连接、重连和触控体验，DSH 的会话与审批仍由 DSH 管理。
- **本机数据**：可以[导出可读资料或创建加密备份](docs/dev/ARCHITECTURE.md#数据与升级)。恢复副本用于独立核对，不覆盖正在使用的助手，不自动恢复授权。

## 工程入口

[共享内核与宿主](native/README.md) · [安卓应用](native/mobile/README.md) · [Windows 安装与更新](native/windows/README.md) · [VPS 部署](native/distribution/README.md) · [共享前端与契约](docs/dev/ARCHITECTURE.md#构建与契约)

构建、测试和发布按[仓库开发规则](AGENTS.md#构建与验证)执行。实际验收结果见[交接](docs/dev/STATUS.md#当前交接)。

## 许可协议

本项目自有源码、UI 设计、品牌资产与 Agent 技能采用 **[Koma 署名—非商业使用许可 1.0](./LICENSE)**：

- **允许**：个人非商业自用、学习研究，以及在保留原作者署名与原始出处的前提下进行非商业二改与分享。
- **禁止**：任何形式的商业用途，以及去署名套壳、换皮分发或伪装原创。
- 项目中使用的第三方开源依赖库仍遵守其各自原有的开源协议。
