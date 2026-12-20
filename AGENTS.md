# Dalapp 开发须知

开工前先读 [docs/dev/STATUS.md](docs/dev/STATUS.md)：当前进度、未提交改动、下一步都在那里。
收工前必须更新它；做出的决定记入 [docs/dev/DECISIONS.md](docs/dev/DECISIONS.md)。

## 两个仓库，别搞混

| 路径 | 是什么 |
|---|---|
| `D:\dalapp` | **Dalapp 本体**，所有开发都在这里 |
| `D:\rikkahub` | 原项目（RikkaHub 改版，包名也改成了 `com.henry.dalapp`）。只用来对照功能和协议，**不改、不抄代码** |

目标是**超越原项目**：原项目背着兼容包袱和旧架构，Dalapp 用最新技术和架构重做，不是做一个缩水版。

**Dalapp v1.0 前不保留向后兼容包袱。** 改动时同步移除被取代的实现，审查标准见[决策 #91](docs/dev/DECISIONS.md#91-v10-前不保留向后兼容包袱2026-12-19)。

## 文档

| 文件 | 内容 | 什么时候更新 |
|---|---|---|
| [docs/dev/BLUEPRINT.md](docs/dev/BLUEPRINT.md) | 长期产品定位、唯一技术路线、验收目标与分阶段路线图 | 长期方向或阶段目标变更时 |
| [docs/dev/STATUS.md](docs/dev/STATUS.md) | 当前进度、未提交改动、下一步、待主人决定的事 | 每次收工 |
| [docs/dev/DECISIONS.md](docs/dev/DECISIONS.md) | 已定的技术决定及依据，按时间追加 | 每次做决定 |
| [docs/dev/ARCHITECTURE.md](docs/dev/ARCHITECTURE.md) | 现状结构与目标结构 | 结构变化时 |
| [docs/dev/FEATURE_GAPS.md](docs/dev/FEATURE_GAPS.md) | 与原项目的功能差距 | 补上或放弃某项时 |
| [docs/dev/DSH_REMOTE.md](docs/dev/DSH_REMOTE.md) | 远程模式：接入 DSH 的设定、已验证、待验证、参考项目 | 验证出结果或设定变化时 |

一个事实只写在一个文件里，其他地方链接过去。

## 构建与验证

日常编译、测试默认交给 GitHub Actions 的 `Verify Dalapp`。本机默认只改代码、做轻量检查和查看云端结果。需要本机重编译、跑测试或开模拟器时先与主人确认。

获准推送后使用非 `main` 开发分支，按提交 SHA 确认测试、未签名 Release 和 Debug 构建结果。未推送或未跑完时明确标记云端待验证。验证流程不使用正式签名密钥，不发版。调试包仅供测试，独立应用 ID，临时签名可能随运行变化。具体步骤见 [verify.yml](.github/workflows/verify.yml)。

## 发布

`.github/workflows/release.yml` 在推送到 `main` 时自动打包发布（只改 `docs/**`、`README.md`、`LICENSE` 的推送不触发）。**推送前必须得到主人同意**。
