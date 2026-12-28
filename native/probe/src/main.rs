//! Headless Windows/Linux acceptance host. No pipe, socket, automatic home or installed service.
use dalapp_kernel::{CHUNK_BYTES, Error, Home, Phase, Result};
use dalapp_probe::{Lab, Sample, journey};
use serde_json::{Value, json};
use std::{env, fs, path::Path, time::Instant};

fn size(path: &Path) -> std::io::Result<u64> {
    let mut total = 0;
    for item in fs::read_dir(path)? {
        let entry = item?;
        if entry.file_type()?.is_dir() {
            total += size(&entry.path())?;
        } else {
            total += entry.metadata()?.len();
        }
    }
    Ok(total)
}

#[cfg(windows)]
fn peak_working_set() -> std::io::Result<Option<usize>> {
    use windows_sys::Win32::System::{
        ProcessStatus::{GetProcessMemoryInfo, PROCESS_MEMORY_COUNTERS},
        Threading::GetCurrentProcess,
    };
    let mut stats = PROCESS_MEMORY_COUNTERS::default();
    let size = std::mem::size_of_val(&stats) as u32;
    // SAFETY: current process pseudo-handle; `stats` is writable for exactly `size` bytes.
    if unsafe { GetProcessMemoryInfo(GetCurrentProcess(), &mut stats, size) } == 0 {
        return Err(std::io::Error::last_os_error());
    }
    Ok(Some(stats.PeakWorkingSetSize))
}

#[cfg(target_os = "linux")]
fn peak_working_set() -> std::io::Result<Option<usize>> {
    let status = fs::read_to_string("/proc/self/status")?;
    let kib = status.lines().find_map(|line| {
        line.strip_prefix("VmHWM:")?
            .split_whitespace()
            .next()?
            .parse::<usize>()
            .ok()
    });
    Ok(kib.map(|n| n * 1024))
}

#[cfg(not(any(windows, target_os = "linux")))]
fn peak_working_set() -> std::io::Result<Option<usize>> {
    Ok(None)
}

fn measure(root: &Path, sample: &Sample, history: usize) -> Result<([u128; 5], usize, u64)> {
    let dir = tempfile::tempdir_in(root)?;
    let parent = dir.path();
    let lab = Lab::create(parent, sample, history)?;
    let before = size(parent)?;
    let now = Instant::now();
    let run = lab.direct(&lab.submit)?;
    let admit = now.elapsed().as_micros();
    let now = Instant::now();
    assert_eq!(lab.home.status(&lab.owner, run)?.phase, Phase::Accepted);
    let query = now.elapsed().as_micros();
    lab.home.prepare(run, &lab.service)?;
    let ticket = lab.home.preview(&lab.owner, run)?.ticket;
    let now = Instant::now();
    let v = lab
        .home
        .decide(&lab.owner, &ticket, true)?
        .ok_or(Error::Stale)?
        .commit()?;
    let result = lab.fetch(&v)?;
    let deliver = now.elapsed().as_micros();
    assert_eq!(result, sample.expected.as_bytes());
    drop(lab.home);
    let now = Instant::now();
    let home = Home::open(&parent.join("a"), &lab.owner)?;
    let latest = home.latest(&lab.owner, &lab.target)?;
    assert_eq!(latest, run);
    assert_eq!(home.status(&lab.owner, run)?.delivery.as_ref(), Some(&v));
    let reopen = now.elapsed().as_micros();
    let mut second = lab.submit;
    second.request = "to-stop".into();
    home.submit(&lab.owner, &second)?;
    let id = home.latest(&lab.owner, &lab.target)?;
    let now = Instant::now();
    home.stop(&lab.owner, id)?;
    assert_eq!(home.status(&lab.owner, id)?.phase, Phase::Stopped);
    let stop = now.elapsed().as_micros();
    let growth = size(parent)? - before;
    Ok(([admit, query, deliver, reopen, stop], result.len(), growth))
}

fn profile(root: &Path, case: &str) -> Result<Value> {
    let mut sample = Sample::load();
    let history = if case == "long" { 1000 } else { 1 };
    if case == "large" {
        let extra = ("x".repeat(16383) + "\n").repeat(48);
        sample.minutes.push_str(&extra);
        sample.expected.pop();
        sample.expected.push_str(&extra);
        sample.expected.push('\n');
    }
    let history_bytes = sample
        .history(history)
        .iter()
        .map(String::len)
        .sum::<usize>();
    let (_, bytes, growth) = measure(root, &sample, history)?;
    let mut rows = Vec::new();
    for _ in 0..20 {
        let (row, n, g) = measure(root, &sample, history)?;
        assert_eq!((n, g), (bytes, growth));
        rows.push(row);
    }
    let percentiles: Vec<_> = (0..5)
        .map(|i| {
            let mut times: Vec<_> = rows.iter().map(|r| r[i]).collect();
            times.sort_unstable();
            [times[9], times[18]]
        })
        .collect();
    Ok(
        json!({"case":case,"history":history,"source_bytes":sample.minutes.len(),"output_bytes":bytes,
        "history_bytes":history_bytes,"chunks":bytes.div_ceil(CHUNK_BYTES),"disk_growth_bytes":growth,"median_p95_us":percentiles,"rows_us":rows}),
    )
}

fn main() -> Result<()> {
    let exe = env::current_exe()?;
    let parent = exe.parent().ok_or(Error::Storage)?;
    let root = tempfile::tempdir_in(parent)?;
    match env::args().nth(1).as_deref() {
        None => {
            for forwarded in [false, true] {
                let dir = tempfile::tempdir_in(root.path())?;
                journey(dir.path(), forwarded)?;
                println!(
                    "{}",
                    json!({"forwarded":forwarded,"versions_verified":2,"restored":true})
                );
            }
        }
        Some("--measure") => {
            let mut data = Vec::new();
            for case in ["short", "long", "large"] {
                data.push(profile(root.path(), case)?);
            }
            println!(
                "{}",
                json!({"os":env::consts::OS,"arch":env::consts::ARCH,"exe_bytes":fs::metadata(&exe)?.len(),
                "peak_working_set_bytes":peak_working_set()?,"order":["admit","query","deliver_and_read","reopen","stop"],"samples":data})
            );
        }
        _ => return Err(Error::Invalid),
    }
    Ok(())
}
