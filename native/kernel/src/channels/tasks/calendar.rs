//! Plan calendar. Wall-clock arithmetic lives here; the host's zone database
//! only answers "what is the UTC offset of this zone at this instant".
use crate::{Error, Result};
use serde::{Deserialize, Serialize};

const DAY: i64 = 86_400_000;
/// Platform schedulers defer periodic work below this; a shorter plan would
/// only pile up missed slots.
pub const MIN_INTERVAL_MS: i64 = 15 * 60_000;
/// 9999-12-31T23:59:59.999Z, the last instant a calendar can name.
pub const LAST_DUE: i64 = 253_402_300_799_999;
/// No civil zone is further than this from UTC.
const MAX_OFFSET: i64 = 26 * 3_600_000;

/// Host-supplied zone database. An unknown zone is `Invalid`; an
/// implementation must never fall back to UTC.
pub trait Zones {
    /// Offset east of UTC, in milliseconds, in force at the UTC instant.
    fn offset_ms(&self, zone: &str, utc_ms: i64) -> Result<i64>;
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Repeat {
    Once,
    /// Elapsed time from the first occurrence, independent of wall clocks.
    Interval {
        ms: i64,
    },
    Daily,
    /// ISO weekdays, Monday 1 through Sunday 7, ascending.
    Weekly {
        days: Vec<u8>,
    },
    /// The start's day of month, clamped to shorter months.
    Monthly,
}

#[derive(Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum RepeatChoice {
    Once,
    Daily,
    Weekly,
    Monthly,
    Interval,
}

impl From<&Repeat> for RepeatChoice {
    fn from(repeat: &Repeat) -> Self {
        match repeat {
            Repeat::Once => Self::Once,
            Repeat::Daily => Self::Daily,
            Repeat::Weekly { .. } => Self::Weekly,
            Repeat::Monthly => Self::Monthly,
            Repeat::Interval { .. } => Self::Interval,
        }
    }
}

impl Repeat {
    pub(super) fn minutes(&self) -> Option<i64> {
        match self {
            Self::Interval { ms } => Some(ms / 60_000),
            _ => None,
        }
    }
}

impl RepeatChoice {
    pub fn edit(self, start: &str, minutes: &str, previous: Option<&Timing>) -> Option<Repeat> {
        Some(match self {
            Self::Once => Repeat::Once,
            Self::Daily => Repeat::Daily,
            Self::Weekly => {
                let day = weekday(parse_start(start)?.days);
                if let Some(previous) = previous
                    && let Repeat::Weekly { days } = &previous.repeat
                    && (days.len() > 1
                        || parse_start(&previous.start).is_some_and(|old| weekday(old.days) == day))
                {
                    previous.repeat.clone()
                } else {
                    Repeat::Weekly { days: vec![day] }
                }
            }
            Self::Monthly => Repeat::Monthly,
            Self::Interval => {
                let minutes = minutes.parse::<i64>().ok()?;
                if let Some(previous) = previous
                    && previous.repeat.minutes() == Some(minutes)
                {
                    previous.repeat.clone()
                } else {
                    let ms = minutes.checked_mul(60_000)?;
                    if !(MIN_INTERVAL_MS..=LAST_DUE).contains(&ms) {
                        return None;
                    }
                    Repeat::Interval { ms }
                }
            }
        })
    }
}

/// `start` is a local `YYYY-MM-DDTHH:MM[:SS]` in IANA `zone`.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Timing {
    pub start: String,
    pub zone: String,
    pub repeat: Repeat,
}

pub fn days_from_civil(y: i64, m: u32, d: u32) -> i64 {
    let y = if m <= 2 { y - 1 } else { y };
    let era = y.div_euclid(400);
    let yoe = y - era * 400;
    let (m, d) = (i64::from(m), i64::from(d));
    let doy = (153 * if m > 2 { m - 3 } else { m + 9 } + 2) / 5 + d - 1;
    era * 146_097 + yoe * 365 + yoe / 4 - yoe / 100 + doy - 719_468
}

pub fn civil_from_days(days: i64) -> (i64, u32, u32) {
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = (doy - (153 * mp + 2) / 5 + 1) as u32;
    let m = (if mp < 10 { mp + 3 } else { mp - 9 }) as u32;
    (yoe + era * 400 + i64::from(m <= 2), m, d)
}

pub fn month_len(y: i64, m: u32) -> u32 {
    match m {
        2 if (y % 4 == 0 && y % 100 != 0) || y % 400 == 0 => 29,
        2 => 28,
        4 | 6 | 9 | 11 => 30,
        _ => 31,
    }
}

/// ISO weekday of a day count since 1970-01-01 (a Thursday).
pub fn weekday(days: i64) -> u8 {
    ((days + 3).rem_euclid(7) + 1) as u8
}

struct Wall {
    days: i64,
    ms: i64,
}

