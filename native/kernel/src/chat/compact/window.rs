//! A replaceable prefix ends only at an exchange or a confirmed tool batch.
//! A paid attempt never owns the original transcript.
use super::super::{Addition, Message, Preset, Request, context, history, runner::Active};
use super::{Writer, records};
use crate::{Error, Home, Phase, Result, work};
use rusqlite::{Connection, OptionalExtension, params};
use serde_json::Value;
use std::collections::HashMap;

#[derive(Default)]
pub(crate) struct CompactionGuard {
    floor: HashMap<String, (String, usize)>,
    pub(in crate::chat) blocked: HashMap<String, i64>,
}

impl CompactionGuard {
    fn over_idle_threshold(model: &Preset, units: usize) -> bool {
        units > model.window * 30 / 100
    }

    pub(crate) fn due(&self, who: &str, model: &Preset, units: usize) -> bool {
        Self::over_idle_threshold(model, units)
            && self
                .floor
                .get(who)
                .is_none_or(|(_, n)| units >= *n + n.div_ceil(10))
    }

    pub(crate) fn reset(&mut self, who: &str) {
        self.floor.remove(who);
        self.blocked.remove(who);
    }

    pub(in crate::chat) fn service_changed(&mut self, id: &str) {
        self.floor.retain(|_, (service, _)| service != id);
    }

    fn exhausted(&mut self, who: &str, service: &str, model: &Preset, bytes: usize) {
        let units = model.units(bytes);
        if Self::over_idle_threshold(model, units) {
            self.floor
                .insert(who.to_owned(), (service.to_owned(), units));
        } else {
            self.floor.remove(who);
        }
    }
}

fn saved(db: &Connection, run: i64) -> Result<Option<(usize, String)>> {
    Ok(db.query_row(
        "SELECT batch+1,summary FROM chat_batches WHERE run=? AND summary IS NOT NULL ORDER BY batch DESC LIMIT 1",
        [run], |r| Ok((r.get::<_,u32>(0)? as usize,r.get(1)?)),
    ).optional()?)
}

pub(in crate::chat) fn append_history(
    db: &Connection,
    run: i64,
    seq: i64,
    additions: Vec<Addition>,
    selected: &super::Selection,
    out: &mut Vec<Message>,
) -> Result<usize> {
    let (covered, note) = saved(db, run)?.unwrap_or_default();
    let model = &selected.model;
    let thinking = model
        .settings()
        .needs_tool_thinking(&model.name, model.tools);
    let same = thinking
        && db
            .prepare_cached(
                "SELECT 1 FROM chat_turns WHERE run=? AND selection=? AND service=? AND model=?",
            )?
            .exists(params![
                run,
                selected.revision,
                selected.service,
                model.name
            ])?;
    let mut count = 0;
    for part in history::parts(db, run, additions)? {
        match part {
            history::Part::Input(input) => input.present(db, seq, None, out)?,
            history::Part::Tools(mut batch) => {
                if count == 0 && covered > 0 {
                    out.push(context::framed(&crate::channels::work_summary(
                        db, run, &note,
                    )?));
                }
                count += 1;
                if count > covered {
                    if let Some(Message::Assistant {
                        text, reasoning, ..
                    }) = batch.messages.first_mut()
                    {
                        if !same {
                            *reasoning = None;
                        }
                        if thinking
                            && text.trim().is_empty()
                            && reasoning.as_deref().is_none_or(|s| s.trim().is_empty())
                        {
                            // Imported calls without a statement of intent cannot be
                            // replayed as a thinking turn. Keep the entire pair as
                            // numbered history, without inventing a thought.
                            let record = records::lines(seq, &batch.messages, count - 1)?
                                .into_iter()
                                .next()
                                .ok_or(Error::Storage)?;
                            out.push(Message::Summary(record.text));
                            continue;
                        }
                    }
                    out.extend(batch.messages);
                }
            }
        }
    }
    Ok(covered)
}

#[derive(Clone)]
pub(in crate::chat) struct Span {
    pub seq: i64,
    pub end: usize,
    pub terminal: Option<i64>,
    pub prelude: std::ops::Range<usize>,
    pub covered: usize,
}

