//! Display-only projection of committed tool receipts. Keep the original
//! arguments and result on the transcript; neither authorizes another call.
use super::super::{Plan, ToolCall, plan};
use crate::resources::{ShellHistoryDetails, ShellHistoryReceipt, ShellHistoryState, ShellTool};
use serde::{Deserialize, Serialize};
use serde_json::{Map, Value};

#[derive(Debug, Serialize)]
pub struct ToolHistoryView {
    name: ToolHistoryName,
    status: ToolHistoryStatus,
    path: Option<String>,
    summary: Option<ToolHistorySummary>,
    files: Option<FileHistoryDetails>,
    shell: Option<ShellHistoryDetails>,
    plan: Option<Plan>,
    shortened: bool,
    original_as_json: bool,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum ToolHistoryName {
    UpdateTaskPlan,
    HistorySearch,
    HistoryRead,
    FileList,
    FileFind,
    FileSearch,
    FileRead,
    FileWrite,
    FileEdit,
    FileDelete,
    FileInspect,
    ReadTurnAttachment,
    ImportAttachment,
    RenderOffice,
    MemorySearch,
    MemoryCreate,
    MemorySave,
    MemoryDelete,
    SkillSearch,
    SkillRead,
    SkillSave,
    SkillDelete,
    UpdateProfile,
    WebSearch,
    WebFetch,
    WebReadMore,
    Retrieve,
    BrowserOpen,
    BrowserRead,
    BrowserAct,
    BrowserCapture,
    BrowserEvaluate,
    BrowserFiles,
    BrowserClose,
    GenerateImage,
    GenerateSpeech,
    GenerateAudio,
    GenerateVideo,
    Command,
    Shell,
    ShellOutput,
    ShellStop,
    ReadWorkRequirements,
    RequestApproval,
    DeliverResponse,
    ReleaseReply,
    ReportTaskResult,
    AddressGroupReply,
    DelegateTask,
    DelegateRemote,
    RemoteResult,
    DelegationStatus,
    CancelDelegationFollowups,
    Mcp,
    Other,
}

impl ToolHistoryName {
    pub(super) fn of(name: &str, shell: Option<ShellTool>) -> Self {
        use ToolHistoryName::*;
        if let Some(shell) = shell {
            return match shell {
                ShellTool::Run => Shell,
                ShellTool::Read => ShellOutput,
                ShellTool::Stop => ShellStop,
            };
        }
        match name {
            plan::NAME => UpdateTaskPlan,
            "history_search" => HistorySearch,
            "history_read" => HistoryRead,
            "file_list" => FileList,
            "file_find" => FileFind,
            "file_search" => FileSearch,
            "file_read" => FileRead,
            "file_write" => FileWrite,
            "file_edit" => FileEdit,
            "file_delete" => FileDelete,
            "file_inspect" => FileInspect,
            "read_turn_attachment" => ReadTurnAttachment,
            "import_attachment" => ImportAttachment,
            "render_office" => RenderOffice,
            "memory_search" => MemorySearch,
            "memory_create" => MemoryCreate,
            "memory_save" => MemorySave,
            "memory_delete" => MemoryDelete,
            "skill_search" => SkillSearch,
            "skill_read" => SkillRead,
            "skill_save" => SkillSave,
            "skill_delete" => SkillDelete,
            "update_profile" => UpdateProfile,
            "web_search" => WebSearch,
            "web_fetch" => WebFetch,
            "web_read_more" => WebReadMore,
            "retrieve" => Retrieve,
            "browser_open" => BrowserOpen,
            "browser_read" => BrowserRead,
            "browser_act" => BrowserAct,
            "browser_capture" => BrowserCapture,
            "browser_evaluate" => BrowserEvaluate,
            "browser_files" => BrowserFiles,
            "browser_close" => BrowserClose,
            "generate_image" => GenerateImage,
            "generate_speech" => GenerateSpeech,
            "generate_audio" => GenerateAudio,
            "generate_video" => GenerateVideo,
            "command" => Command,
            "read_work_requirements" => ReadWorkRequirements,
            "request_approval" => RequestApproval,
            "deliver_response" => DeliverResponse,
            "release_reply" => ReleaseReply,
            "report_task_result" => ReportTaskResult,
            "address_group_reply" => AddressGroupReply,
            "delegate_task" => DelegateTask,
            "delegate_remote" => DelegateRemote,
            "remote_result" => RemoteResult,
            "delegation_status" => DelegationStatus,
            "cancel_delegation_followups" => CancelDelegationFollowups,
            _ if name.starts_with("mcp_") => Mcp,
            _ => Other,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum ToolHistoryStatus {
    Skipped,
    Failed,
    Unconfirmed,
    Running,
    Stopped,
    Succeeded,
}

impl ToolHistoryStatus {
    fn shell(tool: ShellTool, receipt: Option<&ShellHistoryReceipt>) -> Self {
        use ToolHistoryStatus::*;
        let Some(receipt) = receipt else {
            return Unconfirmed;
        };
        let state = receipt.state();
        if tool == ShellTool::Read && receipt.output_read == Some(false) {
            return Failed;
        }
        if state == Some(ShellHistoryState::Unconfirmed) {
            return Unconfirmed;
        }
        match (receipt.ok, state) {
            (Some(false), _) => Failed,
            (None, _) => Unconfirmed,
            (Some(true), Some(ShellHistoryState::Running)) => Running,
            (Some(true), Some(ShellHistoryState::Stopped)) => Stopped,
            (Some(true), _) => Succeeded,
        }
    }
}

#[derive(Debug, Serialize)]
pub enum ToolHistorySummary {
    Shortened,
    NotSent,
    Failed,
    Files { count: i64 },
    Matches { count: i64, skipped: usize },
    Items { count: usize },
    Record { seq: i64 },
    Pages { count: usize },
    PartialPages { count: usize, failed: usize },
    PartialFile,
    Parts { count: i64 },
    Exit { code: i64 },
    Edits { count: usize },
}

#[derive(Debug, Serialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum FileHistoryDetails {
    Write {
        text: String,
        overwrite: bool,
    },
    Edit {
        pairs: Vec<FileHistoryEdit>,
        more: usize,
    },
}

#[derive(Debug, Serialize)]
pub struct FileHistoryEdit {
    before: String,
    after: String,
}

fn text(value: &Value) -> Option<String> {
    match value {
        Value::Null | Value::Array(_) | Value::Object(_) => None,
        Value::String(value) => Some(value.clone()),
        other => Some(other.to_string()),
    }
}

fn number(value: &Value) -> Option<i64> {
    value.as_i64().or_else(|| value.as_str()?.parse().ok())
}

fn count(value: &Value) -> Option<usize> {
    Some(value.as_array()?.len())
}

fn files(name: &ToolHistoryName, args: &Map<String, Value>) -> Option<FileHistoryDetails> {
    match name {
        ToolHistoryName::FileWrite => Some(FileHistoryDetails::Write {
            text: text(args.get("text")?)?,
            overwrite: args
                .get("destination")
                .and_then(|v| text(&v["base"]))
                .is_some(),
        }),
        ToolHistoryName::FileEdit => {
            const MAX: usize = 12;
            let edits = args.get("edits")?.as_array()?;
            if edits.is_empty() {
                return None;
            }
            let pairs = edits
                .iter()
                .take(MAX)
                .filter_map(|entry| {
                    Some(FileHistoryEdit {
                        before: text(&entry["old"])?,
                        after: text(&entry["new"])?,
                    })
                })
                .collect();
            Some(FileHistoryDetails::Edit {
                pairs,
                more: edits.len().saturating_sub(MAX),
            })
        }
        _ => None,
    }
}

fn summary(
    name: &ToolHistoryName,
    args: Option<&Map<String, Value>>,
    data: &Value,
    shortened: bool,
) -> Option<ToolHistorySummary> {
    use ToolHistoryName::*;
    use ToolHistorySummary::*;
    if shortened {
        return Some(Shortened);
    }
    if data["ok"] == false {
        return Some(if data["sent"] == false {
            NotSent
        } else {
            Failed
        });
    }
    Some(match name {
        FileList | FileFind => Files {
            count: number(&data["total"])?,
        },
        FileSearch => Matches {
            count: number(&data["total"])?,
            skipped: count(&data["skipped"]).unwrap_or(0),
        },
        HistorySearch | SkillSearch | MemorySearch | BrowserRead => Items {
            count: count(&data["items"])?,
        },
        HistoryRead => Record {
            seq: number(&data["seq"])?,
        },
        WebFetch | WebReadMore => {
            let count_pages = count(&data["results"])?;
            match count(&data["failures"]).unwrap_or(0) {
                0 => Pages { count: count_pages },
                failed => PartialPages {
                    count: count_pages,
                    failed,
                },
            }
        }
        WebSearch | Retrieve => Items {
            count: count(&data["results"])?,
        },
        ReadTurnAttachment => match count(&data["files"]) {
            Some(count) => Files {
                count: count as i64,
            },
            None if data["eof"] == false => PartialFile,
            None => return None,
        },
        ReleaseReply => Parts {
            count: number(&data["parts"])?,
        },
        GenerateImage => Files {
            count: count(&data["versions"])? as i64,
        },
        Command => Exit {
            code: number(&data["exitCode"]).or_else(|| number(&data["code"]))?,
        },
        FileEdit => Edits {
            count: count(args?.get("edits")?)?,
        },
        _ => return None,
    })
}

pub(super) fn project(call: &ToolCall, result: &Value, refused: bool) -> ToolHistoryView {
    use ToolHistoryName::*;
    let shell_tool = ShellTool::named(&call.name);
    let name = ToolHistoryName::of(&call.name, shell_tool);
    let shell_receipt = shell_tool.and_then(|_| ShellHistoryReceipt::read(result));
    let status = if refused {
        ToolHistoryStatus::Skipped
    } else if let Some(tool) = shell_tool {
        ToolHistoryStatus::shell(tool, shell_receipt.as_ref())
    } else if result["ok"] == false {
        ToolHistoryStatus::Failed
    } else {
        ToolHistoryStatus::Succeeded
    };

    // Non-shell string receipts are displayed without the JSON string wrapper.
    let parsed = if shell_tool.is_none() {
        result
            .as_str()
            .and_then(|raw| serde_json::from_str::<Value>(raw).ok())
    } else {
        None
    };
    let data = parsed.as_ref().unwrap_or(result);
    let object = data.as_object();
    let args = call.arguments.as_object();
    let shortened = if shell_tool.is_some() {
        shell_receipt
            .as_ref()
            .is_some_and(|receipt| receipt.shortened_at_ms.is_some())
    } else {
        object.is_some_and(|value| value.contains_key("shortened_at_ms"))
    };
    let summary = if shell_tool.is_some() {
        shell_receipt.as_ref().and_then(|receipt| {
            use ToolHistorySummary::*;
            if shortened {
                Some(Shortened)
            } else if receipt.ok == Some(false) {
                Some(if receipt.sent == Some(false) {
                    NotSent
                } else {
                    Failed
                })
            } else {
                receipt.summary_exit_code().map(|code| Exit { code })
            }
        })
    } else {
        object.and_then(|_| summary(&name, args, data, shortened))
    };
    let path = match name {
        FileRead | FileWrite | FileEdit | FileDelete | ImportAttachment | RenderOffice
        | GenerateImage | GenerateSpeech | GenerateAudio | GenerateVideo | BrowserCapture
        | BrowserFiles => {
            text(&data["version"]["path"]).filter(|s| crate::resources::review_text::label(s))
        }
        _ => None,
    };
    // Only the accepted result (never the attempted arguments) gives the plan.
    let plan = if matches!(name, UpdateTaskPlan)
        && status == ToolHistoryStatus::Succeeded
        && !shortened
        && object.is_some()
    {
        Plan::deserialize(data).ok()
    } else {
        None
    };
    ToolHistoryView {
        path,
        summary,
        files: args.and_then(|args| files(&name, args)),
        shell: shell_tool
            .zip(shell_receipt)
            .and_then(|(tool, receipt)| receipt.details(tool, &call.arguments)),
        plan,
        name,
        status,
        shortened,
        original_as_json: shell_tool.is_some(),
    }
}
