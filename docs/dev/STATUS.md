# 当前状态

最后更新：2026-12-11

## 已发布

- 最新提交 `09814fc`，共 10 个提交；推送到 `main` 会自动发布（见 AGENTS.md）。已提交代码的数据库版本是 3。
- 本文档之前的历史只能从 `git log` 还原，细节不全。

## 未提交的改动（全部测试 68 个通过，release 打包通过）

1. **供应商改为「供应商 + 多个模型」**：新增 `ProviderProfile`、`ProviderModel`；数据库 3→4 迁移（建 `provider_profiles`、`provider_models`，迁移旧 `model_presets` 后删表）。**迁移未发布**，发布前还能改。
2. **协议层拆分**：`ProviderAdapters.kt` 拆成 `OpenAiChatAdapter`、`OpenAiResponsesAdapter`、`AnthropicAdapter`、`GoogleGeminiAdapter`/`GoogleGeminiProtocol`、`ProviderTransport`、`ProviderProtocolRules`、`ModelCapabilities`、`DirectLlmClient`。
3. **Claude 别名与按版本的思考规则**：识别 `L/claude-opus-5-5`、`claude-opus-5.5`、Bedrock ID、日期后缀等。
4. **模型列表鉴权**：见 DECISIONS #1。
5. **Anthropic 模型列表分页**：见 DECISIONS #2。
6. **Anthropic 第二个缓存断点**：见 DECISIONS #3。
7. 供应商页、聊天页相应改动。

以上都只用模拟响应测过，没连真实官方接口或中转验证。

## 下一步

**Metro 验证**（DECISIONS #5），之后按 ARCHITECTURE「迁移顺序」重做架构。验证内容：

1. Kotlin 2.4.21 + AGP 9.4.0 + Metro 1.6.1 + `metrox-viewmodel-compose` 能否编译；
2. 把一个 ViewModel 改成注入，故意删一个依赖，确认编译期报错；
3. 开 R8 后 release 包能否正常运行。

主人尚未回复「可以开始验证」。

## 待主人决定

- 是否先提交当前未提交的改动，再开始架构重做（建议先提交，重做从干净的基线开始）。
- FEATURE_GAPS 里哪些功能要做、优先级。
- OpenAI Responses 是否发 `store: false`（之前讨论过，未定）。
- Milestone 3 目标（附件、联网、生图、语音、备份、Markdown、搜索）已在提交 `567a1d2` 完成；会话里的目标记录还停在 active，是否关闭。

## 暂不做

- 聊天请求 Bearer 鉴权（主人：没遇到）。
- 工具结果图片挪进 `tool_result`（DECISIONS #4）。
- 修改 LittleWhiteBox 代码（只做了分析）。
