//! Interactive, local only. The password is never passed as an argument, an
//! environment variable, a browser request, or an SSH management operation.
use super::*;
use std::io::IsTerminal;
use std::process::Stdio;

fn password(prompt: &str) -> Result<String> {
    // The systemd helper restores the terminal on interruption and does not
    // use a graphical or network password agent.
    let mut output = command("/usr/bin/systemd-ask-password")
        .args(["--no-agent", "--echo=no", "--timeout=120", prompt])
        .stdin(Stdio::inherit())
        .stderr(Stdio::inherit())
        .stdout(Stdio::piped())
        .output()?;
    let secret = std::str::from_utf8(&output.stdout)
        .ok()
        .and_then(|s| s.strip_suffix('\n'))
        .filter(|s| !s.trim().is_empty())
        .map(str::to_owned);
    output.stdout.fill(0);
    require(output.status.success(), "TERMINAL")?;
    secret.ok_or_else(|| Failure::new("archive", "PASSWORD"))
}
fn confirm(prompt: &str) -> Result<()> {
    eprintln!("{prompt} 输入 Y 继续：");
    let mut text = String::new();
    io::stdin().read_line(&mut text)?;
    require(text.trim().eq_ignore_ascii_case("y"), "CANCELLED")
}
fn describe(receipt: &Value) -> Result<()> {
    eprintln!(
        "来源：{}　好友：{}　原件：{}\nSHA-256：{}",
        field(receipt, "source_home")?,
        receipt["assistant_count"],
        receipt["file_count"],
        field(receipt, "archive_sha256")?
    );
    Ok(())
}
fn export(program: &Path, root: &Path, home: Option<&str>) -> Result<Value> {
    confirm("导出的是可直接阅读的资料，请保存到私人目录。")?;
    let out = host(program, "export", root, home, None)?;
    Ok(json!({"file":root.join(field(&out,"directory")?).join("history.txt")}))
}
pub(super) fn run(user: &Account, args: &[OsString]) -> Result<Value> {
    require(
        io::stdin().is_terminal() && io::stderr().is_terminal(),
        "TERMINAL",
    )?;
    let detached = Path::new("/proc/self/exe");
    match args {
        [action] if action == "backup" || action == "export" => {
            let _lock = user.lock()?;
            require(!exists(&user.base.join(PLAN))?, "PENDING_SWITCH")?;
            let program = slot(user, &unit_token(user)?)?;
            let home = user.identity()?;
            require(service::state(user)?.stopped(), "STOP_REQUIRED")?;
            if action == "export" {
                return export(&program, &user.root, Some(&home));
            }
            eprintln!("将备份这里的所有好友和资料：{home}");
            let secret = password("设置备份密码：")?;
            require(secret == password("再输入一次密码：")?, "PASSWORD_MISMATCH")?;
            let saved = host(
                &program,
                "backup",
                &user.root,
                Some(&home),
                Some(json!({"home":home,"password":secret})),
            )?;
            describe(&saved["receipt"])?;
            Ok(saved)
        }
        [action, copy, path] if action == "export" && copy == "--copy" => {
            export(detached, &std::path::absolute(path)?, None)
        }
        [action, path, rest @ ..]
            if action == "inspect" && rest.is_empty() || action == "restore" && rest.len() == 1 =>
        {
            let source = std::path::absolute(path)?;
            let secret = password("输入这份备份的密码：")?;
            let receipt = host(
                detached,
                "inspect-backup",
                &source,
                None,
                Some(json!({"password":secret})),
            )?;
            describe(&receipt)?;
            let Some(folder) = rest.first() else {
                return Ok(receipt);
            };
            let destination = std::path::absolute(folder)?;
            require(!exists(&destination)?, "EXISTING_HOME")?;
            eprintln!("新目录：{}", destination.display());
            confirm("请核对来源和摘要。只在新目录恢复，不覆盖当前聊天或启动服务。")?;
            host(
                detached,
                "restore-copy",
                &destination,
                None,
                Some(json!({"password":secret,"receipt":receipt,"file":source})),
            )
        }
        _ => Err(Failure::new("archive", "INPUT")),
    }
}