#[derive(Clone, Default)]
pub(in crate::chat) struct Window {
    start: usize,
    spans: Vec<Span>,
    prior: Option<String>,
    carry: Option<(i64, usize)>,
    pub current: usize,
    pub seq: i64,
    pub extension_bytes: usize,
    summarized: usize,
    batch_prior: Option<String>,
}

#[derive(Default)]
struct Staged {
    checkpoints: Vec<(i64, String)>,
    batch: Option<(usize, String)>,
}

impl Staged {
    fn commit(
        self,
        home: &Home,
        active: &Active,
        writer: &Writer<'_>,
        manual: bool,
        exhausted: bool,
        bytes: usize,
    ) -> Result<Phase> {
        let changed = !self.checkpoints.is_empty() || self.batch.is_some();
        let phase = if changed {
            Phase::Compacted
        } else {
            Phase::Unchanged
        };
        let who = &active.target.assistant;
        let mut state = home.state()?;
        let tx = state.db.transaction()?;
        active.check(&tx)?;
        if writer.policy.target(&tx, &active.chosen)? != writer.preset {
            return Err(Error::Stale);
        }
        if !self.checkpoints.is_empty() {
            for (through, text) in self.checkpoints {
                active.save_prefix(&tx, through, &text)?;
            }
            // An idle job cannot invalidate an owner's queued send.
            if !active.scoped && !writer.optional {
                super::super::invalidate(&tx, who)?;
            }
        }
        if let Some((through, text)) = self.batch {
            if tx.execute(
                "UPDATE chat_batches SET summary=? WHERE run=? AND batch=? AND summary IS NULL",
                params![text, active.run, (through - 1) as i64],
            )? != 1
            {
                return Err(Error::Stale);
            }
        }
        if manual {
            work::transition(&tx, active.run, Phase::Requesting, phase)?;
        }
        tx.commit()?;
        if exhausted && !active.scoped {
            state
                .compression
                .exhausted(who, &active.chosen.service, &active.chosen.model, bytes);
        } else if changed && !active.scoped {
            state.compression.reset(who);
        }
        Ok(phase)
    }
}

/// Start from the tail, crossing the retention target by at most one whole
/// record. Further passes consume only the earliest still-unfolded records.
fn archive_count(
    costs: &[usize],
    keep: usize,
    excess: usize,
    overflow: usize,
    first: bool,
) -> usize {
    if first {
        let mut kept = 0;
        for (i, cost) in costs.iter().enumerate().rev() {
            if kept >= keep {
                // Keeping a single large result can exceed the entire input
                // limit. Don't buy a summary of just the tiny receipt before
                // it when even removing that prefix would not free enough.
                if costs[..=i].iter().sum::<usize>() > overflow {
                    return i + 1;
                }
                break;
            }
            kept += cost;
        }
    }
    let mut freed = 0;
    for (i, cost) in costs.iter().enumerate() {
        if freed >= excess {
            return i;
        }
        freed += cost;
    }
    costs.len()
}

impl Window {
    pub(in crate::chat) fn history(
        start: usize,
        spans: Vec<Span>,
        current: usize,
        seq: i64,
        prior: Option<String>,
        carry: Option<(i64, usize)>,
    ) -> Self {
        Self {
            start,
            spans,
            current,
            seq,
            prior,
            carry,
            ..Self::default()
        }
    }
    pub(in crate::chat) fn group(through: i64, end: usize) -> Self {
        let spans = if through > 0 && end > 0 {
            vec![Span {
                seq: through,
                end,
                terminal: None,
                prelude: 0..0,
                covered: 0,
            }]
        } else {
            vec![]
        };
        Self::history(0, spans, 0, 0, None, None)
    }

    pub(in crate::chat) fn restore(
        &mut self,
        db: &Connection,
        run: i64,
        request: &mut Request,
        replay: &mut Vec<Option<Value>>,
    ) -> Result<()> {
        if let Some((through, note)) = saved(db, run)? {
            let end = self.batch_end(request, through)?;
            let shown = crate::channels::work_summary(db, run, &note)?;
            self.replace(request, replay, through, end, context::framed(&shown));
            self.batch_prior = Some(note);
        }
        Ok(())
    }