fn parse_start(s: &str) -> Option<Wall> {
    let b = s.as_bytes();
    if !(b.len() == 16 || b.len() == 19)
        || [(4, b'-'), (7, b'-'), (10, b'T'), (13, b':')]
            .iter()
            .any(|&(i, c)| b[i] != c)
    {
        return None;
    }
    let num = |from: usize, to: usize| -> Option<i64> {
        let t = s.get(from..to)?;
        t.bytes()
            .all(|c| c.is_ascii_digit())
            .then(|| t.parse().ok())?
    };
    let (y, m, d, h, mi) = (
        num(0, 4)?,
        num(5, 7)?,
        num(8, 10)?,
        num(11, 13)?,
        num(14, 16)?,
    );
    let sec = if b.len() == 19 {
        (b[16] == b':').then(|| num(17, 19))??
    } else {
        0
    };
    if !(1970..=9999).contains(&y) || !(1..=12).contains(&m) || h > 23 || mi > 59 || sec > 59 {
        return None;
    }
    let m = m as u32;
    if d < 1 || d > i64::from(month_len(y, m)) {
        return None;
    }
    Some(Wall {
        days: days_from_civil(y, m, d as u32),
        ms: ((h * 60 + mi) * 60 + sec) * 1000,
    })
}

fn offset(zones: &dyn Zones, zone: &str, at: i64) -> Result<i64> {
    let o = zones.offset_ms(zone, at)?;
    if o.abs() > MAX_OFFSET {
        return Err(Error::Invalid);
    }
    Ok(o)
}

/// java.time's resolution: an overlap takes the earlier instant; a gap uses
/// the offset before it, which moves the wall time forward by the gap.
fn to_utc(zones: &dyn Zones, zone: &str, local: i64) -> Result<i64> {
    let before = offset(zones, zone, local - DAY)?;
    let mut best: Option<i64> = None;
    for probe in [local - DAY, local, local + DAY] {
        let o = offset(zones, zone, probe)?;
        let t = local - o;
        if offset(zones, zone, t)? == o {
            best = Some(best.map_or(t, |b| b.min(t)));
        }
    }
    Ok(best.unwrap_or(local - before))
}

impl Timing {
    /// Structure only; resolving the zone happens in `next_after`.
    pub(crate) fn check(&self) -> Result<()> {
        let zone = !self.zone.is_empty()
            && self.zone.len() <= 255
            && !self.zone.chars().any(char::is_control);
        let repeat = match &self.repeat {
            Repeat::Interval { ms } => (MIN_INTERVAL_MS..=LAST_DUE).contains(ms),
            Repeat::Weekly { days } => {
                !days.is_empty()
                    && days.windows(2).all(|w| w[0] < w[1])
                    && days.iter().all(|d| (1..=7).contains(d))
            }
            Repeat::Once | Repeat::Daily | Repeat::Monthly => true,
        };
        if zone && repeat && parse_start(&self.start).is_some() {
            Ok(())
        } else {
            Err(Error::Invalid)
        }
    }

    /// The first calendar slot strictly after `after`. Missed slots collapse:
    /// a late caller gets the next future slot, never a backlog. `None` once
    /// a one-shot has passed or past the last nameable instant.
    pub fn next_after(&self, zones: &dyn Zones, after: i64) -> Result<Option<i64>> {
        self.check()?;
        let wall = parse_start(&self.start).ok_or(Error::Invalid)?;
        let at = |days: i64| to_utc(zones, &self.zone, days * DAY + wall.ms);
        let first = at(wall.days)?;
        if after < first {
            return Ok((first <= LAST_DUE).then_some(first));
        }
        let today = (after + offset(zones, &self.zone, after)?).div_euclid(DAY);
        let next = match &self.repeat {
            Repeat::Once => None,
            Repeat::Interval { ms } => ((after - first) / ms + 1)
                .checked_mul(*ms)
                .and_then(|s| first.checked_add(s)),
            Repeat::Daily | Repeat::Weekly { .. } => {
                // Start one day early: a gap shift can carry yesterday's slot past midnight.
                let from = wall.days.max(today - 1);
                let mut found = None;
                for day in from..from + 16 {
                    let runs = match &self.repeat {
                        Repeat::Weekly { days } => days.contains(&weekday(day)),
                        _ => true,
                    };
                    if runs {
                        let t = at(day)?;
                        if t > after {
                            found = Some(t);
                            break;
                        }
                    }
                }
                Some(found.ok_or(Error::Invalid)?)
            }
            Repeat::Monthly => {
                let (ay, am, ad) = civil_from_days(wall.days);
                let (ty, tm, _) = civil_from_days(today);
                let base = ay * 12 + i64::from(am) - 1;
                // Always from the anchor, so 31 -> 28 -> 31, never 31 -> 28 -> 28.
                let first = (ty * 12 + i64::from(tm) - 1 - base - 1).max(0);
                let mut found = None;
                for index in first..first + 4 {
                    let months = base + index;
                    let (y, m) = (months.div_euclid(12), (months.rem_euclid(12) + 1) as u32);
                    if y > 9999 {
                        break;
                    }
                    let t = at(days_from_civil(y, m, ad.min(month_len(y, m))))?;
                    if t > after {
                        found = Some(t);
                        break;
                    }
                }
                found
            }
        };
        Ok(next.filter(|n| *n <= LAST_DUE))
    }

    /// First slot at or after `now`: what a new, moved or resumed plan waits for.
    pub(crate) fn upcoming(&self, zones: &dyn Zones, now: i64) -> Result<i64> {
        self.next_after(zones, now.checked_sub(1).ok_or(Error::Invalid)?)?
            .filter(|due| *due >= 0)
            .ok_or(Error::Invalid)
    }
}
