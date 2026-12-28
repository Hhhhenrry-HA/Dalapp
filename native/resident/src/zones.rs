//! Zone databases for plan calendars. The kernel does wall-clock arithmetic;
//! these only answer the UTC offset of a zone at an instant. Unknown zones
//! are `Invalid`, never silently UTC.
use dalapp_kernel::{
    Error, Result,
    channels::{Zones, days_from_civil, month_len},
};
use std::{
    collections::HashMap,
    path::PathBuf,
    sync::{Arc, Mutex},
};

const HOUR: i64 = 3_600_000;
/// Real zone files are a few KiB; refuse anything that is clearly not one.
const MAX_FILE: u64 = 1 << 20;

/// Default when the platform supplies no zone database: only zones whose
/// offset never changes.
pub struct FixedZones;
impl Zones for FixedZones {
    fn offset_ms(&self, zone: &str, _: i64) -> Result<i64> {
        if matches!(zone, "UTC" | "Etc/UTC" | "Etc/GMT") {
            return Ok(0);
        }
        // POSIX-style names: Etc/GMT-8 is eight hours east of UTC.
        let rest = zone.strip_prefix("Etc/GMT").ok_or(Error::Invalid)?;
        let (sign, digits) = match rest.as_bytes().first() {
            Some(b'+') => (-1, &rest[1..]),
            Some(b'-') => (1, &rest[1..]),
            _ => return Err(Error::Invalid),
        };
        if digits.is_empty() || digits.len() > 2 || !digits.bytes().all(|c| c.is_ascii_digit()) {
            return Err(Error::Invalid);
        }
        let hours: i64 = digits.parse().map_err(|_| Error::Invalid)?;
        if (sign < 0 && hours > 12)
            || (sign > 0 && hours > 14)
            || digits.starts_with('0') && hours != 0
        {
            return Err(Error::Invalid);
        }
        Ok(sign * hours * HOUR)
    }
}

/// RFC 8536 files read from a host-supplied zoneinfo directory such as
/// `/usr/share/zoneinfo`. Parsed zones are kept for the process lifetime.
pub struct TzifZones {
    dir: PathBuf,
    cache: Mutex<HashMap<String, Arc<Tz>>>,
}
impl TzifZones {
    pub fn new(dir: PathBuf) -> Self {
        Self {
            dir,
            cache: Mutex::default(),
        }
    }
    fn zone(&self, name: &str) -> Result<Arc<Tz>> {
        if !valid_name(name) {
            return Err(Error::Invalid);
        }
        if let Some(tz) = self.cache.lock().map_err(|_| Error::Poisoned)?.get(name) {
            return Ok(tz.clone());
        }
        let mut path = self.dir.clone();
        path.extend(name.split('/'));
        let bytes = match std::fs::metadata(&path) {
            Ok(m) if m.is_file() && m.len() <= MAX_FILE => std::fs::read(&path)?,
            Ok(_) => return Err(Error::Invalid),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Err(Error::Invalid),
            Err(e) => return Err(e.into()),
        };
        let tz = Arc::new(Tz::parse(&bytes).ok_or(Error::Invalid)?);
        self.cache
            .lock()
            .map_err(|_| Error::Poisoned)?
            .insert(name.into(), tz.clone());
        Ok(tz)
    }
}
impl Zones for TzifZones {
    fn offset_ms(&self, zone: &str, utc_ms: i64) -> Result<i64> {
        Ok(self.zone(zone)?.offset(utc_ms.div_euclid(1000)) * 1000)
    }
}

fn valid_name(name: &str) -> bool {
    name.len() <= 255
        && name.split('/').all(|part| {
            !part.is_empty()
                && part
                    .bytes()
                    .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'_' | b'+' | b'-'))
        })
}

/// Offsets in seconds east of UTC.
struct Tz {
    transitions: Vec<(i64, i64)>,
    first: i64,
    footer: Option<Rule>,
}
impl Tz {
    fn offset(&self, t: i64) -> i64 {
        match self.transitions.partition_point(|&(at, _)| at <= t) {
            0 if self.transitions.is_empty() => {
                self.footer.as_ref().map_or(self.first, |r| r.offset(t))
            }
            0 => self.first,
            n if n == self.transitions.len() => self
                .footer
                .as_ref()
                .map_or(self.transitions[n - 1].1, |r| r.offset(t)),
            n => self.transitions[n - 1].1,
        }
    }

