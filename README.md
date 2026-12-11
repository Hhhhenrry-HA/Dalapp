<div align="center">
  <img src="docs/icon.png" alt="Dalapp 图标" width="100" />
  <h1>Dalapp</h1>

  私人单 Agent 原生 Android AI 工作台（Kotlin · Jetpack Compose · Material 3）
</div>

<div align="center">
  <img src="docs/img/poster.png" alt="Dalapp" width="840" />
</div>

## 下载安装

🔗 [前往 GitHub Releases 下载最新签名 APK](https://github.com/Hhhhenrry-HA/Dalapp/releases/latest)

安装后，应用内侧边栏底部支持自动检测 GitHub Release、弹窗查看更新内容并一键下载覆盖升级。

## 主要能力

- **多协议对话模型**：原生支持 OpenAI 兼容、OpenAI Responses、Anthropic Claude、Google Gemini 与 Vertex 中转，支持自定义网关、流式输出、思考块、多模态图片/文档与上下文压缩。
- **多后端绘图与改图**：原生支持 GPT Responses 绘图（含透明图与 GIF 动图）、Gemini 原生绘图、NovelAI V5、Comfly / ComfyUI 工作流与 OpenAI Images；支持在对话中直接引用历史图片改图并一键保存到相册。
- **单 Agent 工作流**：内置持久化记忆（Markdown）、可扩展 Skills、本地工作区与 Shell、SSH 远程环境与交互终端、联网搜索与网页抓取、MCP HTTP 工具、语音输入与朗读。
- **完整数据掌控**：全文消息搜索、加密密钥存储，以及支持原子回滚的完整 ZIP 备份与恢复。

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
