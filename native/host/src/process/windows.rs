use super::{Capture, Outcome, POLL, feed_stdin, spawn};
use std::{
    io,
    mem::{size_of, zeroed},
    os::windows::{
        io::{AsRawHandle, FromRawHandle, OwnedHandle},
        process::CommandExt,
    },
    process::{Child, Command},
    ptr::null,
    thread,
    time::{Duration, Instant},
};
use windows_sys::Win32::{
    Foundation::WAIT_OBJECT_0,
    System::{
        JobObjects::{
            AssignProcessToJobObject, CreateJobObjectW, IsProcessInJob,
            JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE, JOBOBJECT_BASIC_ACCOUNTING_INFORMATION,
            JOBOBJECT_EXTENDED_LIMIT_INFORMATION, JobObjectBasicAccountingInformation,
            JobObjectBasicProcessIdList, JobObjectExtendedLimitInformation,
            QueryInformationJobObject, SetInformationJobObject, TerminateJobObject,
        },
        Threading::{
            CREATE_NO_WINDOW, CREATE_SUSPENDED, OpenProcess, PROCESS_QUERY_LIMITED_INFORMATION,
            PROCESS_SYNCHRONIZE, WaitForSingleObject,
        },
    },
};

#[link(name = "ntdll")]
unsafe extern "system" {
    fn NtResumeProcess(process: *mut core::ffi::c_void) -> i32;
}

fn job() -> io::Result<OwnedHandle> {
    let handle = unsafe { CreateJobObjectW(null(), null()) };
    if handle.is_null() {
        return Err(io::Error::last_os_error());
    }
    // The job is unnamed, non-inheritable and uniquely owned by this runner.
    let job = unsafe { OwnedHandle::from_raw_handle(handle) };
    let mut limits: JOBOBJECT_EXTENDED_LIMIT_INFORMATION = unsafe { zeroed() };
    limits.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
    if unsafe {
        SetInformationJobObject(
            handle,
            JobObjectExtendedLimitInformation,
            (&limits as *const JOBOBJECT_EXTENDED_LIMIT_INFORMATION).cast(),
            size_of::<JOBOBJECT_EXTENDED_LIMIT_INFORMATION>() as u32,
        )
    } == 0
    {
        return Err(io::Error::last_os_error());
    }
    Ok(job)
}

fn accounting(job: &OwnedHandle) -> io::Result<JOBOBJECT_BASIC_ACCOUNTING_INFORMATION> {
    let mut accounting: JOBOBJECT_BASIC_ACCOUNTING_INFORMATION = unsafe { zeroed() };
    if unsafe {
        QueryInformationJobObject(
            job.as_raw_handle(),
            JobObjectBasicAccountingInformation,
            (&mut accounting as *mut JOBOBJECT_BASIC_ACCOUNTING_INFORMATION).cast(),
            size_of::<JOBOBJECT_BASIC_ACCOUNTING_INFORMATION>() as u32,
            std::ptr::null_mut(),
        )
    } == 0
    {
        return Err(io::Error::last_os_error());
    }
    Ok(accounting)
}

// JOBOBJECT_BASIC_PROCESS_ID_LIST has a variable-length ULONG_PTR tail. Bound
// the handles held for a single cancellation; a partial list is never proof.
#[repr(C)]
struct Members {
    assigned: u32,
    listed: u32,
    ids: [usize; 1024],
}

struct StopProof {
    total: u32,
    descendants: Vec<OwnedHandle>,
}

impl StopProof {
    fn capture(job: &OwnedHandle, leader: u32) -> Option<Self> {
        let before = accounting(job).ok()?;
        let mut members: Members = unsafe { zeroed() };
        if unsafe {
            QueryInformationJobObject(
                job.as_raw_handle(),
                JobObjectBasicProcessIdList,
                (&mut members as *mut Members).cast(),
                size_of::<Members>() as u32,
                std::ptr::null_mut(),
            )
        } == 0
            || members.assigned != members.listed
            || members.listed != before.ActiveProcesses
        {
            return None;
        }
        let mut descendants = Vec::new();
        for &id in members.ids.get(..members.listed as usize)? {
            let pid = u32::try_from(id).ok()?;
            // Child retains the original leader handle.
            if pid == leader {
                continue;
            }
            let raw = unsafe {
                OpenProcess(
                    PROCESS_SYNCHRONIZE | PROCESS_QUERY_LIMITED_INFORMATION,
                    0,
                    pid,
                )
            };
            if raw.is_null() {
                return None;
            }
            let process = unsafe { OwnedHandle::from_raw_handle(raw) };
            let mut member = 0;
            // Never wait on an unrelated process if a PID was recycled. Termination
            // is always issued to the private job, not to a PID from this snapshot.
            if unsafe { IsProcessInJob(process.as_raw_handle(), job.as_raw_handle(), &mut member) }
                == 0
                || member == 0
            {
                return None;
            }
            descendants.push(process);
        }
        Some(Self {
            total: before.TotalProcesses,
            descendants,
        })
    }

