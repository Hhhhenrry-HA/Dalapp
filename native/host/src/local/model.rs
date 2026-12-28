//! Opt-in local inference transport. A trusted same-account engine holds a
//! distinct pipe/socket. It never receives the owner envelope or credential.
//! Recheck the binding on the actual connection BEFORE writing private input.
use super::*;
use dalapp_kernel::{Error, Result};
use dalapp_resident::{Ports, Protocol, Upload};
use serde::{Deserialize, Serialize};
use std::io::{BufReader, Cursor};

const HEADER: usize = 4096;
const BODY: usize = 8 << 20;
const CHUNK: usize = 64 << 10;
const STREAM: Duration = Duration::from_secs(30);
const CHECK: u8 = 0;
const GENERATE: u8 = 1;

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct Binding {
    pub home: String,
    pub service: String,
    pub revision: i64,
    pub protocol: Protocol,
}
#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Header {
    operation: String,
    model: Option<String>,
}

impl Binding {
    fn connect(
        &self,
        root: &Path,
        cancel: Option<Arc<AtomicBool>>,
    ) -> Result<impl Session + use<>> {
        let mut channel = connect_local(root, Channel::Model, cancel)?;
        let hello = read_frame(&mut channel, HEADER)?;
        let advertised: Self = serde_json::from_slice(&hello).map_err(|_| Error::Invalid)?;
        if &advertised != self {
            return Err(Error::Stale);
        }
        Ok(channel)
    }
    /// Availability check only. This frame cannot trigger a generation.
    pub fn check(&self, root: &Path) -> Result<()> {
        self.connect(root, None)?.write_all(&[CHECK])?;
        Ok(())
    }
    pub(crate) fn attach(self, root: &Path, ports: &mut Ports) -> Result<()> {
        self.check(root)?;
        let root = root.to_owned();
        let id = self.service.clone();
        ports.cancellable_stream(
            &id,
            self.revision,
            self.protocol,
            None,
            move |upload, cancel| {
                // Only this pre-body check can prove a no-effect rejection. Never
                // resend after a partial write, timeout, malformed or truncated reply.
                let mut stream = self
                    .connect(&root, Some(cancel))
                    .map_err(|_| Error::Invalid)?;
                let header = serde_json::to_vec(&Header {
                    operation: upload.operation.into(),
                    model: upload.model.map(str::to_owned),
                })
                .map_err(|_| Error::Invalid)?;
                if header.len() > HEADER || upload.body.len() > BODY {
                    return Err(Error::Invalid);
                }
                stream.write_all(&[GENERATE])?;
                write_frame(&mut stream, &header, HEADER)?;
                write_frame(&mut stream, upload.body, BODY)?;
                stream.reply_deadline(STREAM, false);
                Ok(BufReader::new(Chunks {
                    stream,
                    current: Cursor::default(),
                }))
            },
        )
    }
}

struct Chunks<S> {
    stream: S,
    current: Cursor<Vec<u8>>,
}
impl<S: Session> Read for Chunks<S> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if buf.is_empty() {
            return Ok(0);
        }
        if self.current.position() as usize == self.current.get_ref().len() {
            let next = read_frame(&mut self.stream, CHUNK)?;
            if next.is_empty() {
                return Err(io::ErrorKind::UnexpectedEof.into());
            }
            self.stream.write_all(&ACK)?;
            self.current = Cursor::new(next);
        }
        self.current.read(buf)
    }
}

struct Output<'a> {
    stream: &'a mut dyn Session,
    remaining: usize,
}
impl Write for Output<'_> {
    fn write(&mut self, data: &[u8]) -> io::Result<usize> {
        let n = data.len().min(CHUNK);
        if n == 0 {
            return Ok(0);
        }
        self.remaining = self
            .remaining
            .checked_sub(n)
            .ok_or(io::ErrorKind::InvalidData)?;
        respond(&mut self.stream, &data[..n])?;
        Ok(n)
    }
    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

/// Engine side of the local transport. The engine, never the launcher or a
/// model reply, supplies inference. One callback per dispatched operation;
/// dropping a reader aborts writes. No engine is started by the host.
pub fn serve(
    root: &Path,
    stop: &AtomicBool,
    binding: &Binding,
    generate: &(dyn Fn(Upload<'_>, &mut dyn Write) -> io::Result<()> + Sync),
) -> io::Result<()> {
    let hello = serde_json::to_vec(binding).map_err(io::Error::other)?;
    check_len(hello.len(), HEADER)?;
    listen(root, Channel::Model, stop, &|mut stream| {
        write_frame(&mut stream, &hello, HEADER)?;
        let mut action = [0];
        stream.read_exact(&mut action)?;
        match action[0] {
            CHECK => return Ok(()),
            GENERATE => (),
            _ => return Err(denied()),
        }
        let metadata = read_frame(&mut stream, HEADER)?;
        let meta: Header = serde_json::from_slice(&metadata).map_err(io::Error::other)?;
        let body = read_frame(&mut stream, BODY)?;
        if stop.load(Ordering::Acquire) || body.is_empty() || meta.operation.is_empty() {
            return Err(denied());
        }
        stream.reply_deadline(STREAM, false);
        let upload = Upload {
            operation: &meta.operation,
            model: meta.model.as_deref(),
            body: &body,
        };
        generate(
            upload,
            &mut Output {
                stream,
                remaining: BODY,
            },
        )
    })
}
