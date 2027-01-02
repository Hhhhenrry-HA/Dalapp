//! One SSH tool call for the authenticated account. No home, systemd, or
//! owner-management entry is available through this protocol.
mod npm;
mod output;
mod shell;

use serde_json::{Value, json};
use std::{
    ffi::OsString,
    io::{self, BufRead, Read, Write},
    process::ExitCode,
};

pub fn dispatch(args: &[OsString]) -> Option<ExitCode> {
    if args.first()?.to_str()? != "ssh-tool" {
        return None;
    }
    let [_, pin] = args else {
        return Some(ExitCode::FAILURE);
    };
    let pin = pin.to_str().unwrap_or_default();
    if pin.len() != 64 || !pin.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Some(ExitCode::FAILURE);
    }
    // No workers have started. Do not inherit the bootstrap's ignored hangup
    // in npm children, and never let an incomplete frame hold an SSH slot.
    unsafe {
        libc::umask(0o077);
        libc::signal(libc::SIGHUP, libc::SIG_DFL);
        libc::alarm(15);
    }
    let mut line = Vec::new();
    if writeln!(io::stdout(), "dalapp {pin}").is_err()
        || io::stdout().flush().is_err()
        || io::stdin()
            .lock()
            .take(512 << 10)
            .read_until(b'\n', &mut line)
            .is_err()
        || line.last() != Some(&b'\n')
    {
        return Some(ExitCode::FAILURE);
    }
    unsafe {
        libc::alarm(0);
    }
    let value = match serde_json::from_slice::<Value>(&line) {
        Ok(frame) => match frame["op"].as_str() {
            Some("shell" | "shell_output" | "shell_stop") => shell::exchange(frame),
            Some("install" | "remove" | "start" | "inspect" | "verify") => match npm::run(frame) {
                Ok(()) => return Some(ExitCode::SUCCESS),
                Err("closed") => return Some(ExitCode::FAILURE),
                Err(code) => json!({"status":code}),
            },
            _ => json!({"status":"invalid"}),
        },
        Err(_) => json!({"status":"invalid"}),
    };
    Some(if writeln!(io::stdout(), "{value}").is_ok() {
        ExitCode::SUCCESS
    } else {
        ExitCode::FAILURE
    })
}
