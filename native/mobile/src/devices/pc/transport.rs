use super::*;
use dalapp_resident::desktop_link::client::{self, client_config};
use rustls::{ClientConnection, StreamOwned, pki_types::ServerName};
use std::{
    io,
    time::{Duration, Instant},
};

pub(super) fn exchange(
    device: &mut Device,
    frame: &Value,
    cancel: &dyn Fn() -> bool,
) -> Result<Value> {
    client::exchange(&mut device.address, &device.grant.home, frame, cancel)
}

struct Forward<'a> {
    pipe: super::super::ssh::Pipe,
    pending: std::collections::VecDeque<u8>,
    cancel: &'a dyn Fn() -> bool,
    deadline: Instant,
}
impl Forward<'_> {
    fn check(&self) -> io::Result<()> {
        if (self.cancel)() || self.pipe.retired() || Instant::now() >= self.deadline {
            return Err(io::ErrorKind::TimedOut.into());
        }
        Ok(())
    }
}
impl io::Read for Forward<'_> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if buf.is_empty() {
            return Ok(0);
        }
        while self.pending.is_empty() {
            self.check()?;
            let Some(bytes) = self.pipe.poll().map_err(io::Error::other)? else {
                return Ok(0);
            };
            if bytes.is_empty() {
                std::thread::sleep(Duration::from_millis(12))
            }
            self.pending.extend(bytes)
        }
        io::Read::read(&mut self.pending, buf)
    }
}
impl io::Write for Forward<'_> {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        self.check()?;
        self.pipe.write(buf).map_err(io::Error::other)?;
        Ok(buf.len())
    }
    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

pub(super) fn through(
    pipe: super::super::ssh::Pipe,
    address: &Address,
    frame: &Value,
    cancel: &dyn Fn() -> bool,
) -> Result<Value> {
    let name = ServerName::try_from(protocol::NAME).map_err(|_| Error::Invalid)?;
    let tls = ClientConnection::new(client_config(address)?, name).map_err(|_| Error::Invalid)?;
    let io = Forward {
        pipe,
        pending: Default::default(),
        cancel,
        deadline: Instant::now() + Duration::from_secs(6),
    };
    let mut stream = StreamOwned::new(tls, io);
    if protocol::receive(&mut stream, 512)? != protocol::hello(&address.home) {
        return Ok(fail("PC_IDENTITY"));
    }
    stream.sock.deadline = Instant::now() + Duration::from_secs(16);
    protocol::send(&mut stream, frame, protocol::REQUEST).map_err(|_| Error::Unconfirmed)?;
    protocol::receive(&mut stream, protocol::RESPONSE).map_err(|_| Error::Unconfirmed)
}
