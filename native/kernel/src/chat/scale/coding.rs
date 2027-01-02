//! Ten visible events per cycle: two questions with tool calls, receipts
//! and replies, plus a pair of public posts. Use real indexes and reopen
//! the writer; never assemble the archive, or even one day of it, in RAM.
use super::*;
use crate::{
    Phase, Target,
    channels::{Group, JournalScope, WorkSubmission},
    chat::{CompactionChoice, Message, ToolCall},
};
use rusqlite::Connection;
use serde_json::json;

const PAGE: usize = 16;
const MARKER: &str = "定位源行_47";

struct Payload {
    ordinary: String,
    large: String,
    reply: String,
    reasoning: String,
    source: Vec<u8>,
    hash: String,
}

fn payload() -> Payload {
    let code = "fn accept(input: &str) -> bool { !input.trim().is_empty() }\n";
    let batch = |lines| {
        let call = ToolCall {
            id: "read".into(),
            name: "file_read".into(),
            arguments: json!({"path":"lib.rs"}),
        };
        json!([
            Message::Assistant {
                text: "核对实现".into(),
                reasoning: None,
                calls: vec![call],
            },
            Message::Tool {
                id: "read".into(),
                value: json!(format!("tool_result_only\n{}", code.repeat(lines)))
            }
        ])
        .to_string()
    };
    let source = code.repeat(1000).into_bytes();
    Payload {
        ordinary: batch(205),
        large: batch(1250),
        reply: code.repeat(30),
        reasoning: "internal_trace: check the input and compare prior output\n".repeat(660),
        hash: crate::digest(&source),
        source,
    }
}

fn seed_turn(
    db: &Connection,
    who: &str,
    n: i64,
    work: bool,
    text: &str,
    data: &Payload,
) -> Result<i64> {
    db.prepare_cached(
        "INSERT INTO runs(assistant,origin,request,policy,phase,scope)
         SELECT ?1,id,?2,1,?3,?4 FROM grants WHERE scope='owner'",
    )?
    .execute(params![
        who,
        format!("seed-{work}-{n}"),
        Phase::Answered,
        work
    ])?;
    let run = db.last_insert_rowid();
    db.prepare_cached("INSERT INTO messages(assistant,run,content) VALUES(?,?,?)")?
        .execute(params![who, run, text])?;
    let seq = db.last_insert_rowid();
    db.prepare_cached(
        "INSERT INTO chat_turns(run,root,selection,service,model) VALUES(?1,?1,1,'local','sim')",
    )?
    .execute([run])?;
    if work {
        db.prepare_cached("INSERT INTO ch_runs(run,selection,mode_revision) VALUES(?,1,0)")?
            .execute([run])?;
        db.prepare_cached(
            "INSERT INTO ch_work(run,thread,title) VALUES(?1,2,CASE WHEN ?1=2 THEN 'review' END)",
        )?
        .execute([run])?;
    }
    if n % 8 == 0 && !work {
        db.prepare_cached(
            "INSERT INTO chat_attachments(id,question,ordinal,name,mime,kind,sha256,bytes)
             VALUES(?,?,0,'lib.rs','text/plain','TEXT_DOCUMENT',?,?)",
        )?
        .execute(params![
            format!("00000000-0000-4000-8000-{seq:012}"),
            seq,
            data.hash,
            data.source
        ])?;
    }
    let batch = if n % 8 == 0 {
        &data.large
    } else {
        &data.ordinary
    };
    db.prepare_cached(
        "INSERT INTO chat_operations(id,run,kind,call_id,outcome,receipt)
         VALUES('op-'||?1,?1,'tool','read','confirmed','done')",
    )?
    .execute([run])?;
    db.prepare_cached("INSERT INTO chat_batches(run,batch,messages) VALUES(?,0,?)")?
        .execute(params![run, batch])?;
    if work {
        db.prepare_cached("UPDATE ch_runs SET answer=? WHERE run=?")?
            .execute(params![data.reply, run])?;
    } else {
        db.prepare_cached("INSERT INTO chat_answers(run,text,reasoning) VALUES(?,?,?)")?
            .execute(params![run, data.reply, data.reasoning])?;
    }
    Ok(seq)
}