    fn confirmed(&self, counts: &JOBOBJECT_BASIC_ACCOUNTING_INFORMATION) -> bool {
        // Accounting can reach zero before the last process object is signalled.
        // A new descendant after the snapshot has no corresponding wait handle.
        counts.TotalProcesses == self.total
            && counts.ActiveProcesses == 0
            && self
                .descendants
                .iter()
                .all(|h| unsafe { WaitForSingleObject(h.as_raw_handle(), 0) == WAIT_OBJECT_0 })
    }
}

#[cfg(test)]
#[test]
fn an_empty_job_is_not_a_stop_receipt_for_an_unsignalled_or_unobserved_member() {
    // Fix the observation order that is otherwise a race in the real process-tree
    // test: the OS reports zero active members while the last handle isn't ready.
    // Only wait on this test process; no termination or access to other processes.
    let process = unsafe { OpenProcess(PROCESS_SYNCHRONIZE, 0, std::process::id()) };
    assert!(!process.is_null());
    let mut proof = StopProof {
        total: 2,
        descendants: vec![unsafe { OwnedHandle::from_raw_handle(process) }],
    };
    let mut counts = JOBOBJECT_BASIC_ACCOUNTING_INFORMATION {
        TotalProcesses: 2,
        ..Default::default()
    };
    assert!(!proof.confirmed(&counts));
    proof.descendants.clear();
    assert!(proof.confirmed(&counts));
    counts.TotalProcesses += 1;
    assert!(!proof.confirmed(&counts));
}

fn stop_unassigned(child: &mut Child, confirmation: Duration) -> bool {
    // The child has never been resumed, so it cannot have descendants.
    let _ = child.kill();
    let start = Instant::now();
    loop {
        match child.try_wait() {
            Ok(Some(_)) => return true,
            Err(_) => return false,
            _ if start.elapsed() >= confirmation => return false,
            _ => thread::sleep(POLL.min(confirmation.saturating_sub(start.elapsed()))),
        }
    }
}

pub(super) fn run(
    command: &mut Command,
    timeout: Duration,
    confirmation: Duration,
    cancelled: &dyn Fn() -> bool,
    mut capture: Option<&mut Capture<'_>>,
    input: Option<&[u8]>,
) -> io::Result<Outcome> {
    let job = job()?;
    if cancelled() {
        return Ok(Outcome::Stopped);
    }
    let mut child = spawn(
        command.creation_flags(CREATE_SUSPENDED | CREATE_NO_WINDOW),
        capture.is_some(),
    )?;
    let job_handle = job.as_raw_handle();
    let child_handle = child.as_raw_handle();
    if unsafe { AssignProcessToJobObject(job_handle, child_handle) } == 0 {
        let assignment = io::Error::last_os_error();
        return if stop_unassigned(&mut child, confirmation) {
            Err(assignment)
        } else {
            Ok(Outcome::Unknown)
        };
    }
    let child_id = child.id();
    let start = Instant::now();
    let stop = || {
        let since = Instant::now();
        let proof = StopProof::capture(&job, child_id);
        // Always request termination, even if we cannot certify completion.
        let _ = unsafe { TerminateJobObject(job_handle, 1) };
        (since, proof)
    };
    let mut stopping = (cancelled() || unsafe { NtResumeProcess(child_handle) } < 0).then(stop);
    let _feeder = if stopping.is_none() {
        feed_stdin(child.stdin.take(), input)
    } else {
        drop(child.stdin.take());
        None
    };
    loop {
        if let (Ok(Some(status)), Ok(counts)) = (child.try_wait(), accounting(&job))
            && counts.ActiveProcesses == 0
        {
            match &stopping {
                None => return Ok(Outcome::Exited(status)),
                Some((_, None)) => return Ok(Outcome::Unknown),
                Some((_, Some(proof))) if proof.confirmed(&counts) => return Ok(Outcome::Stopped),
                _ => (),
            }
        }
        let remaining = if let Some((since, _)) = &stopping {
            if since.elapsed() >= confirmation {
                return Ok(Outcome::Unknown);
            }
            confirmation.saturating_sub(since.elapsed())
        } else if cancelled() || start.elapsed() >= timeout {
            stopping = Some(stop());
            continue;
        } else {
            timeout.saturating_sub(start.elapsed())
        };
        if let Some(capture) = &mut capture {
            capture.tick();
        }
        thread::sleep(POLL.min(remaining));
    }
}
