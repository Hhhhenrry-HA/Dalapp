# Windows x64 宿主离线镜像自检（P3 / W02 片段）

**历史验证。** 下文使用当次[离线镜像和自检脚本](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/native/host/package)。当前桌面安装、更新和运行见[Windows 入口](../../windows/README.md)，不使用下列独立镜像。

## 复验

在原生 Windows x64 的 **未提权 PowerShell 7（7.1 或更高）** 中运行。需要已经存在的 Rust MSVC x64 工具链（指向含实际 `bin\cargo.exe`、`bin\rustc.exe` 的工具链目录，而非 rustup shim）、Cargo 的 crates.io sparse 缓存、MSVC x64 工具及 Windows SDK。缺失就失败；入口不安装、不下载、不使用开发终端环境。`-CargoCache` 指向原 Cargo home，仅从中读取 `registry\index` 和 `registry\cache` 的 crates.io sparse 目录；不读取 `config`、凭据文件、已有解包源码或任何 Dalapp 用户数据。

在仓库根目录运行（按本机已有工具位置调整；以下版本为本次复验用值）：

```powershell
$pf86 = ${env:ProgramFiles(x86)}
.\native\host\package\windows-image.ps1 `
  -RustToolchain "$env:USERPROFILE\.rustup\toolchains\stable-x86_64-pc-windows-msvc" `
  -CargoCache "$env:USERPROFILE\.cargo" `
  -Msvc "$pf86\Microsoft Visual Studio\2022\BuildTools\VC\Tools\MSVC\14.44.35207" `
  -WindowsSdk "$pf86\Windows Kits\10" `
  -SdkVersion '10.0.26100.0'
