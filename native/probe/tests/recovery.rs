use dalapp_kernel::Result;
use dalapp_probe::recovery::{EXIT, verify, worker};
use std::{env, path::PathBuf, process::Command};

const ROOT: &str = "DALAPP_PROBE_WORKER_ROOT";
const POINT: &str = "DALAPP_PROBE_POINT";

fn interrupt(index: usize) -> Result<()> {
    if env::var(POINT).ok().as_deref() == Some(index.to_string().as_str()) {
        return worker(&PathBuf::from(env::var_os(ROOT).unwrap()), index);
    }
    let temp = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let current = std::thread::current();
    let status = Command::new(env::current_exe()?)
        .args(["--exact", current.name().unwrap()])
        .env(ROOT, temp.path())
        .env(POINT, index.to_string())
        .status()?;
    assert_eq!(status.code(), Some(EXIT));
    verify(temp.path(), index)
}
#[test]
fn lost_admission_ack() -> Result<()> {
    interrupt(0)
}
#[test]
fn lost_external_receipt() -> Result<()> {
    interrupt(1)
}
#[test]
fn stale_approval_after_restart() -> Result<()> {
    interrupt(2)
}
#[test]
fn file_without_receipt() -> Result<()> {
    interrupt(3)
}
#[test]
fn committed_delivery() -> Result<()> {
    interrupt(4)
}
