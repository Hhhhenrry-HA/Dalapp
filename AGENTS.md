# Dalapp 开发须知

开工前先读 [docs/dev/STATUS.md](docs/dev/STATUS.md)：当前进度、未提交改动、下一步都在那里。
收工前必须更新它；做出的决定记入 [docs/dev/DECISIONS.md](docs/dev/DECISIONS.md)。

## 产品边界

Dalapp 是从零开发的个人 AI 助手系统。以[产品蓝图](docs/dev/BLUEPRINT.md#1-产品定位)和本仓库实现为准。设计交互时先确认：用户在和谁说话，哪台设备执行，历史和权限归谁？

- 每位助手只有一条持续的私聊。群聊邀请已有助手参加，不复制身份，也不合并私聊。
- 手机和 VPS 是助手的运行位置。不要把设备连接当成助手授权，也不要让本机助手依赖服务器。
- [DeepSeek Harness 网页](docs/dev/DSH_REMOTE.md#现行入口与边界)是独立入口。涉及会话、工具和审批时，先分清是 Dalapp 助手还是官方网页。

**Dalapp v1.0 前不保留向后兼容包袱。** 改动时同步移除被取代的实现，审查标准见[决策 #91](docs/dev/DECISIONS.md#91-v10-前不保留向后兼容包袱2026-12-19)。

## 文档

| 文件 | 内容 | 什么时候更新 |
|---|---|---|
| [docs/dev/BLUEPRINT.md](docs/dev/BLUEPRINT.md) | 产品定位、技术路线与分项验收目标 | 长期方向或阶段目标变更时 |
| [docs/dev/STATUS.md](docs/dev/STATUS.md) | 当前进度、未提交改动、下一步、待主人决定的事 | 每次收工 |
| [docs/dev/DECISIONS.md](docs/dev/DECISIONS.md) | 已定的技术决定及依据，按时间追加 | 每次做决定 |
| [docs/dev/ARCHITECTURE.md](docs/dev/ARCHITECTURE.md) | 现状结构与目标结构 | 结构变化时 |
| [docs/dev/MOBILE_UX.md](docs/dev/MOBILE_UX.md) | 移动端交互与系统入口 | 用户流程变化时 |
| [docs/dev/DSH_REMOTE.md](docs/dev/DSH_REMOTE.md) | 官方 DSH 网页接入、连接与验证 | 接入方式或验证结果变化时 |

一个事实只写在一个文件里，其他地方链接过去。

## 构建与验证

日常编译、测试默认交给 GitHub Actions 的 `Verify Dalapp`。本机默认只改代码、做轻量检查和查看云端结果。需要本机重编译、跑测试或开模拟器时先与主人确认。

获准推送后使用非 `main` 开发分支，按提交 SHA 确认测试、未签名 Release 和 Debug 构建结果。未推送或未跑完时明确标记云端待验证。验证流程不使用正式签名密钥，不发版。调试包仅供测试，独立应用 ID，临时签名可能随运行变化。具体步骤见 [verify.yml](.github/workflows/verify.yml)。

## 发布

`.github/workflows/release.yml` 在推送到 `main` 时自动打包发布（只改 `docs/**`、`README.md`、`LICENSE` 的推送不触发）。**推送前必须得到主人同意**。