```

每次运行用全新的 `native/target/w02-<nonce>`。源码快照、锁文件、缓存、构建、中间镜像、测试配置和测试家均在其中。Cargo 以 `--frozen --offline --locked --release` 构建指定 x64 MSVC 宿主；不用既有 `target` 产物。仅当自检通过才输出 `native/target/w02-image-<nonce>`，stdout 给出镜像位置、工具版本、锁文件/源码/EXE SHA-256 和验证项目。源码摘要是快照文件相对路径（统一 `/`、按 ordinal 排序）、空格及 SHA-256 大写十六进制组成的行，以 LF 相连、不加末尾 LF。收据不是签名；离线构建不等于在所有工具版本上逐字节复现，也不是通用供应链或静态密钥审计。本入口不复制用户配置、密钥、PDB、DLL 或工具路径清单；对产物另验 x64 PE、平台 DLL 导入、调试记录和本机绝对路径痕迹。

自检从含中文和空格的隔离目录，仅从一份镜像执行；工作目录是该镜像，子进程只给 Windows System32 PATH 和临时用户目录，继承普通用户令牌。驱动用 `CreateNoWindow` 并重定向标准流，不打开前台窗口；没有修改产品的 PE 子系统，也未验证双击 EXE。实际用 `init` 创建自己的空家，用 `serve` 启动；经本机管道 `identify`，确认同时运行的另一 `serve` 和 `export` 都返回写锁拒绝。管道新建中文联系人和私有项目；按选择凭据导入文件，再用同一凭据换内容提交，要求返回 `stale`。停机必须收到回执并等到宿主零退出、管道不可达；之后重新启动，核对原家和同一联系人，按文件名搜索确认原版本号、版本身份与摘要，再停机。独立 `export` 验证联系人、来源身份、可读历史和原文件字节摘要；不是可启动的家或备份。整个过程不启动模型、不接入手机、设备、真实库或网络。

启动、读写、等待和退出有时间上限；出错仅清理本次启动的进程和生成目录。若进程清理失败，保留且报告该隔离目录，不继续递归删除。成功后只留经过验证的 EXE 镜像；临时家（包括本次自建的密钥与导出）不保留。

## 核对边界

参照 Kotlin [windowsImage/windowsImageTest](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/server/build.gradle.kts#L86-L117) 与 [WindowsImageSmoke](https://github.com/Hhhhenrry-HA/Dalapp/blob/2643715cb2c8b84af15301fe726de44b84e9b37e/server/src/test/kotlin/com/henry/dalapp/server/WindowsImageSmoke.kt)：保留镜像目录启动、受限环境、隔离数据、第二个宿主拒绝、重开身份和有界关停；Rust 不打包 JRE，且额外验证新建联系人、独立导出及物理写锁。这里的 PowerShell 是自检驱动，不是宿主运行时依赖。只在一台已有开发工具、但宿主子进程 PATH 已清空至 System32 的机器验证；不是在无开发环境的干净 Windows 用户/虚机安装，不覆盖登录重启、自启、手动启动已安装宿主、窗口、注册、卸载、更新或其他 P3 平台接管项，**不标记 [W02](../../../docs/dev/WINDOWS_DESIGN.md#验收) 完成**。

## 本机复验记录

- 2026-12-28：Windows NT `10.0.26300.0` x64 / PowerShell `7.6.11`，未提权令牌；Rust/Cargo `1.101.0`、MSVC `14.44.35207`、Windows SDK `10.0.26100.0`。
- 入口退出码 **0**。从新快照离线 Release 构建；镜像真实管道协议 `1`；空通讯录、并发写锁、中文联系人、项目导入、拒绝旧选择重写、原家重开后查到唯一原版本、两次回执与零退出以及停机后的独立导出全部通过。导出包含匹配的联系人与可读历史，文件摘要符合清单，且没有实时库、密钥或凭据校验值。测试配置、家、密钥、导出和构建中间物均已删除。
- PE 导入：`ADVAPI32.DLL`、`API-MS-WIN-CORE-SYNCH-L1-2-0.DLL`、`BCRYPTPRIMITIVES.DLL`、`CRYPT32.DLL`、`KERNEL32.DLL`、`NTDLL.DLL`。通过绝对路径痕迹和 CodeView/PDB 核对。
- PowerShell 语法检查通过；故意将缓存参数指向没有 registry 的目录，入口拒绝继续，并删除该次隔离工作目录。此负例不等于模拟整个系统或宿主卡死。

- 最初在 `request` 标准输入超时；先写请求再挂本次客户端的两路读取后，四工作线程下曾通过。本轮改动后同样上限先通过了一次，随后新快照再次遇到 `request stdin timed out`。**读写次序不足以彻底隔离常驻读任务。** 用两个无窗口临时进程读到 EOF 再回显、仅给驱动两个共享工作线程作对照：常驻进程两路 `ReadToEndAsync` 占住工作线程，客户端 2 秒内未完成写入，线程池有 1 项排队；同样输入改用[独立线程同步排空各管道](windows-image.ps1#L41-L47)，2 秒内完成，无排队项，输出与错误流均收到原字节。这能复现线程饥饿，不足以还原四线程那次的全部调度。修复不调整宿主、不延长等待、不重发。

- 修复后分别把自检驱动的共享工作线程上限设为 **2、4**（最小线程 2），各从新源码快照跑完整镜像自检，**2/2 通过**。两份独立构建的源码及 EXE 摘要相同。运行产物位于`../../target/w02-image-fd7d78ebeae349e1bb3165c57c132141/dalapp-host.exe` 与 `../../target/w02-image-e49fa2a8f2e3446b8cfa079d9d1dbd7a/dalapp-host.exe`，不纳入源码交付。

| 本次摘要 | SHA-256 |
|---|---|
| Cargo.lock | `14D52B4B9500CC423C7CD39DBF503F62C9F95C02DB4BB2B8044A1F616F6603D5` |
| 源码快照 | `6665AF136AD5837C5086EA66316985ABCC2D17CB0D7D5D7079B6F29BC577E10D` |
| 镜像 EXE | `E95DA525916286367F8B0742F032174E03B3EB61A34D131D7FDBB5CF0813B86D` |
