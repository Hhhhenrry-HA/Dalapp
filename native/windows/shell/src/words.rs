//! Native dialogs and system surfaces. Page copy lives in web/src/strings.ts.
pub const TITLE: &str = "Dalapp";
pub const OPEN: &str = "打开 Dalapp";
pub const QUIT: &str = "退出窗口，助手继续工作";
pub const STOP: &str = "停止助手并退出";
pub const STOP_NOTE: &str = "将停止这台电脑上的助手和定时任务。正在执行的工作可能中断，重新打开 Dalapp 可恢复运行。要继续吗？";
pub const STOP_FAILED: &str = "无法确认助手已停止。请核对工作记录后重试。";
pub const START_FAILED: &str = "无法打开这台电脑的 Dalapp。请检查当前账户的数据目录权限和 WebView2 是否已安装，再重新打开。请保留原有数据。";
pub const VERSION: &str =
    "窗口与正在运行的助手版本不同。请退出 Dalapp，使用同一安装包中的程序重新打开。";
pub const NOTICE: &str = "你有新的回复或任务进展，点击查看。";
pub const APPROVAL: &str = "有操作等待你确认，点击查看。";
pub const NOTICE_FAILED: &str = "Dalapp · 通知发送失败，请打开窗口查看";
pub const OFFLINE: &str = "Dalapp · 正在重新连接本机助手";
pub const INSTALL: &str =
    "现在更新 Dalapp？电脑上的助手将暂时停止，正在执行的任务可能中断。安装结束后会重新打开。";
pub const INSTALL_FAILED: &str = "安装未完成。请关闭其他 Dalapp 进程，检查磁盘空间后重试。";
pub const UPDATING: &str = "安装包正在使用，请等更新完成后再打开 Dalapp。";
pub const UPDATE_FAILED: &str = "更新准备失败。请检查用户目录权限，再到设置中检查更新。";
pub const CHOOSE: &str = "选择此命令的工作文件夹";
pub const STARTUP: &str = "登录 Windows 时自动运行 Dalapp 并启动这台电脑上的助手？";
pub const DISABLE_STARTUP: &str =
    "关闭登录时自动运行？以后需要先手动打开 Dalapp，电脑上的助手才能工作。";
pub const FORGET: &str = "移除这项命令授权？之后助手将无法再以这项授权启动命令。";
pub fn register(who: &str, project: &str, folder: &str, name: &str, script: &str) -> String {
    format!(
        "要允许 {who} 使用「{name}」吗？\n工作区：{project}\n启动文件夹：{folder}\n\n此命令以你的 Windows 账户运行，访问范围不限于启动文件夹。请逐行核对，只允许你了解且信任的命令。\n\nPowerShell：\n{script}"
    )
}
