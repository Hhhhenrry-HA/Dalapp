# Dalapp Desktop · Windows x64

[桌面结构](../../docs/dev/ARCHITECTURE.md#windows-桌面端) · [配对与协作](../../docs/dev/MOBILE_UX.md#管理-windows-电脑) · [待验场景](../mobile/EVIDENCE.md#windows-桌面待验)

## 供包

正式安装程序从 [GitHub Releases](https://github.com/Hhhhenrry-HA/Dalapp/releases/latest) 获取。单独获准验证时，[Verify Dalapp](../../.github/workflows/verify.yml) 的 `windows-candidate` 按提交生成 `dalapp-windows-candidate-<SHA>`，其中安装包为 `dalapp-v<版本号>-windows-x64.msi`。验证产物与正式发布分开。

[打包脚本](package.ps1)在 Windows x64 使用与 Linux 同一份 [Web 产物](../../web/build.ts)，按两份锁文件编译 Rust 宿主与 Tauri 2 窗口。MSI 只安装这两个程序和核对过微软签名的 WebView2 引导程序。[安装定义](Desktop.wxs)按用户安装，升级更新程序文件，个人资料与安装目录分开。

## 安装与使用

1. 用日常 Windows 账户安装。缺少 WebView2 时需要联网补装。安装到 `%LOCALAPPDATA%\Programs\Dalapp Desktop`，从开始菜单打开 Dalapp Desktop。登录自动启动可在本机设置中关闭。
2. 需要手机管理时，两端接入同一可互通的局域网，在 Windows 防火墙中只允许专用网络访问。扫码完成后用手机配置模型和工具。也可在桌面添加好友、建工作区。选择可用模型后再发消息。
3. 选文件或拖进私聊，核对接收工作区和附件后发送。工作区处理的是副本。命令在「项目文件夹与命令」登记，核对好友、工作区、启动文件夹和完整脚本。**命令使用当前账户权限，启动文件夹不限制命令能访问的范围。** 只登记自己信任的命令，随时可移除授权。
4. 关窗收进托盘。托盘「退出窗口，助手继续工作」退出外壳，期间没有桌面通知。需要停机时选「停止助手并退出」并确认。再次打开时核对原任务，避免重复提交。

导出或恢复前先用托盘停止助手，核对数据目录、身份和原始备份。详见[资料边界](../../docs/dev/ARCHITECTURE.md#数据与升级)。

## 更新与卸载

- [更新器](shell/src/update/mod.rs)从 GitHub 最新正式发布核对同名 MSI 的版本、大小、SHA-256 和升级系列；可在「版本与更新」检查、下载、取消。确认安装会暂时停止助手，由独立安装程序执行并尝试重开。下载中断可重新下载；安装中断先核对已安装版本和原任务，保留数据。
- 卸载前按需撤回同步服务、解除配对、停止助手。通过 Windows 已安装的应用卸载 Dalapp Desktop。程序与快捷方式归安装包管理；`%LOCALAPPDATA%\Dalapp\Native\resident` 下的助手、工作区、配对和凭据，`WebView` 下的界面现场及当前用户偏好均保留。卸载不能代替撤权。
