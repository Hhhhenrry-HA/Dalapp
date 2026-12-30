# Dalapp Desktop · Windows x64 候选

[桌面结构](../../docs/dev/ARCHITECTURE.md#windows-桌面候选) · [配对与协作](../../docs/dev/MOBILE_UX.md#原页候选管理-windows-电脑) · [待验场景](../mobile/EVIDENCE.md#windows-桌面待验)

## 供包

授权后在 [Verify Dalapp](../../.github/workflows/verify.yml) 选择 `windows-candidate`，按提交取 `dalapp-windows-candidate-<SHA>` 中的 `dalapp-v0.0.0-windows-x64.msi`。该选项仅供包，不安装、不运行、不签名、不发布。手机端需使用同一版协议的原页候选。

[打包入口](package.ps1) 在 Windows x64 云端使用 PowerShell 7、MSVC、稳定 Rust 和 WiX 5.0.2。按两份锁文件获取依赖后离线编译宿主及窗口，从项目图标生成 ICO；只打入这两个程序和核对过微软签名的 WebView2 安装引导程序。[安装定义](Desktop.wxs) 用独立产品标识及升级系列，保留旧版程序和数据。

## 安装与使用

1. 用日常 Windows 账户安装。缺少 WebView2 时需要联网补装。安装到 `%LOCALAPPDATA%\Programs\Dalapp Desktop`，从开始菜单打开 Dalapp Desktop。登录自动启动可在本机设置中关闭。
2. 需要手机管理时，两端接入同一可互通的局域网，在 Windows 防火墙中只允许专用网络访问。扫码完成后用手机配置模型和工具。也可在桌面添加好友、建工作区。选择可用模型后再发消息。
3. 选文件或拖进私聊，核对接收工作区和附件后发送。工作区处理的是副本。命令在「项目文件夹与命令」登记，核对好友、工作区、启动文件夹和完整脚本。**命令使用当前账户权限，启动文件夹不限制命令能访问的范围。** 只登记自己信任的命令，随时可移除授权。
4. 关窗收进托盘。托盘「退出窗口，助手继续工作」退出外壳，期间没有桌面通知。需要停机时选「停止助手并退出」并确认。再次打开时核对原任务，避免重复提交。

需要导出资料或核对备份时，先用托盘停止助手，再按[离线导出与恢复演练](../distribution/README.md#离线导出与恢复演练)操作。

## 更新与卸载

- `0.0.0` 候选不连接正式更新源。带正式版本号的外壳从 GitHub 最新正式发布核对同名 MSI 的版本、大小、SHA-256 和升级系列；可在「版本与更新」检查、下载、取消。确认安装会暂时停止助手，由独立安装程序执行并尝试重开。下载中断可重新下载；安装中断先核对已安装版本和原任务，保留数据。
- 卸载前按需撤回同步服务、解除配对、停止助手。通过 Windows 已安装的应用卸载 Dalapp Desktop。程序与快捷方式归安装包管理；`%LOCALAPPDATA%\Dalapp\Native\resident` 下的助手、工作区、配对和凭据，`WebView` 下的界面现场及当前用户偏好均保留。卸载不能代替撤权。