fn seed(home: &Home, target: &Target, group: &Group, cycles: i64) -> Result<[i64; 3]> {
    let mut state = home.state()?;
    let data = payload();
    let mut middle = [0; 3];
    let who = &target.assistant;
    for start in (0..cycles).step_by(100) {
        let tx = state.db.transaction()?;
        for n in start..(start + 100).min(cycles) {
            let question = if n == cycles / 2 {
                MARKER
            } else {
                "核对代码片段"
            };
            let private = seed_turn(&tx, who, n, false, question, &data)?;
            let work = seed_turn(&tx, who, n, true, question, &data)?;
            tx.prepare_cached(
                "INSERT INTO ch_posts(room,revision,body,mentions,closed,author,author_name)
                 VALUES(?1,1,?2,'[]',1,NULL,NULL),(?1,1,?3,'[]',1,?4,'sample')",
            )?
            .execute(params![group.id, question, data.reply, who])?;
            let last = tx.last_insert_rowid();
            if n == cycles / 2 {
                middle = [private, work, last - 1];
            }
            if n == cycles - 13 {
                tx.execute(
                    "INSERT INTO chat_checkpoints(assistant,through_seq,thread,summary)
                     VALUES(?1,?2,NULL,'私聊记录'),(?1,?3,2,'分身记录')",
                    params![who, private, work],
                )?;
                tx.execute(
                    "INSERT INTO ch_group_checkpoints(room,assistant,through_post,summary)
                     VALUES(?,?,?,'群记录')",
                    params![group.id, who, last],
                )?;
            }
        }
        tx.commit()?;
    }
    Ok(middle)
}

struct Measurements {
    bytes: u64,
    samples: Vec<serde_json::Value>,
}

impl Measurements {
    fn begin(root: &std::path::Path, events: i64) -> Result<Self> {
        let bytes = fs::metadata(root.join(crate::home::DB))?.len();
        println!("events={events} bytes={bytes}");
        Ok(Self {
            bytes,
            samples: Vec::new(),
        })
    }

    fn timed<T>(&mut self, label: &str, action: impl FnOnce() -> Result<T>) -> Result<T> {
        let start = Instant::now();
        let value = action()?;
        let elapsed = start.elapsed();
        let mut sample = json!({"operation":label, "elapsed_ns":elapsed.as_nanos()});
        // Sample outside the timer. Run each size in its own process: the
        // high-water mark includes seeding, RSS is sampled with the result live.
        if std::env::var_os("DALAPP_CODING_DAYS").is_some() {
            #[cfg(any(target_os = "linux", target_os = "android"))]
            for line in fs::read_to_string("/proc/self/status")?
                .lines()
                .filter(|s| s.starts_with("VmHWM:") || s.starts_with("VmRSS:"))
            {
                let (field, value) = line.split_once(':').ok_or(crate::Error::Content)?;
                let kb = value
                    .trim()
                    .strip_suffix(" kB")
                    .ok_or(crate::Error::Content)?
                    .parse::<u64>()
                    .map_err(|_| crate::Error::Content)?;
                sample[if field == "VmHWM" {
                    "process_peak_bytes"
                } else {
                    "working_set_bytes"
                }] = json!(kb * 1024);
                println!("{label}: {line}");
            }
            #[cfg(windows)]
            {
                let stats=std::process::Command::new("powershell.exe")
                .args(["-NoProfile","-NonInteractive","-WindowStyle","Hidden","-Command"])
                .arg(format!("Get-Process -Id {} | Select-Object WorkingSet64,PeakWorkingSet64 | ConvertTo-Json -Compress", std::process::id()))
                .output()?;
                if !stats.status.success() {
                    return Err(crate::Error::Io(std::io::Error::other(
                        String::from_utf8_lossy(&stats.stderr).into_owned(),
                    )));
                }
                let memory: serde_json::Value =
                    serde_json::from_slice(&stats.stdout).map_err(|_| crate::Error::Content)?;
                sample["working_set_bytes"] = memory["WorkingSet64"].clone();
                sample["process_peak_bytes"] = memory["PeakWorkingSet64"].clone();
                println!("{label}: {}", String::from_utf8_lossy(&stats.stdout).trim());
            }
        }
        self.samples.push(sample);
        println!("{label}={elapsed:?}");
        Ok(value)
    }

    fn finish(self, root: &std::path::Path, scenario: &str, events: i64) -> Result<()> {
        clean(root)?;
        if let Some(path) = std::env::var_os("DALAPP_CODING_RECEIPT") {
            let receipt = json!({"scenario": scenario, "events": events, "archive_bytes":self.bytes,
              "platform":std::env::consts::OS,"arch":std::env::consts::ARCH,"samples": self.samples});
            fs::write(path, receipt.to_string())?;
        }
        Ok(())
    }
}