    fn batch_end(&self, request: &Request, through: usize) -> Result<usize> {
        let mut count = self.summarized;
        for (index, msg) in request.messages.iter().enumerate().skip(self.current) {
            if let Message::Assistant { calls, .. } = msg
                && !calls.is_empty()
            {
                count += 1;
                if count == through {
                    return Ok(index + calls.len() + 1);
                }
            }
        }
        Err(Error::Storage)
    }

    fn foldable(m: &Message) -> bool {
        matches!(m, Message::Summary(_) | Message::Tool { .. })
            || matches!(m,Message::Assistant{calls,..} if !calls.is_empty())
    }

    fn replace(
        &mut self,
        request: &mut Request,
        replay: &mut Vec<Option<Value>>,
        through: usize,
        end: usize,
        shown: Message,
    ) {
        let mut next = Some(shown);
        let mut kept = Vec::new();
        for msg in request.messages.drain(self.current..end) {
            if Self::foldable(&msg) {
                if let Some(marker) = next.take() {
                    kept.push(marker);
                }
            } else {
                kept.push(msg);
            }
        }
        replay.splice(self.current..end, std::iter::repeat_n(None, kept.len()));
        request.messages.splice(self.current..self.current, kept);
        self.summarized = through;
    }

    fn costs(&self, request: &Request, through: usize) -> Result<Vec<usize>> {
        let mut sizes = Vec::new();
        let mut from = self.start + usize::from(self.prior.is_some());
        for span in &self.spans {
            sizes.push(context::cost(&request.messages[from..span.end])?);
            from = span.end;
        }
        let mut batch = self.summarized;
        for (i, msg) in request.messages.iter().enumerate().skip(self.current) {
            if batch == through {
                break;
            }
            if let Message::Assistant { calls, .. } = msg
                && !calls.is_empty()
            {
                sizes.push(context::cost(&request.messages[i..i + 1 + calls.len()])?);
                batch += 1;
            }
        }
        Ok(sizes)
    }

    fn prefix(
        &mut self,
        home: &Home,
        active: &Active,
        writer: &Writer<'_>,
        request: &mut Request,
        replay: &mut Vec<Option<Value>>,
        count: usize,
        staged: &mut Staged,
    ) -> Result<bool> {
        let mut from = self.start + usize::from(self.prior.is_some());
        let mut data = vec![];
        // Keep this line in the first new span: it has the old question's
        // number, but cannot create another checkpoint at the same position.
        if let Some((seq, end)) = self.carry {
            data.extend(records::lines(seq, &request.messages[from..end], 0)?);
            from = end;
        }
        for span in &self.spans[..count] {
            let row = &request.messages[from..span.end];
            // Delivery's synthetic protocol examples are neither owner
            // records nor real paid tool batches with journal ordinals.
            data.extend(records::lines(
                span.seq,
                row[..span.prelude.start]
                    .iter()
                    .chain(&row[span.prelude.end..]),
                span.covered,
            )?);
            from = span.end;
        }
        let through = self.spans[count - 1].seq;
        let range = self.start..from;
        let old = context::cost(&request.messages[range.clone()])?;
        let Some((text, marker)) = writer.fold(
            home,
            active,
            self.prior.as_deref(),
            &data,
            old,
            self.spans[count - 1].terminal,
            |s| active.marker(&home.state()?.db, through, s),
        )?
        else {
            return Ok(false);
        };
        let removed = range.len() - marker.len();
        replay.splice(range.clone(), std::iter::repeat_n(None, marker.len()));
        request.messages.splice(range, marker);
        self.current -= removed;
        self.spans.drain(..count);
        for span in &mut self.spans {
            span.end -= removed;
        }
        self.prior = Some(text.clone());
        self.carry = None;
        staged.checkpoints.push((through, text));
        Ok(true)
    }

