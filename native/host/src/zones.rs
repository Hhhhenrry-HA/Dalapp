//! Plan-calendar zones from the system ICU (Windows 10 1903+, icuin.dll).
//! No bundled zone data and no UTC fallback: a zone that ICU does not list as
//! a system zone is `Invalid`.
use dalapp_kernel::{Error, Result, channels::Zones};
use std::ptr::null;
use windows_sys::Win32::Globalization::{
    U_ZERO_ERROR, UCAL_DEFAULT, UCAL_DST_OFFSET, UCAL_ZONE_OFFSET, ucal_close, ucal_get,
    ucal_getCanonicalTimeZoneID, ucal_open, ucal_setMillis,
};

pub struct IcuZones;

fn known(id: &[u16]) -> bool {
    let mut canonical = [0u16; 128];
    let mut system = 0i8;
    let mut status = U_ZERO_ERROR;
    // SAFETY: input and output buffers are valid for the stated lengths.
    let len = unsafe {
        ucal_getCanonicalTimeZoneID(
            id.as_ptr(),
            id.len() as i32,
            canonical.as_mut_ptr(),
            canonical.len() as i32,
            &mut system,
            &mut status,
        )
    };
    // Unknown IDs canonicalize to "Etc/Unknown" with system == 0 or fail.
    status <= U_ZERO_ERROR && system != 0 && len > 0
}

impl Zones for IcuZones {
    fn offset_ms(&self, zone: &str, utc_ms: i64) -> Result<i64> {
        if zone.is_empty() || zone.len() > 64 || !zone.bytes().all(|b| b.is_ascii_graphic()) {
            return Err(Error::Invalid);
        }
        let id: Vec<u16> = zone.encode_utf16().collect();
        if !known(&id) {
            return Err(Error::Invalid);
        }
        let mut status = U_ZERO_ERROR;
        // SAFETY: id buffer valid for its length; a null locale is the default.
        let calendar = unsafe {
            ucal_open(
                id.as_ptr(),
                id.len() as i32,
                null(),
                UCAL_DEFAULT,
                &mut status,
            )
        };
        if calendar.is_null() || status > U_ZERO_ERROR {
            if !calendar.is_null() {
                // SAFETY: calendar opened above.
                unsafe { ucal_close(calendar) };
            }
            return Err(Error::Invalid);
        }
        // SAFETY: the calendar is live until ucal_close below.
        let offset = unsafe {
            ucal_setMillis(calendar, utc_ms as f64, &mut status);
            let zone = ucal_get(calendar as *const _, UCAL_ZONE_OFFSET, &mut status);
            let dst = ucal_get(calendar as *const _, UCAL_DST_OFFSET, &mut status);
            ucal_close(calendar);
            i64::from(zone) + i64::from(dst)
        };
        if status > U_ZERO_ERROR {
            return Err(Error::Invalid);
        }
        Ok(offset)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const HOUR: i64 = 3_600_000;

    #[test]
    fn system_icu_answers_real_offsets_and_refuses_unknown_zones() {
        let zones = IcuZones;
        // 2026-06-01T00:00Z
        let summer = 1_780_272_000_000;
        // 2026-01-15T00:00Z
        let winter = 1_768_435_200_000;
        assert_eq!(zones.offset_ms("Asia/Shanghai", summer).unwrap(), 8 * HOUR);
        assert_eq!(
            zones.offset_ms("America/New_York", summer).unwrap(),
            -4 * HOUR
        );
        assert_eq!(
            zones.offset_ms("America/New_York", winter).unwrap(),
            -5 * HOUR
        );
        // 2026-03-08T06:59:59Z / 07:00Z straddle New York's spring-forward.
        let switch = 1_772_953_200_000;
        assert_eq!(
            zones.offset_ms("America/New_York", switch - 1000).unwrap(),
            -5 * HOUR
        );
        assert_eq!(
            zones.offset_ms("America/New_York", switch).unwrap(),
            -4 * HOUR
        );
        for bad in ["Mars/Base", "", "Asia/Shanghai\0"] {
            assert!(
                matches!(zones.offset_ms(bad, summer), Err(Error::Invalid)),
                "{bad:?}"
            );
        }
    }
}
