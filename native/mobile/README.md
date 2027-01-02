# Dalapp Android

[根 Gradle 工程](../../settings.gradle.kts)只有两个模块。[应用](product/build.gradle.kts)从 [MainActivity](product/src/main/kotlin/com/henry/dalapp/MainActivity.kt) 启动；[设计系统](product/design/build.gradle.kts)提供 Compose 组件和资源。两种 ABI 合成同一个安装包，架构、SDK、NDK 和网络组件版本由[目标清单](../../gradle/android-targets.json)指定。

## 运行边界

- [原生界面](product/src/main/kotlin/com/henry/dalapp)负责呈现、系统权限、文件选择、通知、后台唤醒和设备能力。聊天控件在 [chat](product/src/chat/kotlin)，宿主绑定在 [mobile](product/src/main/kotlin/com/henry/dalapp/mobile) 与 [data](product/src/data/kotlin)，应用资源在模块自己的源码目录。
- [JNI](android/src/com/henry/dalapp/mobile)绑定[手机 Rust 宿主](src/lib.rs)。助手、对话、记忆、执行和持久化归[共享内核](../kernel/src)和[常驻执行器](../resident/src)。系统调度数据库仅由 WorkManager 使用。
- [设备连接](src/devices)区分 SSH、远程 Dalapp 助手和独立 [DSH 网页](../../docs/dev/DSH_REMOTE.md)。账号凭据不进入聊天或可读导出。手机按目标架构和摘要提供 Linux 程序，供服务器安装、管理与 SSH 工具执行；手动终端与文件浏览直接使用 SSH 的 PTY 和 SFTP。
- [备份入口](product/src/main/kotlin/com/henry/dalapp/ui/screens/BackupScreen.kt)通过[手机归档绑定](src/backup.rs)创建独立的恢复副本。阅读副本不覆盖本机好友、草稿和聊天，不激活先前授权。

## 构建和验收

按[开发规则](../../AGENTS.md#构建与验证)执行。手动操作仅限已获授权的范围。

1. [打包脚本](android.ps1)接收 `-Version`、`-Code`，或使用 `DALAPP_VERSION`、`DALAPP_VERSION_CODE`。启用网络需要已固定摘要的代理输入；随包提供 Linux 服务端时，同时提供 `-LinuxApkRoot` 和独立的 `-LinuxManifestSha256`。脚本从根工程生成并检查一份未签名、已对齐的 APK。
2. [云端入口](verify-product.ps1)按工作流提供 Rust 库和验证材料。`checkProductGraph`检查 Release 编译、运行依赖图；`-Tests`运行应用和设计系统的 Release 单元测试。独立的 [JVM 探针](jvm.ps1)使用临时目录与本地协议样本，不访问真实模型。
3. [安装验收](../../tools/cutover/android_pair.py)使用两台临时模拟器。全新安装检查启动、返回前台、首屏操作和 Linux 备份恢复；覆盖升级使用上一正式版创建本机好友、输入未发送的草稿并恢复样本，再原位更新、重开核对、离线检查更新。两条路径使用相同的未签名输入，模拟器签名只用于安装验收。
4. [正式工作流](../../.github/workflows/release.yml)核对验收回执与未签名产物的一致性，然后签名并检查发布身份。临时签名的模拟器副本不发布。