// Four visible events in each private turn. Keep the same active suffix at
// both sizes, with many old checkpoints instead of one artificial cutoff.
#[test]
#[ignore = "Large private archive; choose DALAPP_CODING_DAYS after checking available space"]
fn private_coding_window() -> Result<()> {
    let days = match std::env::var("DALAPP_CODING_DAYS").as_deref() {
        Ok("1") => 1,
        Ok("3650") => 3650,
        _ => return Err(crate::Error::Invalid),
    };
    let turns = days * 750;
    let (root, key, home, t) = fixture()?;
    let data = payload();
    let mut pending = None;
    for start in (0..turns).step_by(100) {
        let mut state = home.state()?;
        let tx = state.db.transaction()?;
        for n in start..(start + 100).min(turns) {
            let question = if n == turns / 2 {
                MARKER
            } else {
                "核对代码片段"
            };
            let seq = seed_turn(&tx, &t.assistant, n, false, question, &data)?;
            let tail = turns - n - 1;
            if tail % 24 == 12 {
                tx.execute("INSERT INTO chat_checkpoints(assistant,through_seq,summary) VALUES(?,?,'记录')",params![t.assistant,seq])?;
                if tail == 12 {
                    // The last fold committed just before shutdown. Its
                    // originals still need organizing; newer turns do not.
                    pending = Some(seq);
                } else {
                    tx.execute("UPDATE chat_memory_progress SET through_seq=pending,pending=NULL WHERE assistant=? AND lane=0",[&t.assistant])?;
                }
            }
        }
        tx.commit()?;
    }
    drop(home);
    let events = turns * 4;
    let mut metrics = Measurements::begin(&root, events)?;
    let h = metrics.timed("reopen", || Home::open(&root, &key))?;
    let page = metrics.timed("open", || h.timeline(&key, &t, "", None, PAGE))?;
    let older = metrics.timed("page", || {
        h.timeline(&key, &t, "", page.next.as_ref(), PAGE)
    })?;
    assert!(older.turns[0].seq < page.turns.last().unwrap().seq);
    for (needle, count) in [
        (MARKER, 1),
        ("tool_result_only", PAGE),
        ("internal_trace", 0),
    ] {
        assert_eq!(
            metrics
                .timed(needle, || h.find_messages(
                    &key,
                    &JournalScope::Private { target: t.clone() },
                    needle,
                    None,
                    PAGE
                ))?
                .hits
                .len(),
            count
        );
    }
    let idle = metrics
        .timed("idle seek", || {
            h.next_idle(&key, &[("local", 1)], |_| false)
        })?
        .ok_or(crate::Error::Missing)?;
    assert_eq!(idle.target, t);
    let jobs = metrics.timed("memory seek", || h.memory_jobs(&key))?;
    assert_eq!(jobs.len(), 1);
    assert_eq!(jobs[0].assistant, t.assistant);
    assert_eq!(jobs[0].thread, None);
    assert_eq!(Some(jobs[0].through), pending);
    assert_eq!(page.checkpoint.map(|mark| mark.through), pending);
    let receipt = metrics.timed("send", || {
        h.submit_chat_checked(
            &key,
            &Submission {
                target: t,
                request: "next".into(),
                text: "report".into(),
                base: None,
            },
            &[("local", 1)],
            page.selection,
            page.policy,
            page.revision,
        )
    })?;
    assert!(matches!(receipt, Receipt::Admitted { .. }));
    drop(h);
    metrics.finish(&root, "private", events)
}

