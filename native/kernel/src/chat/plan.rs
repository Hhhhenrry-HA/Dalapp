//! The run's own plan (K4). It lives in the paired batch journal like any
//! other tool step, so an interrupted run recovers it from its committed pairs;
//! there is no separate plan state.
use super::{Message, ToolCall, ToolSpec};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

pub(super) const NAME: &str = "update_task_plan";
const MAX_STEPS: usize = 12;
const MAX_CRITERIA: usize = 8;
const MAX_TITLE: usize = 96;
const MAX_LINE: usize = 320;
/// Final answers withheld while checks are open, before the run ends unanswered.
pub(super) const MAX_HOLDS: u32 = 5;

/// Refusal codes the model reads in a tool result. Each refused call executed nothing.
pub(super) mod code {
    pub const GOAL_CHANGED: &str = "plan_goal_changed";
    pub const CRITERIA_CHANGED: &str = "plan_criteria_changed";
    pub const CRITERIA_UNMET: &str = "criteria_unmet";
    pub const UNCHECKED_CHANGES: &str = "unchecked_changes";
    pub const DELIVERY_HELD: &str = "delivery_held";
    pub const REOPEN_PLAN: &str = "plan_reopen_required";
    pub const HANDED_BACK: &str = "plan_handed_back";
    pub const ALL: &[&str] = &[
        GOAL_CHANGED,
        CRITERIA_CHANGED,
        CRITERIA_UNMET,
        UNCHECKED_CHANGES,
        DELIVERY_HELD,
        REOPEN_PLAN,
        HANDED_BACK,
    ];
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
enum StepStatus {
    Pending,
    InProgress,
    Completed,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
enum Status {
    #[default]
    Active,
    Completed,
    Waiting,
    Blocked,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Step {
    title: String,
    status: StepStatus,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Criterion {
    title: String,
    met: bool,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Plan {
    goal: String,
    steps: Vec<Step>,
    #[serde(default)]
    criteria: Vec<Criterion>,
    #[serde(default)]
    status: Status,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    reason: Option<String>,
}

fn line(text: &str, max: usize) -> bool {
    !text.trim().is_empty()
        && text.chars().count() <= max
        && !text
            .chars()
            .any(|c| c.is_control() || c == '\u{2028}' || c == '\u{2029}')
}

impl Plan {
    fn parse(arguments: &Value) -> Option<Self> {
        let plan: Self = serde_json::from_value(arguments.clone()).ok()?;
        let mut titles = std::collections::HashSet::new();
        let valid = line(&plan.goal, MAX_LINE)
            && (1..=MAX_STEPS).contains(&plan.steps.len())
            && plan.steps.iter().all(|s| line(&s.title, MAX_TITLE))
            && plan
                .steps
                .iter()
                .filter(|s| s.status == StepStatus::InProgress)
                .count()
                <= 1
            && plan.criteria.len() <= MAX_CRITERIA
            && plan
                .criteria
                .iter()
                .all(|c| line(&c.title, MAX_TITLE) && titles.insert(c.title.trim()))
            && match plan.status {
                Status::Waiting | Status::Blocked => {
                    plan.reason.as_deref().is_some_and(|r| line(r, MAX_LINE))
                }
                _ => plan.reason.is_none(),
            };
        valid.then_some(plan)
    }
    fn checks(&self) -> bool {
        !self.criteria.is_empty()
    }
}

/// Run-local view of the last accepted plan.
#[derive(Default)]
pub(super) struct Tracker {
    current: Option<Plan>,
    pub holds: u32,
}

impl Tracker {
    pub(super) fn display(&self) -> crate::Result<Option<Value>> {
        self.current
            .as_ref()
            .map(serde_json::to_value)
            .transpose()
            .map_err(|_| crate::Error::Storage)
    }

    /// The last accepted plan among this run's committed pairs.
    pub fn recover(messages: &[Message]) -> Self {
        let mut tracker = Self::default();
        let mut calls: &[ToolCall] = &[];
        for message in messages {
            match message {
                Message::Assistant { calls: c, .. } => calls = c,
                Message::Tool { id, value } => {
                    if let Some(call) = calls.iter().find(|c| c.id == *id && c.name == NAME)
                        && !super::runner::is_refusal(value)
                        && let Some(plan) = Plan::parse(&call.arguments)
                    {
                        tracker.current = Some(plan);
                    }
                }
                _ => {}
            }
        }
        tracker
    }
    /// Active with criteria: delivery waits for the check.
    pub fn open(&self) -> bool {
        self.current
            .as_ref()
            .is_some_and(|p| p.status == Status::Active && p.checks())
    }
    /// Completed with criteria: a further change needs the plan reopened.
    pub fn verified(&self) -> bool {
        self.current
            .as_ref()
            .is_some_and(|p| p.status == Status::Completed && p.checks())
    }
    /// Waiting or blocked: only a written reply remains.
    pub fn handed_back(&self) -> bool {
        self.current
            .as_ref()
            .is_some_and(|p| matches!(p.status, Status::Waiting | Status::Blocked))
    }
    /// Compact one-line summary of an unfinished plan (active, waiting, blocked)
    /// so local compaction retains open goals and unmet criteria.
    pub fn unfinished_summary(&self) -> Option<String> {
        let plan = self.current.as_ref()?;
        if plan.status == Status::Completed {
            return None;
        }
        let status = match plan.status {
            Status::Active => "active",
            Status::Waiting => "waiting",
            Status::Blocked => "blocked",
            Status::Completed => return None,
        };
        let mut out = format!("{status}: {}", plan.goal.trim());
        let unmet: Vec<&str> = plan
            .criteria
            .iter()
            .filter(|c| !c.met)
            .map(|c| c.title.trim())
            .collect();
        if !unmet.is_empty() {
            out.push_str(" [unmet: ");
            out.push_str(&unmet.join("; "));
            out.push(']');
        }
        if let Some(reason) = plan.reason.as_deref() {
            out.push_str(" (");
            out.push_str(reason.trim());
            out.push(')');
        }
        Some(out)
    }
    pub fn declares_checks(call: &ToolCall) -> bool {
        call.name == NAME
            && call.arguments["criteria"]
                .as_array()
                .is_some_and(|c| !c.is_empty())
    }
    pub fn completes(call: &ToolCall) -> bool {
        call.name == NAME && call.arguments["status"] == "completed"
    }
    /// Accept a full plan or name why it was refused.
    pub fn update(&mut self, arguments: &Value) -> Result<Value, &'static str> {
        let next = Plan::parse(arguments).ok_or("invalid_arguments")?;
        if next.status == Status::Completed && next.criteria.iter().any(|c| !c.met) {
            return Err(code::CRITERIA_UNMET);
        }
        if let Some(previous) = &self.current {
            if previous.goal != next.goal {
                return Err(code::GOAL_CHANGED);
            }
            if !previous
                .criteria
                .iter()
                .map(|c| &c.title)
                .eq(next.criteria.iter().map(|c| &c.title))
            {
                return Err(code::CRITERIA_CHANGED);
            }
        }
        let value = serde_json::to_value(&next).map_err(|_| "invalid_arguments")?;
        self.current = Some(next);
        Ok(value)
    }
}

pub(super) fn spec() -> ToolSpec {
    let text = |description: &str, max: usize| json!({"type":"string","minLength":1,"maxLength":max,"description":description});
    ToolSpec {
        name: NAME.into(),
        description: format!(
            "Track a multi-step request with a plan for this run; simple answers need none. Send the full plan when work starts and whenever it changes. \
The first accepted plan fixes the goal and the ordered criterion titles for the rest of the run. \
While the plan is active and has criteria, your final reply and delivery tools wait until you check the results and mark it completed; a withheld reply is not shown to the user (at most {MAX_HOLDS} times, then the run ends without a reply). \
A completed plan with criteria refuses further changes until you set it back to active. Waiting and blocked leave only a written reply. \
Returns the accepted plan. Refusals return {{\"error\":code}} and keep the previous plan: invalid_arguments, {}, {}, {} (a criterion is not met), {} (this batch also changes results; check them in a later step). \
Other tools may return {}, {} or {} when the plan holds them.",
            code::GOAL_CHANGED,
            code::CRITERIA_CHANGED,
            code::CRITERIA_UNMET,
            code::UNCHECKED_CHANGES,
            code::DELIVERY_HELD,
            code::REOPEN_PLAN,
            code::HANDED_BACK,
        ),
        parameters: json!({
            "type":"object","additionalProperties":false,"required":["goal","steps"],
            "properties":{
                "goal": text("The result the user should receive and its essential constraints, in one line.", MAX_LINE),
                "steps": {"type":"array","minItems":1,"maxItems":MAX_STEPS,
                    "description":"Actions in work order, at most one in_progress.",
                    "items":{"type":"object","additionalProperties":false,"required":["title","status"],
                        "properties":{"title": text("A short action.", MAX_TITLE),
                            "status":{"type":"string","enum":["pending","in_progress","completed"]}}}},
                "criteria": {"type":"array","maxItems":MAX_CRITERIA,
                    "description":"Observable checks for when finishing the steps alone would not establish success, such as constraints or a deliverable. Omit for routine work.",
                    "items":{"type":"object","additionalProperties":false,"required":["title","met"],
                        "properties":{"title": text("One observable condition.", MAX_TITLE),
                            "met":{"type":"boolean","description":"True only after checking the actual result."}}}},
                "status": {"type":"string","enum":["active","completed","waiting","blocked"],
                    "description":"Defaults to active. completed requires every criterion met. waiting: a decision the user must make. blocked: an obstacle you cannot resolve."},
                "reason": text("Only for waiting or blocked: the decision needed or the obstacle.", MAX_LINE)
            }
        }),
    }
}

/// One request's system section while a final reply is withheld.
pub(super) fn hold_notice(holds: u32) -> String {
    format!(
        "\n\n# Reply on hold ({holds}/{MAX_HOLDS})\nYour last reply was withheld: the plan is active and has criteria. Check the results against the criteria and record the outcome with {NAME}: completed with every criterion met, waiting for a user decision, or blocked by an obstacle. Results you already have remain valid. This grants no new permission."
    )
}