    fn parse(b: &[u8]) -> Option<Self> {
        let v1 = Header::read(b)?;
        if v1.version == 0 {
            return Self::block(b.get(44..)?, &v1, 4).map(|(tz, _)| tz);
        }
        let rest = b.get(44 + v1.len(4)?..)?;
        let v2 = Header::read(rest)?;
        let (mut tz, used) = Self::block(rest.get(44..)?, &v2, 8)?;
        let footer = rest.get(44 + used..)?;
        let footer = footer.strip_prefix(b"\n")?;
        let end = footer.iter().position(|&c| c == b'\n')?;
        let text = std::str::from_utf8(&footer[..end]).ok()?;
        if !text.is_empty() {
            tz.footer = Some(Rule::parse(text)?);
        }
        Some(tz)
    }

    fn block(b: &[u8], h: &Header, size: usize) -> Option<(Self, usize)> {
        let used = h.len(size)?;
        let b = b.get(..used)?;
        let int = |at: usize, n: usize| -> Option<i64> {
            let s = b.get(at..at + n)?;
            Some(if n == 8 {
                i64::from_be_bytes(s.try_into().ok()?)
            } else {
                i64::from(i32::from_be_bytes(s.try_into().ok()?))
            })
        };
        let types_at = h.timecnt * size + h.timecnt;
        let mut types = Vec::with_capacity(h.typecnt);
        for i in 0..h.typecnt {
            let off = int(types_at + i * 6, 4)?;
            if !(-89_999..=93_599).contains(&off) {
                return None;
            }
            types.push(off);
        }
        let mut transitions = Vec::with_capacity(h.timecnt);
        for i in 0..h.timecnt {
            let at = int(i * size, size)?;
            let index = usize::from(*b.get(h.timecnt * size + i)?);
            if transitions.last().is_some_and(|&(prev, _)| prev >= at) {
                return None;
            }
            transitions.push((at, *types.get(index)?));
        }
        let first = *types.first()?;
        Some((
            Self {
                transitions,
                first,
                footer: None,
            },
            used,
        ))
    }
}

struct Header {
    version: u8,
    isutcnt: usize,
    isstdcnt: usize,
    leapcnt: usize,
    timecnt: usize,
    typecnt: usize,
    charcnt: usize,
}
impl Header {
    fn read(b: &[u8]) -> Option<Self> {
        if b.get(..4)? != b"TZif" {
            return None;
        }
        let version = match *b.get(4)? {
            0 => 0,
            c @ b'2'..=b'4' => c,
            _ => return None,
        };
        let count = |i: usize| -> Option<usize> {
            let at = 20 + i * 4;
            usize::try_from(u32::from_be_bytes(b.get(at..at + 4)?.try_into().ok()?)).ok()
        };
        let h = Self {
            version,
            isutcnt: count(0)?,
            isstdcnt: count(1)?,
            leapcnt: count(2)?,
            timecnt: count(3)?,
            typecnt: count(4)?,
            charcnt: count(5)?,
        };
        let sane = h.typecnt > 0
            && h.typecnt <= 256
            && h.charcnt > 0
            && (h.isutcnt == 0 || h.isutcnt == h.typecnt)
            && (h.isstdcnt == 0 || h.isstdcnt == h.typecnt);
        sane.then_some(h)
    }
    /// Data block length for `size`-byte times (4 in v1, 8 in v2+).
    fn len(&self, size: usize) -> Option<usize> {
        self.timecnt
            .checked_mul(size + 1)?
            .checked_add(self.typecnt * 6)?
            .checked_add(self.charcnt)?
            .checked_add(self.leapcnt.checked_mul(size + 4)?)?
            .checked_add(self.isstdcnt)?
            .checked_add(self.isutcnt)
    }
}

/// POSIX TZ string from the TZif footer, e.g. `EST5EDT,M3.2.0,M11.1.0`.
struct Rule {
    std: i64,
    dst: Option<(i64, Date, i64, Date, i64)>,
}
#[derive(Clone, Copy)]
enum Date {
    /// Month, week 1-5 (5 = last), weekday 0 = Sunday.
    M(u32, u32, u32),
    /// Julian day 1-365, February 29 never counted.
    J(u32),
    /// Zero-based day 0-365, counting February 29.
    N(u32),
}

