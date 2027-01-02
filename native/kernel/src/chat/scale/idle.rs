//! A stale deadline must not buy a summary. Neither an uncertain optional
//! charge nor crossing a topic boundary can strand or erase the next send.
use super::*;
use crate::{
    Error, Phase,
    channels::ChannelTools,
    chat::{ChatModel, ContextMeter, Delta, Message, Outcome, Request, Runtime, Seen, Turn},
    resources::{ResourceHost, Resources},
};

struct Local;
impl ResourceHost for Local {}

struct Provider(bool);
impl ChatModel for Provider {
    fn response_status(&self) -> Option<u16> {
        Some(200)
    }
    fn response_error(&self) -> Option<String> {
        Some("stream ended at messages[7]".into())
    }
    fn generate(
        &self,
        op: &str,
        request: &Request,
        _: &mut dyn FnMut(Delta) -> bool,
    ) -> Result<Turn> {
        if let Some(Message::User(last)) = request.messages.last() {
            if last == "after idle" {
                assert!(
                    request
                        .messages
                        .iter()
                        .any(|m| matches!(m,Message::User(s) if s.starts_with("old-")))
                );
            } else if last == "fresh" {
                assert_eq!(request.messages.len(), 1);
            } else if self.0 {
                return Err(Error::Unconfirmed);
            }
        }
        Ok(Turn {
            text: "short".into(),
            receipt: op.into(),
            reasoning: None,
            calls: vec![],
        })
    }
}

#[test]
fn idle_deadline_is_rechecked_and_optional_billing_does_not_block_the_owner() -> Result<()> {
    for fallback in [false, true] {
        let (root, key, home, t) = fixture()?;
        for n in 1..=3 {
            home.state()?.db.execute(
                "INSERT INTO messages(assistant,content,created_ms) VALUES(?,?,1000)",
                params![t.assistant, format!("old-{n} {}", "x".repeat(1150))],
            )?;
        }
        let installed = &[("local", 1)];
        assert!(home.next_idle(&key, &[], |_| false)?.is_none());
        let next = || {
            home.next_idle(&key, installed, |_| false)?
                .ok_or(Error::Missing)
        };
        let due = next()?;
        let model = Provider(fallback);
        let meter = ContextMeter {
            resources: Resources::new(&home, &key, &Local),
            channels: ChannelTools::new(&home, &key),
            place: None,
        };
        let claim = |at| home.claim_idle(&key, &due, at, installed, &meter);
        assert!(matches!(claim(due.due - 1), Err(Error::Stale)));
        let runtime = Runtime::new("local", &model).with_context_meter(&meter);
        let send = |text: &str| -> Result<i64> {
            let (policy, _, history) = home.chat_preconditions(&key, &t)?;
            let seen = Seen {
                selection: 1,
                policy,
                history,
                compaction: Some(home.compression_preference(&key)?),
            };
            let msg = Submission {
                target: t.clone(),
                request: text.into(),
                text: text.into(),
                base: None,
            };
            let Receipt::Admitted { run } =
                home.submit_conversation(&key, &msg, installed, seen)?
            else {
                return Err(Error::Storage);
            };
            Ok(run)
        };
        if fallback {
            let run = send("after idle")?;
            assert!(matches!(claim(due.due), Err(Error::Stale)));
            assert_eq!(home.converse(run, &runtime)?, Phase::Answered);
            let ops = home.operations(&key, run)?;
            assert!(
                ops.iter()
                    .any(|op| op.summary && matches!(op.outcome, Outcome::Unknown))
            );
            assert!(home.pending_receipt(&key, run, None)?.is_none());
            let progress = serde_json::to_value(home.turn_progress(&key, &t, run, None)?).unwrap();
            assert_eq!(progress["failure"]["summary"], true);
            assert_eq!(progress["failure"]["error"], "stream ended at messages[7]");
            let issue = progress["issue_id"].as_str().ok_or(Error::Missing)?;
            home.dismiss_turn_issue(&key, &t, run, None, issue)?;
            let hidden = serde_json::to_value(home.turn_progress(&key, &t, run, None)?).unwrap();
            assert_eq!(hidden["issue_dismissed"], true);
            assert_eq!(hidden["failure"], progress["failure"]);
            let logs = home.diagnostics(&key)?.logs;
            assert!(logs[0].error.is_none());
            assert_eq!(
                logs[1].error.as_deref(),
                progress["failure"]["error"].as_str()
            );
            home.clear_diagnostics(&key)?;
            let cleared = serde_json::to_value(home.turn_progress(&key, &t, run, None)?).unwrap();
            assert!(cleared["failure"].is_null());
        } else {
            let ready = claim(due.due)?.ok_or(Error::Missing)?;
            assert!(home.ready(&key, 8)?.is_empty());
            assert!(home.next_idle(&key, installed, |_| false)?.is_none());
            assert_eq!(home.converse(ready.run, &runtime)?, Phase::Compacted);
            assert!(home.timeline(&key, &t, "", None, 8)?.checkpoint.is_some());
        }
        let page = home.timeline(&key, &t, "", None, 8)?;
        home.new_topic(&key, &t, page.revision)?;
        assert!(home.next_idle(&key, installed, |_| false)?.is_none());
        assert_eq!(home.converse(send("fresh")?, &runtime)?, Phase::Answered);
        assert_eq!(home.history(&key, &t, "old-", None, 8)?.records.len(), 3);
        drop(home);
        clean(&root)?;
    }
    Ok(())
}
