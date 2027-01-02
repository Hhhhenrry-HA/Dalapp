use std::{
    io::{self, PipeReader, Read},
    process::Command,
};

#[derive(Default)]
pub(crate) struct Output {
    pub stdout: Vec<u8>,
    pub stderr: Vec<u8>,
}

type Publish<'a> = &'a dyn Fn(&[u8]) -> bool;

pub(super) struct Capture<'a> {
    stdout: Option<PipeReader>,
    stderr: Option<PipeReader>,
    output: Output,
    limit: usize,
    incomplete: bool,
    publish: Option<Publish<'a>>,
    #[cfg(target_os = "linux")]
    stream: Option<&'a dyn Fn(bool, &[u8])>,
}

impl<'a> Capture<'a> {
    pub fn new(
        command: &mut Command,
        limit: usize,
        publish: &'a dyn Fn(&[u8]) -> bool,
    ) -> io::Result<Self> {
        let (stdout, out_writer) = io::pipe()?;
        let (stderr, err_writer) = io::pipe()?;
        prepare(&stdout)?;
        prepare(&stderr)?;
        command.stdout(out_writer).stderr(err_writer);
        Ok(Self {
            stdout: Some(stdout),
            stderr: Some(stderr),
            output: Output::default(),
            limit,
            incomplete: false,
            publish: Some(publish),
            #[cfg(target_os = "linux")]
            stream: None,
        })
    }

    #[cfg(target_os = "linux")]
    pub(super) fn streaming(
        command: &mut Command,
        sink: &'a dyn Fn(bool, &[u8]),
    ) -> io::Result<Self> {
        let mut capture = Self::new(command, 0, &|_| true)?;
        capture.publish = None;
        capture.stream = Some(sink);
        Ok(capture)
    }

    pub fn tick(&mut self) {
        // A continuous producer cannot monopolize the supervisor or the other pipe.
        self.drain(64 * 1024);
    }

    #[cfg(target_os = "linux")]
    pub(super) fn incomplete_input(&mut self) {
        self.incomplete = true;
    }

    pub fn finish(mut self) -> Option<Output> {
        // No wait for EOF: even an open writer outside the managed lifetime
        // must not delay the result. Claim complete output only after both EOFs.
        self.drain(self.limit.saturating_add(1).max(1 << 20));
        (!self.incomplete && self.stdout.is_none() && self.stderr.is_none()).then_some(self.output)
    }

    fn drain(&mut self, budget: usize) {
        let mut remaining = self.limit - (self.output.stdout.len() + self.output.stderr.len());
        for (_error, pipe, kept) in [
            (false, &mut self.stdout, &mut self.output.stdout),
            (true, &mut self.stderr, &mut self.output.stderr),
        ] {
            let mut buffer = [0; 8192];
            let mut left = budget;
            while left != 0
                && let Some(reader) = pipe
            {
                let count = buffer.len().min(left);
                match read_ready(reader, &mut buffer[..count]) {
                    Ok(0) => *pipe = None,
                    Ok(read) => {
                        left -= read;
                        let bytes = &buffer[..read];
                        #[cfg(target_os = "linux")]
                        if let Some(sink) = self.stream {
                            sink(_error, bytes);
                            continue;
                        }
                        if self.publish.is_some_and(|publish| !publish(bytes)) {
                            self.publish = None;
                            self.incomplete = true;
                        }
                        if read <= remaining && !self.incomplete {
                            kept.extend_from_slice(bytes);
                            remaining -= read;
                        } else {
                            // Keep draining/forwarding once the receipt is full.
                            self.incomplete = true;
                        }
                    }
                    Err(e)
                        if matches!(
                            e.kind(),
                            io::ErrorKind::WouldBlock | io::ErrorKind::Interrupted
                        ) =>
                    {
                        break;
                    }
                    Err(_) => {
                        *pipe = None;
                        self.incomplete = true;
                    }
                }
            }
        }
    }
}

#[cfg(target_os = "linux")]
pub(super) fn prepare(pipe: &impl std::os::fd::AsRawFd) -> io::Result<()> {
    let fd = pipe.as_raw_fd();
    // Only the parent's end is nonblocking; the child's end retains normal semantics.
    let flags = unsafe { libc::fcntl(fd, libc::F_GETFL) };
    if flags == -1 || unsafe { libc::fcntl(fd, libc::F_SETFL, flags | libc::O_NONBLOCK) } == -1 {
        return Err(io::Error::last_os_error());
    }
    Ok(())
}

#[cfg(target_os = "linux")]
fn read_ready(pipe: &mut PipeReader, buffer: &mut [u8]) -> io::Result<usize> {
    pipe.read(buffer)
}

#[cfg(windows)]
fn prepare(_: &PipeReader) -> io::Result<()> {
    Ok(())
}

#[cfg(windows)]
fn read_ready(pipe: &mut PipeReader, buffer: &mut [u8]) -> io::Result<usize> {
    use std::{os::windows::io::AsRawHandle, ptr::null_mut};
    use windows_sys::Win32::{Foundation::ERROR_BROKEN_PIPE, System::Pipes::PeekNamedPipe};

    let mut available = 0;
    // The parent is the sole reader and never has a concurrent pending read.
    // Peek is nonblocking in this case, and read cannot wait for another write
    // when it requests no more than the queued byte count.
    if unsafe {
        PeekNamedPipe(
            pipe.as_raw_handle(),
            null_mut(),
            0,
            null_mut(),
            &mut available,
            null_mut(),
        )
    } == 0
    {
        let error = io::Error::last_os_error();
        return if error.raw_os_error() == Some(ERROR_BROKEN_PIPE as i32) {
            Ok(0)
        } else {
            Err(error)
        };
    }
    if available == 0 {
        return Err(io::ErrorKind::WouldBlock.into());
    }
    let count = buffer.len().min(available as usize);
    pipe.read(&mut buffer[..count])
}