struct Cursor<'a>(&'a [u8]);
impl Cursor<'_> {
    fn peek(&self) -> Option<u8> {
        self.0.first().copied()
    }
    fn eat(&mut self, c: u8) -> bool {
        let hit = self.peek() == Some(c);
        if hit {
            self.0 = &self.0[1..];
        }
        hit
    }
    fn number(&mut self, max_digits: usize) -> Option<i64> {
        let n = self
            .0
            .iter()
            .take(max_digits)
            .take_while(|c| c.is_ascii_digit())
            .count();
        if n == 0 {
            return None;
        }
        let v = std::str::from_utf8(&self.0[..n]).ok()?.parse().ok()?;
        self.0 = &self.0[n..];
        Some(v)
    }
    fn name(&mut self) -> Option<()> {
        let n = if self.eat(b'<') {
            let n = self.0.iter().position(|&c| c == b'>')?;
            self.0 = &self.0[n + 1..];
            n
        } else {
            let n = self
                .0
                .iter()
                .take_while(|c| c.is_ascii_alphabetic())
                .count();
            self.0 = &self.0[n..];
            n
        };
        (n >= 3).then_some(())
    }
    /// `[+-]hh[:mm[:ss]]` in seconds; hours up to 167 for v3 rule times.
    fn time(&mut self) -> Option<i64> {
        let sign = if self.eat(b'-') {
            -1
        } else {
            self.eat(b'+');
            1
        };
        let h = self.number(3)?;
        let m = if self.eat(b':') { self.number(2)? } else { 0 };
        let s = if self.eat(b':') { self.number(2)? } else { 0 };
        (h <= 167 && m < 60 && s < 60).then_some(sign * (h * 3600 + m * 60 + s))
    }
    fn date(&mut self) -> Option<(Date, i64)> {
        let date = if self.eat(b'M') {
            let m = self.number(2)?;
            self.eat(b'.').then_some(())?;
            let w = self.number(1)?;
            self.eat(b'.').then_some(())?;
            let d = self.number(1)?;
            ((1..=12).contains(&m) && (1..=5).contains(&w) && d <= 6)
                .then_some(Date::M(m as u32, w as u32, d as u32))?
        } else if self.eat(b'J') {
            let n = self.number(3)?;
            (1..=365).contains(&n).then_some(Date::J(n as u32))?
        } else {
            let n = self.number(3)?;
            (n <= 365).then_some(Date::N(n as u32))?
        };
        let at = if self.eat(b'/') { self.time()? } else { 7200 };
        Some((date, at))
    }
}

impl Rule {
    fn parse(text: &str) -> Option<Self> {
        let mut c = Cursor(text.as_bytes());
        c.name()?;
        // POSIX offsets are west of UTC.
        let std = -c.time()?;
        if c.peek().is_none() {
            return Some(Self { std, dst: None });
        }
        c.name()?;
        let dst = if matches!(c.peek(), Some(b',') | None) {
            std + 3600
        } else {
            -c.time()?
        };
        c.eat(b',').then_some(())?;
        let (start, start_at) = c.date()?;
        c.eat(b',').then_some(())?;
        let (end, end_at) = c.date()?;
        c.peek().is_none().then_some(Self {
            std,
            dst: Some((dst, start, start_at, end, end_at)),
        })
    }

    fn offset(&self, t: i64) -> i64 {
        let Some((dst, start, start_at, end, end_at)) = self.dst else {
            return self.std;
        };
        let year = dalapp_kernel::channels::civil_from_days((t + self.std).div_euclid(86_400)).0;
        // Transition times are local: the start in standard time, the end in daylight time.
        let on = day(year, start) * 86_400 + start_at - self.std;
        let off = day(year, end) * 86_400 + end_at - dst;
        let daylight = if on < off {
            on <= t && t < off
        } else {
            !(off <= t && t < on)
        };
        if daylight { dst } else { self.std }
    }
}

