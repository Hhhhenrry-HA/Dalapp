//! Only the binary for the current CPU, with a manifest pinned by the owner.
use super::*;
use std::collections::BTreeMap;

const MAX: usize = 128 << 20;
#[cfg(target_arch = "x86_64")]
const TARGET: (&str, u16, &str) = ("amd64", 62, "/lib64/ld-linux-x86-64.so.2");
#[cfg(target_arch = "aarch64")]
const TARGET: (&str, u16, &str) = ("arm64", 183, "/lib/ld-linux-aarch64.so.1");
pub(super) const ARCH: &str = TARGET.0;

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct Target {
    file: String,
    sha256: String,
    size: usize,
}
#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct Manifest {
    os: String,
    program: String,
    schema: u8,
    targets: BTreeMap<String, Target>,
}

pub(super) fn manifest(raw: &[u8], pin: &str) -> Result<()> {
    parse(raw, pin).map(|_| ())
}
fn parse(raw: &[u8], pin: &str) -> Result<Target> {
    require(raw.len() <= SMALL && digest(raw) == pin, "MANIFEST_PIN")?;
    let mut value: Manifest = serde_json::from_slice(raw)?;
    require(
        value.schema == 1
            && value.os == "linux"
            && value.program == PROGRAM
            && value.targets.len() == 2
            && encode(&value)? == raw,
        "MANIFEST_SCHEMA",
    )?;
    for arch in ["amd64", "arm64"] {
        let target = value
            .targets
            .get(arch)
            .ok_or_else(|| Failure::new("manifest", "MANIFEST_TARGET"))?;
        require(
            target.file == format!("{PROGRAM}-linux-{arch}")
                && (1..=MAX).contains(&target.size)
                && hex(&target.sha256, 64),
            "MANIFEST_TARGET",
        )?;
    }
    value
        .targets
        .remove(ARCH)
        .ok_or_else(|| Failure::new("manifest", "ARCH_MISMATCH"))
}

fn elf(data: &[u8]) -> Result<()> {
    require(
        data.len() >= 64 && data[..7] == *b"\x7fELF\x02\x01\x01" && matches!(data[7], 0 | 3),
        "ELF_HEADER",
    )?;
    // All offsets below are inside either the 64-byte header or a bounded
    // 56-byte program header. No offsets supplied by the file are trusted.
    let word = |p: usize| u16::from_le_bytes([data[p], data[p + 1]]);
    let dword = |p: usize| u32::from_le_bytes(data[p..p + 4].try_into().expect("bounded header"));
    let long = |p: usize| u64::from_le_bytes(data[p..p + 8].try_into().expect("bounded header"));
    let entry = long(24);
    let headers = long(32) as usize;
    let count = word(56) as usize;
    require(word(18) == TARGET.1, "ARCH_MISMATCH")?;
    require(
        matches!(word(16), 2 | 3)
            && dword(20) == 1
            && entry > 0
            && word(52) == 64
            && word(54) == 56
            && (1..65535).contains(&count)
            && (64..=data.len()).contains(&headers)
            && 56 * count <= data.len() - headers,
        "ELF_PROGRAM_HEADERS",
    )?;
    let mut executable = false;
    let mut interpreter = false;
    for i in 0..count {
        let h = headers + 56 * i;
        let offset = long(h + 8);
        let size = long(h + 32);
        let file_range = offset
            .checked_add(size)
            .is_some_and(|end| end <= data.len() as u64);
        match dword(h) {
            1 => {
                let address = long(h + 16);
                let memory = long(h + 40);
                let align = long(h + 48);
                require(
                    file_range
                        && memory >= size
                        && address.checked_add(memory).is_some()
                        && (align <= 1
                            || align.is_power_of_two() && offset % align == address % align),
                    "ELF_LOAD",
                )?;
                executable |= dword(h + 4) & 1 == 1 && (address..address + size).contains(&entry);
            }
            3 => {
                require(
                    !interpreter
                        && file_range
                        && size == TARGET.2.len() as u64 + 1
                        && data[offset as usize..(offset + size) as usize].strip_suffix(&[0])
                            == Some(TARGET.2.as_bytes()),
                    "ELF_GNU_LOADER",
                )?;
                interpreter = true;
            }
            _ => {}
        }
    }
    require(executable && interpreter, "ELF_ENTRY")
}

pub(super) struct Package {
    pub pin: String,
    raw: Vec<u8>,
    data: Vec<u8>,
}
impl Package {
    pub fn load(source: &Path, pin: &str) -> Result<Self> {
        let raw = read(&source.join(MANIFEST), SMALL, &[])?;
        let target = parse(&raw, pin)?;
        let data = read(&source.join(&target.file), target.size, &[])?;
        Self::verified(raw, pin, target, data)
    }
    pub fn running(raw: &[u8], pin: &str, file: &File) -> Result<Self> {
        let target = parse(raw, pin)?;
        let mut data = Vec::with_capacity(target.size);
        file.take(target.size as u64 + 1).read_to_end(&mut data)?;
        Self::verified(raw.to_vec(), pin, target, data)
    }
    fn verified(raw: Vec<u8>, pin: &str, target: Target, data: Vec<u8>) -> Result<Self> {
        require(
            data.len() == target.size && digest(&data) == target.sha256,
            "ARTIFACT_MISMATCH",
        )?;
        elf(&data)?;
        Ok(Self {
            pin: pin.into(),
            raw,
            data,
        })
    }
    pub fn stage(self, user: &Account) -> Result<String> {
        let slots = user.ensure(&format!("{INSTALL}/slots"))?;
        private(&slots)?;
        let token = format!("{}-{ARCH}-{}", self.pin, nonce()?);
        let folder = slots.join(&token);
        fs::DirBuilder::new().mode(0o700).create(&folder)?;
        account::exclusive(&folder.join(MANIFEST), &self.raw, 0o600)?;
        account::exclusive(&folder.join(PROGRAM), &self.data, 0o500)?;
        drop(self);
        sync(&folder)?;
        sync(&slots)?;
        runtime(&slot(user, &token)?, &user.root)?;
        Ok(token)
    }
}
pub(super) fn slot_pin(token: &str) -> Result<&str> {
    let mut parts = token.split('-');
    let pin = parts.next().unwrap_or_default();
    require(
        hex(pin, 64)
            && parts.next() == Some(ARCH)
            && parts.next().is_some_and(|suffix| hex(suffix, 32))
            && parts.next().is_none(),
        "SLOT",
    )?;
    Ok(pin)
}
pub(super) fn slot(user: &Account, token: &str) -> Result<PathBuf> {
    let pin = slot_pin(token)?;
    let slots = user.base.join("slots");
    private(&slots)?;
    let folder = slots.join(token);
    private(&folder)?;
    let raw = read(&folder.join(MANIFEST), SMALL, &[0o600])?;
    let target = parse(&raw, pin)?;
    let program = folder.join(PROGRAM);
    let data = read(&program, target.size, &[0o500])?;
    Package::verified(raw, pin, target, data)?;
    Ok(program)
}
pub(super) fn runtime(program: &Path, root: &Path) -> Result<()> {
    system(command(TARGET.2).arg("--verify").arg(program), "loader")?;
    system(command(TARGET.2).arg("--list").arg(program), "dependencies")?;
    require(Path::new("/proc/self/fd").is_dir(), "PROC")?;
    require(Path::new("/usr/share/zoneinfo/UTC").is_file(), "TZDATA")?;
    require(
        host(program, "check-runtime", root, None, None)?.is_null(),
        "UNCONFIRMED",
    )
}