    fn batches(
        &mut self,
        home: &Home,
        active: &Active,
        writer: &Writer<'_>,
        request: &mut Request,
        replay: &mut Vec<Option<Value>>,
        through: usize,
        staged: &mut Staged,
    ) -> Result<bool> {
        let end = self.batch_end(request, through)?;
        let old = request.messages[self.current..end]
            .iter()
            .filter(|m| Self::foldable(m))
            .try_fold(0usize, |n, m| context::measure(m).map(|size| n + size + 1))?;
        // The live copy may contain transient attachment bytes. Only the
        // confirmed, persistable batch may reach a separate summary model.
        let batches = history::batches(&home.state()?.db, active.run)?;
        let mut data = vec![];
        for (i, batch) in batches
            .iter()
            .enumerate()
            .take(through)
            .skip(self.summarized)
        {
            data.extend(records::lines(self.seq, &batch.messages, i)?);
        }
        let Some((text, mut marker)) = writer.fold(
            home,
            active,
            self.batch_prior.as_deref(),
            &data,
            old,
            None,
            |s| {
                let shown = crate::channels::work_summary(&home.state()?.db, active.run, s)?;
                Ok(vec![context::framed(&shown)])
            },
        )?
        else {
            return Ok(false);
        };
        let shown = marker.pop().ok_or(Error::Storage)?;
        self.replace(request, replay, through, end, shown);
        self.batch_prior = Some(text.clone());
        staged.batch = Some((through, text));
        Ok(true)
    }

    pub(in crate::chat) fn compact(
        &mut self,
        home: &Home,
        active: &Active,
        runtime: &super::super::Runtime<'_>,
        request: &mut Request,
        replay: &mut Vec<Option<Value>>,
        through: usize,
        manual: bool,
        optional: bool,
    ) -> Result<Phase> {
        let writer = Writer::new(home, active, runtime, optional, manual)?;
        let model = &active.chosen.model;
        let usable = model.window.saturating_sub(model.reserve);
        let keep = model.bytes(usable * 15 / 100);
        let target = if active.scoped {
            writer.policy.trigger(model)
        } else {
            model.bytes(usable * 25 / 100)
        };
        let mut first = true;
        let mut staged = Staged::default();
        let extensions = self.extension_bytes;
        let measure =
            |request: &Request| context::measure(request).map(|n| n.saturating_add(extensions));
        let mut bytes = measure(request)?;
        let mut exhausted = false;
        loop {
            let sizes = self.costs(request, through)?;
            if sizes.is_empty() {
                exhausted = true;
                break;
            }
            // The fixed prompt and tool catalogue alone can exceed the trigger.
            // With no older turns left, let the model see this turn's small
            // receipts verbatim instead of buying a summary of its own handoff.
            if !active.scoped
                && self.spans.is_empty()
                && bytes <= model.input_bytes()
                && sizes.iter().sum::<usize>() <= keep
            {
                break;
            }
            if !first && bytes <= target {
                break;
            }
            let count = if active.scoped {
                if self.spans.is_empty() {
                    sizes.len()
                } else {
                    self.spans.len()
                }
            } else {
                archive_count(
                    &sizes,
                    keep,
                    bytes.saturating_sub(target),
                    bytes.saturating_sub(model.input_bytes()),
                    first,
                )
            };
            if count == 0 {
                break;
            }
            first = false;
            let history = count.min(self.spans.len());
            // Preserve an edit anchor before the final question, even if
            // the whole prefix fits into a single summary request.
            let separate = history > 1 && self.spans[history - 1].terminal.is_some();
            let before = history - usize::from(separate);
            if before > 0
                && !self.prefix(home, active, &writer, request, replay, before, &mut staged)?
            {
                break;
            }
            if separate && !self.prefix(home, active, &writer, request, replay, 1, &mut staged)? {
                break;
            }
            if count > history
                && !self.batches(
                    home,
                    active,
                    &writer,
                    request,
                    replay,
                    self.summarized + count - history,
                    &mut staged,
                )?
            {
                break;
            }
            bytes = measure(request)?;
        }
        staged.commit(home, active, &writer, manual, exhausted, measure(request)?)
    }
}
