//! Android owns the alarm and display, never the calendar or eligibility.
//! A result carries one durable seen bit on its own receipt. Approval notices
//! expire with the session and have no persistent claim or approval power.
use super::super::notices;
use super::*;
use serde::Deserialize;

#[derive(Serialize, Deserialize, PartialEq, Eq, Clone, Copy)]
pub enum TaskLink {
    Run(i64),
    Clock(i64),
}

#[derive(Serialize, Deserialize, PartialEq, Eq)]
pub enum AlertType {
    Reminder,
    Change,
    Completed,
    Failure,
    Attention,
}

#[derive(Serialize, Deserialize, PartialEq, Eq)]
pub struct TaskAlert {
    pub link: TaskLink,
    pub kind: AlertType,
    attention: Option<Notice>,
    title: Option<String>,
    text: Option<String>,
}

#[derive(Serialize)]
pub struct TaskSignals {
    present: bool,
    pub next: Option<i64>,
    pub running: bool,
    pub alerts: Vec<TaskAlert>,
}

impl TaskOutcome {
    pub(crate) fn should_notify(self, notice: &str) -> bool {
        match self {
            Self::Completed | Self::Matched => notice == "all",
            Self::Failed | Self::Interrupted | Self::Unknown => notice != "none",
            _ => false,
        }
    }
}

fn alert(link: TaskLink, kind: AlertType) -> TaskAlert {
    TaskAlert {
        link,
        kind,
        attention: None,
        title: None,
        text: None,
    }
}

fn collect(db: &Connection, recipient: i64, foreground: bool) -> Result<Vec<TaskAlert>> {
    live(db)?;
    let mut out = Vec::new();
    if !foreground {
        let mut checks = Vec::new();
        for action in approvals::pending(db, recipient)? {
            if matches!(action.action, Action::Execute { .. }) {
                checks.push(Notice {
                    run: action.ticket.run,
                    kind: NoticeKind::Approval(action.ticket),
                    system: true,
                });
            }
        }
        let mut tools=db.prepare_cached("SELECT a.run,a.operation FROM res_actions a
            JOIN ch_occurrences o ON o.run=a.run JOIN runs r ON r.id=o.run WHERE a.state='waiting' AND r.phase=?")?;
        for item in tools.query_map([Phase::Requesting], |r| {
            Ok(Notice {
                run: r.get(0)?,
                kind: NoticeKind::Tool {
                    operation: r.get(1)?,
                },
                system: true,
            })
        })? {
            checks.push(item?);
        }
        for attention in checks {
            if !db
                .prepare_cached("SELECT 1 FROM ch_seen WHERE recipient=? AND event=?")?
                .exists(params![recipient, attention.event()])?
            {
                out.push(TaskAlert {
                    attention: Some(attention.clone()),
                    ..alert(TaskLink::Run(attention.run), AlertType::Attention)
                });
            }
        }
    }

    let mut tasks =
        db.prepare_cached("SELECT run,notice FROM ch_occurrences WHERE seen=0 ORDER BY run")?;
    let mut rows = tasks.query([])?;
    let mut silent = Vec::new();
    while let Some(row) = rows.next()? {
        if out.len() >= 32 {
            break;
        }
        let run = row.get(0)?;
        let outcome = outcome(db, run)?;
        if matches!(
            outcome,
            TaskOutcome::Active | TaskOutcome::Approval | TaskOutcome::Suspended
        ) {
            continue;
        }
        if outcome.should_notify(&row.get::<_, String>(1)?) {
            let kind = match outcome {
                TaskOutcome::Completed => AlertType::Completed,
                TaskOutcome::Matched => AlertType::Change,
                _ => AlertType::Failure,
            };
            out.push(alert(TaskLink::Run(run), kind));
        } else {
            silent.push(run);
        }
    }

    drop(rows);
    for run in silent.drain(..) {
        db.execute("UPDATE ch_occurrences SET seen=1 WHERE run=?", [run])?;
    }
    let mut clocks = db.prepare_cached(
        "SELECT id,outcome,notice,title,instruction FROM ch_clock_runs
        WHERE seen=0 AND outcome<>'Active' ORDER BY id",
    )?;
    let mut rows = clocks.query([])?;
    while let Some(row) = rows.next()? {
        if out.len() >= 32 {
            break;
        }
        let clock = row.get(0)?;
        let link = TaskLink::Clock(clock);
        match (
            row.get::<_, String>(1)?.as_str(),
            row.get::<_, String>(2)?.as_str(),
        ) {
            ("Completed", "all") => out.push(TaskAlert {
                title: Some(row.get(3)?),
                text: Some(row.get(4)?),
                ..alert(link, AlertType::Reminder)
            }),
            ("Matched", "all") => out.push(alert(link, AlertType::Change)),
            ("Failed" | "Interrupted", "errors" | "all") => {
                out.push(alert(link, AlertType::Failure))
            }
            _ => silent.push(clock),
        }
    }
    drop(rows);
    for clock in silent {
        db.execute("UPDATE ch_clock_runs SET seen=1 WHERE id=?", [clock])?;
    }
    Ok(out)
}

impl Home {
    pub fn task_signals(&self, owner: &Credential, foreground: bool) -> Result<TaskSignals> {
        let mut state = self.state()?;
        let recipient = notices::owner(&state.db, owner)?;
        let present = foreground || super::super::phone::controls(state.device(self)?)?.alerts;
        let db = &mut state.db;
        let alerts = collect(db, recipient, foreground)?;
        let next=db.query_row("SELECT min(due) FROM ch_plans p WHERE paused=0 AND due IS NOT NULL AND local_kind IS NOT NULL AND NOT EXISTS(SELECT 1 FROM ch_clock_runs c WHERE c.plan=p.id AND (c.outcome IS NULL OR c.outcome='Active'))",[],|r|r.get(0))?;
        let running=db.prepare_cached("SELECT 1 FROM ch_clock_runs WHERE outcome IS NULL OR outcome='Active'
            UNION ALL SELECT 1 FROM runs r JOIN ch_occurrences o ON o.run=r.id WHERE r.phase IN (?,?,?,?) LIMIT 1")?
            .exists(params![Phase::Accepted,Phase::Requesting,Phase::Stopping,Phase::Writing])?;
        Ok(TaskSignals {
            present,
            next,
            running,
            alerts,
        })
    }

    pub fn shown_task_alerts(
        &self,
        owner: &Credential,
        foreground: bool,
        shown: &[TaskAlert],
    ) -> Result<()> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        let recipient = notices::owner(&tx, owner)?;
        let current = collect(&tx, recipient, foreground)?;
        for shown in shown {
            if !current.contains(shown) {
                continue;
            }
            if let Some(item) = &shown.attention {
                notices::mark_seen(&tx, recipient, std::slice::from_ref(item))?;
            } else {
                match shown.link {
                    TaskLink::Clock(id) => {
                        tx.execute("UPDATE ch_clock_runs SET seen=1 WHERE id=?", [id])?
                    }
                    TaskLink::Run(id) => {
                        tx.execute("UPDATE ch_occurrences SET seen=1 WHERE run=?", [id])?
                    }
                };
            }
        }
        tx.commit()?;
        Ok(())
    }
}
