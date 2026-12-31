//! One-way conversion of v37 plans. Never transfer an outstanding wakeup,
//! manual click, automatic approval, or authority over a remote workspace.
use super::{Connection, Error, Report, Result, parse, records::local_id};
use crate::channels::{Repeat, Timing, days_from_civil, weekday};
use rusqlite::params;
use serde::Deserialize;

#[derive(Deserialize)]
struct Calendar {
    start: String,
    zone: String,
    repeat: Option<String>,
    minutes: Option<i32>,
}

impl Calendar {
    fn convert(self) -> Result<Timing> {
        let start = self
            .start
            .split('.')
            .next()
            .ok_or(Error::Content)?
            .to_owned();
        let repeat = match self.repeat.as_deref().unwrap_or("ONCE") {
            "ONCE" => Repeat::Once,
            "DAILY" => Repeat::Daily,
            "MONTHLY" => Repeat::Monthly,
            "WEEKLY" => {
                let date = start.split_once('T').ok_or(Error::Content)?.0;
                let mut fields = date.split('-');
                let mut n = || {
                    fields
                        .next()
                        .and_then(|s| s.parse::<u32>().ok())
                        .ok_or(Error::Content)
                };
                let day = weekday(days_from_civil(i64::from(n()?), n()?, n()?));
                Repeat::Weekly { days: vec![day] }
            }
            "INTERVAL" => Repeat::Interval {
                ms: i64::from(self.minutes.unwrap_or(60)) * 60_000,
            },
            _ => return Err(Error::Content),
        };
        let timing = Timing {
            start,
            zone: self.zone,
            repeat,
        };
        timing.check()?;
        Ok(timing)
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Spec {
    title: String,
    instruction: String,
    timing: Calendar,
    assistant_id: Option<String>,
    kind: Option<String>,
    notice: Option<String>,
}

pub(super) fn plans(
    old: &Connection,
    db: &Connection,
    host: bool,
    report: &mut Report,
) -> Result<()> {
    let sql = if host {
        "SELECT t.owner,t.spec FROM tasks t JOIN assistants a ON a.id=t.owner WHERE t.spec IS NOT NULL AND a.profile IS NOT NULL ORDER BY t.id"
    } else {
        "SELECT NULL,specJson FROM scheduled_tasks ORDER BY id"
    };
    let mut stmt = old.prepare(sql)?;
    let mut rows = stmt.query([])?;
    while let Some(row) = rows.next()? {
        let plan: Spec = parse(&row.get::<_, String>(1)?)?;
        let kind = plan.kind.as_deref().unwrap_or("ASSISTANT");
        let notice = plan.notice.as_deref().unwrap_or("ALL").to_ascii_lowercase();
        let timing = serde_json::to_string(&plan.timing.convert()?).map_err(|_| Error::Content)?;
        let local = match kind {
            "REMINDER" => Some("Reminder"),
            "RELEASE" => Some("Release"),
            "CHECK" | "ASSISTANT" => None,
            _ => return Err(Error::Content),
        };
        if let Some(clock) = local {
            db.execute("INSERT INTO ch_plans(title,revision,local_kind,instruction,is_check,timing,paused,automatic,notice)
            VALUES(?,1,?,?,0,?,1,0,?)",params![plan.title,clock,plan.instruction,timing,notice])?;
        } else {
            let who = row.get::<_, Option<String>>(0)?.or(plan.assistant_id);
            let Some(id) = who
                .as_deref()
                .filter(|s| crate::chat::attachments::valid_id(s))
                .map(local_id)
            else {
                report.tasks_without_owner += 1;
                continue;
            };
            let saved = db.execute("INSERT INTO ch_plans(title,revision,assistant,instruction,is_check,timing,paused,automatic,notice,policy,selection,mode_revision,service,model)
                SELECT ?,1,id,?,?,?,1,0,?,0,0,0,'','' FROM assistants WHERE id=?",
                params![plan.title,plan.instruction,kind=="CHECK",timing,notice,id])?;
            if saved == 0 {
                report.tasks_without_owner += 1;
                continue;
            }
        }
        report.tasks += 1;
    }
    Ok(())
}
