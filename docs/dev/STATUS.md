# 当前状态

最后更新：2026-12-12

## 分支与提交

- `main`：最新提交 `b66fc91`（开发文档），上一个 `0b7ec41`（供应商多模型、协议层拆分、Claude 版本规则、模型列表鉴权与分页、第二个缓存断点）。**均未推送**；推送到 `main` 会自动发布（见 AGENTS.md）。
- `spike/metro`：从 `main` 拉出，接入 Metro，见下。
- 数据库版本 4，3→4 迁移**尚未发布**，发布前还能改。
- 协议层改动只用模拟响应测过，没连真实官方接口或中转验证。

## 进行中：Metro 验证（分支 `spike/metro`，未提交）

结果见 DECISIONS #5。改动：

- 加入 Metro 1.6.1 插件与 `metrox-viewmodel-compose`。
- 新增 `app/.../di/AppGraph.kt`：全部单例依赖的提供方，加 ViewModel 工厂。
- `DalappApplication` 只剩创建依赖图；`DalappViewModel` 改为 `@Inject` 注入，删掉手写的 Factory。
- 68 个测试通过，release 打包通过。

**等主人在真机上装一次**：确认能启动、能聊天。通过后合并到 `main`，开始搭模块骨架。

## 下一步

1. 真机确认 `spike/metro` → 合并。
2. 按 ARCHITECTURE「迁移顺序」搭模块骨架、Navigation 3、设计系统。

## 待主人决定

- FEATURE_GAPS 里哪些功能要做、优先级。
- OpenAI Responses 是否发 `store: false`（之前讨论过，未定）。

## 暂不做

- 聊天请求 Bearer 鉴权（主人：没遇到）。
- 工具结果图片挪进 `tool_result`（DECISIONS #4）。
- 开 R8（DECISIONS #7，需先补 keep 规则并真机验证）。
- 修改 LittleWhiteBox 代码（只做了分析）。
