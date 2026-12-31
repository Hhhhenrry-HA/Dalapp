//! SFTP v3 on the existing pinned SSH transport. One request at a time;
//! never expose server-supplied status text or unbounded packet sizes to UI.
use super::{Flow, Pipe};
use std::collections::BTreeSet;

pub(super) const OPEN: u8 = 3;
pub(super) const CLOSE: u8 = 4;
pub(super) const READ: u8 = 5;
pub(super) const WRITE: u8 = 6;
pub(super) const LSTAT: u8 = 7;
pub(super) const FSTAT: u8 = 8;
pub(super) const FSETSTAT: u8 = 10;
pub(super) const OPENDIR: u8 = 11;
pub(super) const READDIR: u8 = 12;
pub(super) const REMOVE: u8 = 13;
pub(super) const MKDIR: u8 = 14;
pub(super) const REALPATH: u8 = 16;
pub(super) const RENAME: u8 = 18;
pub(super) const STATUS: u8 = 101;
pub(super) const HANDLE: u8 = 102;
pub(super) const DATA: u8 = 103;
pub(super) const NAME: u8 = 104;
pub(super) const ATTRS: u8 = 105;
pub(super) const EXTENDED: u8 = 200;
pub(super) const MODE: u32 = 4;
pub(super) const EOF: &str = "eof";
const BROKEN: &str = "unconfirmed";

#[derive(Default)]
pub(super) struct Fields(Vec<u8>);

impl Fields {
    pub fn string(mut self, bytes: impl AsRef<[u8]>) -> Self {
        let data = bytes.as_ref();
        self.0.extend((data.len() as u32).to_be_bytes());
        self.0.extend(data);
        self
    }
    pub fn int(mut self, n: u32) -> Self {
        self.0.extend(n.to_be_bytes());
        self
    }
    pub fn offset(mut self, n: usize) -> Self {
        self.0.extend((n as u64).to_be_bytes());
        self
    }
}

pub(super) fn field(bytes: impl AsRef<[u8]>) -> Fields {
    Fields::default().string(bytes)
}

pub(super) struct Packet {
    data: Vec<u8>,
    pos: usize,
}

impl Packet {
    fn take(&mut self, n: usize) -> Flow<&[u8]> {
        let end = self.pos.checked_add(n).ok_or(BROKEN)?;
        let data = self.data.get(self.pos..end).ok_or(BROKEN)?;
        self.pos = end;
        Ok(data)
    }
    pub fn number(&mut self) -> Flow<u32> {
        Ok(u32::from_be_bytes(
            self.take(4)?.try_into().map_err(|_| BROKEN)?,
        ))
    }
    pub fn bytes(&mut self) -> Flow<&[u8]> {
        let n = self.number()?;
        self.take(n as usize)
    }
    pub fn attrs(&mut self) -> Flow<Attrs> {
        let flags = self.number()?;
        if flags & !0x8000000f != 0 {
            return Err(BROKEN);
        }
        let mut attrs = Attrs::default();
        if flags & 1 != 0 {
            attrs.size = u64::from_be_bytes(self.take(8)?.try_into().map_err(|_| BROKEN)?);
        }
        if flags & 2 != 0 {
            attrs.owner = Some((self.number()?, self.number()?));
        }
        if flags & MODE != 0 {
            attrs.mode = self.number()?;
        }
        if flags & 8 != 0 {
            self.number()?;
            attrs.modified = self.number()?;
        }
        if flags & 0x80000000 != 0 {
            for _ in 0..self.number()? {
                self.bytes()?;
                self.bytes()?;
            }
        }
        Ok(attrs)
    }
}

#[derive(Default, PartialEq, Eq)]
pub(super) struct Attrs {
    pub size: u64,
    pub modified: u32,
    pub mode: u32,
    pub owner: Option<(u32, u32)>,
}

impl Attrs {
    pub fn directory(&self) -> bool {
        self.mode & 0o170000 == 0o040000
    }
    pub fn regular(&self) -> bool {
        self.mode & 0o170000 == 0o100000
    }
}

pub(super) struct Client {
    pipe: Pipe,
    extensions: BTreeSet<Vec<u8>>,
    seq: u32,
}

impl Client {
    pub fn init(pipe: Pipe) -> Flow<Self> {
        let mut connection = Self {
            pipe,
            extensions: BTreeSet::new(),
            seq: 0,
        };
        let mut answer = connection
            .frame(1, 3, Fields::default())
            .map_err(|_| "no_sftp")?;
        if answer.take(1)?[0] != 2 || answer.number()? != 3 {
            return Err("no_sftp");
        }
        while answer.pos < answer.data.len() {
            let key = answer.bytes()?.to_vec();
            if answer.bytes()? == b"1" {
                connection.extensions.insert(key);
            }
        }
        Ok(connection)
    }
    pub fn supports(&self, extension: &str) -> bool {
        self.extensions.contains(extension.as_bytes())
    }
    fn frame(&mut self, op: u8, number: u32, args: Fields) -> Flow<Packet> {
        let mut request = (args.0.len() as u32 + 5).to_be_bytes().to_vec();
        request.push(op);
        request.extend(number.to_be_bytes());
        request.extend(args.0);
        self.pipe.write(&request).map_err(|_| BROKEN)?;
        let size = self.pipe.sftp_bytes(4).map_err(|_| BROKEN)?;
        let n = u32::from_be_bytes(size.try_into().map_err(|_| BROKEN)?) as usize;
        if !(5..=1024 * 1024).contains(&n) {
            return Err(BROKEN);
        }
        Ok(Packet {
            data: self.pipe.sftp_bytes(n).map_err(|_| BROKEN)?,
            pos: 0,
        })
    }
    pub fn call(&mut self, op: u8, args: Fields, expect: u8) -> Flow<Packet> {
        self.seq = self.seq.checked_add(1).ok_or(BROKEN)?;
        let mut response = self.frame(op, self.seq, args)?;
        let kind = response.take(1)?[0];
        if response.number()? != self.seq {
            return Err(BROKEN);
        }
        if kind == STATUS {
            match response.number()? {
                0 if expect == STATUS => (),
                1 => return Err(EOF),
                2 => return Err("missing"),
                3 => return Err("access"),
                8 => return Err("write_unsupported"),
                _ => return Err(BROKEN),
            }
        } else if kind != expect {
            return Err(BROKEN);
        }
        Ok(response)
    }
    pub fn action(&mut self, op: u8, args: Fields) -> Flow<()> {
        self.call(op, args, STATUS).map(|_| ())
    }
}
