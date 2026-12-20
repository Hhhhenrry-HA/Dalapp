<div align="center">
  <img src="docs/icon.png" alt="Dalapp 图标" width="100" />
  <h1>Dalapp</h1>

  私人 AI 工作台：手机独立运行，也可使用自己服务器上的助手（Kotlin · Jetpack Compose · Material 3）
</div>

<div align="center">
  <img src="docs/img/poster.png" alt="Dalapp" width="840" />
</div>

## 下载安装

🔗 [前往 GitHub Releases 下载最新签名 APK](https://github.com/Hhhhenrry-HA/Dalapp/releases/latest)

安装后可在应用内检查和下载更新。开发版的当前数据格式及不支持旧版时的处理见[存储与便携备份](docs/dev/ARCHITECTURE.md#存储与便携备份)；遇到本机数据无法打开的提示，不要清除应用数据或卸载。

## 主要能力

以下按当前开发工作区说明；已发布 APK 的范围见[更新说明](docs/releases/)。

- **模型对话**：本机支持 OpenAI 兼容、OpenAI Responses、Anthropic Claude、Google Gemini 与 Vertex 中转，可使用自定义网关、流式输出、多模态输入和上下文压缩。
- **本机助手**：点名字继续对话。每位助手有自己的设定、Markdown 记忆和工作区；可使用技能、MCP、联网工具、语音和绘图与改图服务。手机调度的实现及验收情况见[本机定时任务](docs/dev/ARCHITECTURE.md#本机定时任务2026-12-19)。
- **自己的设备**：从「设备管理」手动浏览 SSH 文件或打开终端；要让本机助手使用该服务器，需核对指纹并单独授权。也可在已配对、安装 Dalapp 的 Linux 设备上创建助手；其现行能力和限制见[服务器架构](docs/dev/ARCHITECTURE.md#dalapp-服务器上的助手2026-12-19)。
- **独立的 DSH 网页入口**：登录 DeepSeek Harness，继续该设备上的 DSH 会话。不把 DSH 会话导入 Dalapp 聊天。
- **本机数据**：可搜索本机助手对话、使用 ZIP 便携备份。任务日志、工作区文件和授权不随备份带走；详见[备份范围](docs/dev/ARCHITECTURE.md#存储与便携备份)。

## 本地构建

```bash
./gradlew test               # 运行全部 JVM 单元测试
./gradlew :app:assembleDebug # 构建 Debug APK
```

## 许可协议

本项目自有源码、UI 设计、品牌资产与 Agent 技能采用 **[Koma 署名—非商业使用许可 1.0](./LICENSE)**：

- **允许**：个人非商业自用、学习研究，以及在保留原作者署名与原始出处的前提下进行非商业二改与分享。
- **禁止**：任何形式的商业用途，以及去署名套壳、换皮分发或伪装原创。
- 项目中使用的第三方开源依赖库仍遵守其各自原有的开源协议。
