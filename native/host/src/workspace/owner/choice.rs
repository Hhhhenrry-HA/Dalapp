//! One local launcher invocation holds the preview and its approval. No
//! client channel, persisted ticket, or replayable choice survives exit.
use dalapp_kernel::{Error, Result};
use serde::{Deserialize, de::DeserializeOwned};
use serde_json::{Value, json};
use std::{
    fs::File,
    io::{self, BufRead, BufReader, Write},
    os::fd::{AsFd, AsRawFd},
    time::{Duration, Instant},
};

const WINDOW: Duration = Duration::from_secs(120);
const MAX_LINE: usize = 16 * 1024;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Decision {
    approve: bool,
    preview: String,
}

pub(super) fn stdin() -> Result<BufReader<File>> {
    let input = io::stdin().as_fd().try_clone_to_owned()?;
    Ok(BufReader::new(input.into()))
}

fn line<T: DeserializeOwned>(input: &mut BufReader<File>, end: Instant) -> Result<T> {
    let mut bytes = Vec::new();
    loop {
        let left = end
            .checked_duration_since(Instant::now())
            .ok_or(Error::Stale)?;
        if input.buffer().is_empty() {
            // Bound even a partial line. A client that stops writing after
            // the first byte must not retain exclusive access to the home.
            let mut fd = libc::pollfd {
                fd: input.get_ref().as_raw_fd(),
                events: libc::POLLIN,
                revents: 0,
            };
            // SAFETY: one initialized pollfd, valid for the call.
            let ready = unsafe { libc::poll(&mut fd, 1, left.as_millis() as i32) };
            if ready < 0 {
                let error = io::Error::last_os_error();
                if error.kind() == io::ErrorKind::Interrupted {
                    continue;
                }
                return Err(error.into());
            }
            if ready == 0 {
                return Err(Error::Stale);
            }
            if fd.revents & libc::POLLIN == 0 {
                return Err(Error::Denied);
            }
        }
        let available = input.fill_buf()?;
        if available.is_empty() {
            return Err(Error::Denied);
        }
        let newline = available.iter().position(|&b| b == b'\n');
        let n = newline.unwrap_or(available.len());
        if bytes.len() + n > MAX_LINE {
            return Err(Error::Budget);
        }
        bytes.extend_from_slice(&available[..n]);
        input.consume(n + usize::from(newline.is_some()));
        if newline.is_some() {
            if Instant::now() >= end {
                return Err(Error::Stale);
            }
            return serde_json::from_slice(&bytes).map_err(|_| Error::Invalid);
        }
    }
}

pub(super) fn selection(input: &mut BufReader<File>) -> Result<super::Selection> {
    line(input, Instant::now() + WINDOW)
}

pub(super) fn approve(input: &mut BufReader<File>, mut preview: Value) -> Result<()> {
    let mut token = [0; 16];
    getrandom::fill(&mut token).map_err(|_| Error::Random)?;
    let confirmation = format!("{:032x}", u128::from_le_bytes(token));
    preview["confirmation"] = json!(confirmation);
    preview["expires_seconds"] = json!(WINDOW.as_secs());
    let data = serde_json::to_vec(&json!({"preview":preview})).map_err(|_| Error::Invalid)?;
    let mut out = io::stdout().lock();
    out.write_all(&data)?;
    out.write_all(b"\n")?;
    out.flush()?;
    drop(out);
    let decision: Decision = line(input, Instant::now() + WINDOW)?;
    if !decision.approve {
        return Err(Error::Denied);
    }
    if decision.preview != confirmation {
        return Err(Error::Stale);
    }
    Ok(())
}

#[cfg(test)]
#[test]
fn an_unfinished_decision_expires_with_the_writer_still_connected() -> io::Result<()> {
    use std::os::{fd::OwnedFd, unix::net::UnixStream};
    let (read, mut write) = UnixStream::pair()?;
    let mut input = BufReader::new(File::from(OwnedFd::from(read)));
    write.write_all(br#"{"approve":true"#)?;
    assert!(matches!(
        line::<Decision>(&mut input, Instant::now() + Duration::from_millis(20)),
        Err(Error::Stale)
    ));
    Ok(())
}