#[test]
fn coding_history_window() -> Result<()> {
    // Ordinary checks only cover multiple pages. The long run requires
    // explicit opt-in: the decade contains about 100 GB before indexes.
    let cycles = match std::env::var("DALAPP_CODING_DAYS").as_deref() {
        Err(std::env::VarError::NotPresent) => 40,
        Ok("1") => 300,
        Ok("3650") => 300 * 3650,
        _ => return Err(crate::Error::Invalid),
    };
    let (root, key, home, t) = fixture()?;
    let group = home.create_group(&key, "project", std::slice::from_ref(&t), false)?;
    let [private, work, post] = seed(&home, &t, &group, cycles)?;
    drop(home);
    let events = cycles * 10;
    let mut metrics = Measurements::begin(&root, events)?;
    let h = metrics.timed("reopen", || Home::open(&root, &key))?;
    metrics.timed("messages", || h.inbox(&key))?;
    let first = metrics.timed("private", || h.timeline(&key, &t, "", None, PAGE))?;
    let jobs = metrics.timed("jobs", || h.work_list(&key, &t, None, PAGE))?;
    let thread = jobs.items[0].id;
    let job = metrics.timed("work", || h.work_page(&key, &t, thread, None, PAGE))?;
    let public = metrics.timed("group", || h.group_page(&key, &group, None, "", PAGE))?;
    metrics.timed("group activity", || h.group_activity(&key, group.id))?;
    let older = metrics.timed("private page", || {
        h.timeline(&key, &t, "", first.next.as_ref(), PAGE)
    })?;
    let earlier = metrics.timed("work page", || {
        h.work_page(&key, &t, thread, job.next, PAGE)
    })?;
    let previous = metrics.timed("group page", || {
        h.group_page(&key, &group, Some(public[0].id), "", PAGE)
    })?;
    assert!(older.turns[0].seq < first.turns.last().unwrap().seq);
    assert!(earlier.turns[0].seq < job.turns.last().unwrap().seq);
    assert!(previous.last().unwrap().id < public[0].id);

    let direct = JournalScope::Private { target: t.clone() };
    let worker = JournalScope::Work {
        target: t.clone(),
        thread,
    };
    let room = JournalScope::Group { room: group.id };
    for (scope, expected) in [(&direct, private), (&worker, work), (&room, post)] {
        let result = metrics.timed("scoped lookup", || {
            h.find_messages(&key, scope, MARKER, None, PAGE)
        })?;
        assert_eq!(result.hits.len(), 1);
        assert_eq!(result.hits[0].seq, expected);
    }
    let at = metrics.timed("jump private", || {
        h.locate_turn(&key, &t, private, first.revision, PAGE)
    })?;
    assert!(at.turns.iter().any(|x| x.seq == private));
    let at = metrics.timed("jump work", || h.locate_work(&key, &t, thread, work, PAGE))?;
    assert!(at.turns.iter().any(|x| x.seq == work));
    assert!(h.locate_work(&key, &t, thread, private, PAGE).is_err());
    let at = metrics.timed("jump group", || h.locate_post(&key, group.id, post, PAGE))?;
    assert!(at.iter().any(|x| x.id == post));
    let all = JournalScope::All;
    let page = metrics.timed("all first", || h.find_messages(&key, &all, MARKER, None, 2))?;
    assert!(page.next.is_some());
    let next = metrics.timed("all next", || {
        h.find_messages(&key, &all, MARKER, page.next, 2)
    })?;
    let addresses = page
        .hits
        .iter()
        .chain(&next.hits)
        .map(|hit| (hit.room, hit.seq))
        .collect::<std::collections::BTreeSet<_>>();
    assert_eq!(
        addresses,
        std::collections::BTreeSet::from([(None, private), (None, work), (Some(group.id), post)])
    );
    assert_eq!(page.hits.len() + next.hits.len(), 3);
    assert!(next.next.is_none());
    let common = metrics.timed("tool results", || {
        h.find_messages(&key, &all, "tool_result_only", None, PAGE)
    })?;
    assert_eq!(common.hits.len(), PAGE);
    let hidden = metrics.timed("no hit", || {
        h.find_messages(&key, &all, "internal_trace", None, PAGE)
    })?;
    assert!(hidden.hits.is_empty());

    let installed = &[("local", 1)];
    let posted = metrics.timed("post group", || {
        h.post_to_group(&key, &group, "post", "progress", &[])
    })?;
    assert!(posted > public.last().unwrap().id);
    let resumed = metrics.timed("continue work", || {
        h.continue_work(
            &key,
            &t,
            &WorkSubmission {
                id: thread,
                expected: job.work.run,
                selection: job.selection,
                policy: job.policy,
                request: "continue".into(),
                text: "report".into(),
                compaction: CompactionChoice {
                    percent: 80,
                    record: None,
                },
            },
            installed,
        )
    })?;
    assert!(resumed > job.work.run);
    let receipt = metrics.timed("send private", || {
        h.submit_chat_checked(
            &key,
            &Submission {
                target: t,
                request: "next".into(),
                text: "report".into(),
                base: None,
            },
            installed,
            first.selection,
            first.policy,
            first.revision,
        )
    })?;
    assert!(matches!(receipt, Receipt::Admitted { .. }));
    drop(h);
    metrics.finish(&root, "mixed", events)
}