fn day(year: i64, date: Date) -> i64 {
    match date {
        Date::M(m, w, d) => {
            let first = days_from_civil(year, m, 1);
            // 1970-01-01 was a Thursday (4).
            let first_wd = (first + 4).rem_euclid(7) as u32;
            let mut dom = 1 + (d + 7 - first_wd) % 7 + (w - 1) * 7;
            while dom > month_len(year, m) {
                dom -= 7;
            }
            first + i64::from(dom) - 1
        }
        Date::J(n) => {
            let jan1 = days_from_civil(year, 1, 1);
            let leap = month_len(year, 2) == 29;
            jan1 + i64::from(n) - 1 + i64::from(leap && n >= 60)
        }
        Date::N(n) => days_from_civil(year, 1, 1) + i64::from(n),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use dalapp_kernel::channels::{Repeat, Timing};

    fn at(y: i64, m: u32, d: u32, h: i64, mi: i64) -> i64 {
        (days_from_civil(y, m, d) * 86_400 + h * 3600 + mi * 60) * 1000
    }
    /// A minimal RFC 8536 v2 file: empty v1 block, then 64-bit data and footer.
    fn tzif(transitions: &[(i64, u8)], types: &[(i32, bool)], footer: &str) -> Vec<u8> {
        let header = |timecnt: usize| {
            let mut h = b"TZif2".to_vec();
            h.extend([0; 15]);
            for n in [0, 0, 0, timecnt, types.len(), 4] {
                h.extend((n as u32).to_be_bytes());
            }
            h
        };
        let mut out = header(0);
        for &(off, dst) in types {
            out.extend(off.to_be_bytes());
            out.extend([u8::from(dst), 0]);
        }
        out.extend(b"ZZZ\0");
        out.extend(header(transitions.len()));
        for &(t, _) in transitions {
            out.extend(t.to_be_bytes());
        }
        out.extend(transitions.iter().map(|&(_, i)| i));
        for &(off, dst) in types {
            out.extend(off.to_be_bytes());
            out.extend([u8::from(dst), 0]);
        }
        out.extend(b"ZZZ\0");
        out.extend(format!("\n{footer}\n").bytes());
        out
    }
    fn zones() -> (tempfile::TempDir, TzifZones) {
        let root = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../target/tmp");
        std::fs::create_dir_all(&root).unwrap();
        let dir = tempfile::tempdir_in(root).unwrap();
        std::fs::create_dir(dir.path().join("America")).unwrap();
        std::fs::create_dir(dir.path().join("Asia")).unwrap();
        // 2026 only; later years come from the footer rule.
        let ny = tzif(
            &[
                (at(2026, 3, 8, 7, 0) / 1000, 1),
                (at(2026, 11, 1, 6, 0) / 1000, 0),
            ],
            &[(-18_000, false), (-14_400, true)],
            "EST5EDT,M3.2.0,M11.1.0",
        );
        std::fs::write(dir.path().join("America/New_York"), ny).unwrap();
        let sh = tzif(&[], &[(28_800, false)], "CST-8");
        std::fs::write(dir.path().join("Asia/Shanghai"), sh).unwrap();
        let zones = TzifZones::new(dir.path().into());
        (dir, zones)
    }
    fn daily(start: &str, zone: &str) -> Timing {
        Timing {
            start: start.into(),
            zone: zone.into(),
            repeat: Repeat::Daily,
        }
    }

    #[test]
    fn gap_moves_forward_once_and_overlap_runs_once_at_the_earlier_instant() {
        let (_dir, z) = zones();
        let gap = daily("2026-03-07T02:30", "America/New_York");
        // 02:30 does not exist on 03-08: run at 03:30 EDT, then back to 02:30 EDT.
        assert_eq!(
            gap.next_after(&z, at(2026, 3, 8, 6, 59)).unwrap(),
            Some(at(2026, 3, 8, 7, 30))
        );
        assert_eq!(
            gap.next_after(&z, at(2026, 3, 8, 7, 30)).unwrap(),
            Some(at(2026, 3, 9, 6, 30))
        );
        let overlap = daily("2026-10-31T01:30", "America/New_York");
        // 01:30 happens twice on 11-01: only the EDT one.
        assert_eq!(
            overlap.next_after(&z, at(2026, 11, 1, 4, 55)).unwrap(),
            Some(at(2026, 11, 1, 5, 30))
        );
        assert_eq!(
            overlap.next_after(&z, at(2026, 11, 1, 5, 30)).unwrap(),
            Some(at(2026, 11, 2, 6, 30))
        );
        // Past the last listed transition the footer rule takes over.
        assert_eq!(
            gap.next_after(&z, at(2027, 3, 14, 6, 59)).unwrap(),
            Some(at(2027, 3, 14, 7, 30))
        );
        assert_eq!(
            z.offset_ms("America/New_York", at(2030, 7, 1, 0, 0))
                .unwrap(),
            -4 * HOUR
        );
    }

    #[test]
    fn month_end_clamps_from_the_original_anchor_in_a_real_zone() {
        let (_dir, z) = zones();
        let monthly = Timing {
            repeat: Repeat::Monthly,
            ..daily("2028-01-31T08:00", "Asia/Shanghai")
        };
        assert_eq!(
            monthly.next_after(&z, at(2028, 2, 23, 12, 0)).unwrap(),
            Some(at(2028, 2, 29, 0, 0))
        );
        assert_eq!(
            monthly.next_after(&z, at(2028, 2, 29, 0, 0)).unwrap(),
            Some(at(2028, 3, 31, 0, 0))
        );
        assert_eq!(
            monthly.next_after(&z, at(2029, 1, 31, 3, 15)).unwrap(),
            Some(at(2029, 2, 28, 0, 0))
        );
    }

    #[test]
    fn unknown_or_escaping_zone_names_are_invalid_not_utc() {
        let (_dir, z) = zones();
        for bad in [
            "Mars/Base",
            "../America/New_York",
            "/etc/passwd",
            "America//New_York",
            "America/New_York/",
        ] {
            assert!(matches!(z.offset_ms(bad, 0), Err(Error::Invalid)), "{bad}");
        }
        assert!(matches!(
            FixedZones.offset_ms("Asia/Shanghai", 0),
            Err(Error::Invalid)
        ));
        assert_eq!(FixedZones.offset_ms("Etc/GMT-8", 0).unwrap(), 8 * HOUR);
    }
}
