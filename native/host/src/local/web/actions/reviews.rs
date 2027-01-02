//! Always refresh the permission and kernel-issued proof before deciding.
mod summary;
use super::*;
use wire::ApprovalKind as Kind;

// Compare the client's completed reads with the current projection in display order.
// This is a consistency check, not a substitute for the grant and operation proof.
fn material_digests(detail: &wire::ApprovalDetail) -> Vec<&str> {
    if let Some(write) = &detail.large {
        return write
            .previous
            .iter()
            .map(|file| file.sha256.as_str())
            .chain(std::iter::once(write.after_sha256.as_str()))
            .collect();
    }
    if let Some(parts) = &detail.parts {
        return parts.iter().map(|part| part.sha256.as_str()).collect();
    }
    detail
        .reply
        .iter()
        .flatten()
        .filter_map(|part| part.file.as_ref().map(|file| file.digest.as_str()))
        .collect()
}

fn unavailable() -> wire::ApprovalDetail {
    wire::ApprovalDetail {
        unavailable: Some(true),
        ..detail(None)
    }
}

fn detail(recipient: Option<wire::Audience>) -> wire::ApprovalDetail {
    wire::ApprovalDetail {
        Publish: None,
        Execute: None,
        Delegate: None,
        recipient,
        file: None,
        large: None,
        reply: None,
        parts: None,
        call: None,
        resources: None,
        command: None,
        unavailable: None,
    }
}

/// The arguments as the reviewer reads them. Only an object is a complete
/// request; anything else is shown but cannot be approved inline.
fn call(
    value: &Value,
    detail: dalapp_kernel::resources::ReviewDetail,
) -> Result<(wire::ToolCall, bool)> {
    let arguments = &value["arguments"];
    let text = match arguments {
        Value::String(text) => text.clone(),
        other => serde_json::to_string_pretty(other).map_err(|_| Error::Format)?,
    };
    let name = value["name"].as_str().ok_or(Error::Content)?.to_owned();
    Ok((
        wire::ToolCall {
            name,
            arguments: text,
            facts: summary::facts(detail)?,
        },
        arguments.is_object(),
    ))
}

fn media_parts(value: &Value) -> Result<Vec<wire::ReviewPart>> {
    let parts: Vec<dalapp_kernel::resources::MediaPart> = decode(value.clone())?;
    parts
        .into_iter()
        .map(|part| {
            let (id, project, path, revision) = match part.file {
                Some(file) => (
                    Some(file.id),
                    Some(file.project),
                    Some(file.path),
                    Some(file.revision),
                ),
                None => (None, None, None, None),
            };
            Ok(wire::ReviewPart {
                position: part.position.try_into().map_err(|_| Error::Format)?,
                kind: part.kind,
                id,
                project,
                path,
                revision,
                bytes: part.bytes.try_into().map_err(|_| Error::Format)?,
                sha256: part.sha256,
            })
        })
        .collect()
}

impl Client<'_> {
    /// `inline`: the detail carries the complete request, so a phone may
    /// approve it in place. Binary parts, large writes and group posts are
    /// decided where the exact bytes can be opened.
    pub(super) fn approvals(&self) -> Result<Vec<wire::Approval>> {
        require(self.rights.review)?;
        let pending = self.call(Intent::Approvals {})?;
        let mut items = Vec::new();
        for row in rows(&pending["channels"])? {
            if !self.permitted(&row["assistant"]) {
                continue;
            }
            let action = &row["action"];
            if let Some(room) = action["Publish"]["room"].as_i64() {
                if !self.rights.groups
                    || !self.group_allowed(&self.call(Intent::Group { room })?)
                    || (!self.rights.files && !rows(&action["Publish"]["parts"])?.is_empty())
                {
                    continue;
                }
            } else if action.get("Delegate").is_some() {
                if !self.rights.tasks || !self.permitted(&action["Delegate"]["target"]) {
                    continue;
                }
            } else if action.get("Execute").is_none() || !self.rights.tasks {
                continue;
            }
            let ticket: wire::Ticket = decode(row["ticket"].clone())?;
            // Keep a decline handle, but never forward unsafe labels or bodies.
            let detail: wire::ApprovalDetail = if row["reviewable"] == true {
                decode(action.clone())?
            } else {
                unavailable()
            };
            items.push(wire::Approval {
                assistant: field(row, "assistant")?.to_owned(),
                run: ticket.run,
                operation: None,
                kind: Kind::Channel,
                proof: None,
                inline: detail.unavailable != Some(true) && detail.Publish.is_none(),
                ticket: Some(ticket),
                detail,
            });
        }
        for row in rows(&pending["tools"])? {
            let a = &row["target"]["assistant"];
            if !self.permitted(a) {
                continue;
            }
            let audience = &row["recipient"];
            if let Some(room) = audience["group"].as_i64() {
                if !self.rights.groups || !self.group_allowed(&self.call(Intent::Group { room })?) {
                    continue;
                }
            } else if *audience != "private" && !self.rights.tasks {
                continue;
            }
            let check = match self.call(Intent::InspectReview {
                target: decode(row["target"].clone())?,
                operation: field(row, "operation")?.into(),
                run: decode(row["run"].clone())?,
            }) {
                Ok(v) => v,
                Err(Error::Stale | Error::Missing) => continue,
                Err(e) => return Err(e),
            };
            // When the kernel withholds approval evidence, still enforce the
            // original grant before exposing even a rejection handle. Never
            // treat a missing write/delivery preview as an ordinary tool call.
            let visible = check["reviewable"].as_bool().ok_or(Error::Content)?;
            let kind = if visible {
                let Ok(action) =
                    serde_json::from_value::<Kind>(check["approval"]["action"].clone())
                else {
                    continue;
                };
                action
            } else {
                let summary = &check["summary"];
                if summary.get("change") != Some(&Value::Null) {
                    continue;
                }
                use dalapp_kernel::resources::ReviewDetail;
                match decode::<ReviewDetail>(summary["detail"].clone())? {
                    ReviewDetail::Write { .. } if check["file"].is_object() => Kind::ApproveWrite,
                    ReviewDetail::Write { .. } if check["large_write"].is_object() => {
                        Kind::ApproveLargeWrite
                    }
                    ReviewDetail::Delivery { .. } if check["reply"].is_array() => {
                        Kind::ApprovePrivateReply
                    }
                    ReviewDetail::Delivery { .. } if check["private_media"].is_object() => {
                        Kind::ApprovePrivateMedia
                    }
                    ReviewDetail::Delivery { .. } if check["scoped_parts"].is_object() => {
                        Kind::ApproveScopedParts
                    }
                    ReviewDetail::Delivery { .. } | ReviewDetail::Write { .. } => continue,
                    _ => Kind::Review,
                }
            };
            match &kind {
                Kind::ApproveWrite | Kind::ApproveLargeWrite if self.rights.write => {}
                Kind::ApprovePrivateReply
                | Kind::ApprovePrivateMedia
                | Kind::ApproveScopedParts
                    if self.rights.files => {}
                Kind::Review => {
                    if !self.rights.files
                        && (row["previous"].is_object()
                            || row["source"].is_object()
                            || rows(&row["resources"])?
                                .iter()
                                .any(|r| r["kind"] == "project"))
                    {
                        continue;
                    }
                }
                _ => continue,
            }
            if !visible {
                // Rejection only needs the original operation, not approval evidence.
                items.push(wire::Approval {
                    assistant: a.as_str().ok_or(Error::Content)?.to_owned(),
                    run: decode(row["run"].clone())?,
                    operation: Some(field(row, "operation")?.to_owned()),
                    kind,
                    proof: None,
                    ticket: None,
                    detail: unavailable(),
                    inline: false,
                });
                continue;
            }
            let mut detail = detail(if *audience == "private" {
                Some(wire::Audience {
                    private: Some(true),
                    delegated: None,
                    work: None,
                    group: None,
                    scheduled: None,
                })
            } else {
                decode(audience.clone())?
            });
            let inline = match &kind {
                Kind::ApproveWrite => {
                    detail.file = Some(decode(check["file"].clone())?);
                    true
                }
                Kind::ApproveLargeWrite => {
                    detail.large = Some(decode(check["large_write"].clone())?);
                    false
                }
                Kind::ApprovePrivateReply => {
                    detail.reply = Some(decode(check["reply"].clone())?);
                    false
                }
                Kind::ApprovePrivateMedia => {
                    detail.parts = Some(media_parts(&check["private_media"]["parts"])?);
                    false
                }
                Kind::ApproveScopedParts => {
                    detail.parts = Some(media_parts(&check["scoped_parts"]["parts"])?);
                    false
                }
                _ => {
                    let summary = &check["summary"];
                    let (shown, complete) =
                        call(&check["call"], decode(summary["detail"].clone())?)?;
                    detail.call = Some(shown);
                    detail.resources = Some(decode(summary["resources"].clone())?);
                    if !complete {
                        detail.unavailable = Some(true);
                    }
                    complete
                }
            };
            items.push(wire::Approval {
                assistant: a.as_str().ok_or(Error::Content)?.to_owned(),
                run: decode(row["run"].clone())?,
                operation: Some(field(row, "operation")?.to_owned()),
                kind,
                proof: Some(decode(check["approval"].clone())?),
                ticket: None,
                detail,
                inline,
            });
        }
        #[cfg(windows)]
        if let Endpoint::Owner { root, .. } = &self.endpoint {
            for row in &mut items {
                let detail = &mut row.detail;
                let Some(command) = detail
                    .resources
                    .iter()
                    .flatten()
                    .find(|i| i.kind == "command")
                else {
                    continue;
                };
                let saved = crate::resources::command_info(
                    root,
                    &command.id,
                    command.revision,
                    &command.name,
                );
                // Recheck the same saved script for display and decision.
                match saved {
                    Ok(info)
                        if dalapp_kernel::resources::reviewable_command(
                            &info.name,
                            &info.folder,
                            &info.script,
                        ) =>
                    {
                        detail.command = Some(info)
                    }
                    Ok(_) | Err(Error::Missing | Error::Stale) => {
                        *detail = unavailable();
                        row.proof = None;
                        row.inline = false;
                    }
                    Err(e) => return Err(e),
                }
            }
        }
        Ok(items)
    }

    fn current(&self, input: &wire::ApprovalRef) -> Result<wire::Approval> {
        for row in self.approvals()? {
            if row.assistant == input.assistant
                && row.run == input.run
                && json!(row.kind) == json!(input.kind)
                && row.operation == input.operation
                && json!(row.proof) == json!(input.proof)
                && json!(row.ticket) == json!(input.ticket)
            {
                return Ok(row);
            }
        }
        Err(Error::Stale)
    }

    pub(super) fn review_bytes(&self, d: wire::ReviewBytesInput) -> Result<Value> {
        require(self.rights.files)?;
        let target = self.target(&d.assistant)?;
        let row = self.current(&wire::ApprovalRef {
            assistant: d.assistant,
            run: d.run,
            kind: d.kind,
            operation: d.operation,
            proof: d.proof,
            ticket: d.ticket,
        })?;
        require(row.detail.unavailable != Some(true) && row.proof.is_some())?;
        let run = row.run;
        let operation = row.operation.ok_or(Error::Denied)?;
        let offset = offset(d.offset)?;
        let limit = 65536;
        match row.kind {
            Kind::ApproveLargeWrite => self.call(Intent::ReadReviewWrite {
                target,
                run,
                operation,
                offset,
                limit,
                side: decode(json!(d.side))?,
            }),
            Kind::ApprovePrivateReply | Kind::ApprovePrivateMedia | Kind::ApproveScopedParts => {
                self.call(Intent::ReadReviewReply {
                    target,
                    run,
                    operation,
                    offset,
                    limit,
                    position: d.position.ok_or(Error::Invalid)? as usize,
                })
            }
            _ => Err(Error::Denied),
        }
    }
    pub(super) fn decide(&self, d: wire::DecideInput) -> Result<Value> {
        let target = self.target(&d.assistant)?;
        let row = self.current(&wire::ApprovalRef {
            assistant: d.assistant,
            run: d.run,
            kind: d.kind,
            operation: d.operation,
            proof: d.proof,
            ticket: d.ticket,
        })?;
        if d.allow
            && (row.detail.unavailable == Some(true)
                || !d
                    .verified
                    .as_deref()
                    .unwrap_or_default()
                    .iter()
                    .map(String::as_str)
                    .eq(material_digests(&row.detail))
                || (!row.inline && matches!(self.endpoint, Endpoint::Owner { phone: true, .. })))
        {
            return Err(Error::Denied);
        }
        let run = row.run;
        if let Some(ticket) = row.ticket {
            return self.call(Intent::Decide {
                target,
                ticket: dalapp_kernel::Ticket {
                    run: ticket.run,
                    revision: ticket.revision,
                },
                approve: d.allow,
            });
        }
        let operation = row.operation.ok_or(Error::Denied)?;
        if !d.allow {
            return self.call(Intent::Review {
                target,
                run,
                operation,
                approve: false,
            });
        }
        let proof = row.proof.ok_or(Error::Denied)?;
        let intent = match proof.action {
            Kind::Review => Intent::Review {
                target,
                run,
                operation,
                approve: d.allow,
            },
            Kind::ApprovePrivateReply => Intent::ApprovePrivateReply {
                target,
                run,
                operation,
            },
            Kind::ApprovePrivateMedia => Intent::ApprovePrivateMedia {
                target,
                run,
                operation,
                parts_sha256: proof.parts_sha256.ok_or(Error::Format)?,
            },
            Kind::ApproveScopedParts => Intent::ApproveScopedParts {
                target,
                run,
                operation,
                parts_sha256: proof.parts_sha256.ok_or(Error::Format)?,
                audience: decode(json!(proof.audience))?,
            },
            Kind::ApproveWrite => Intent::ApproveWrite {
                target,
                run,
                operation,
            },
            Kind::ApproveLargeWrite => Intent::ApproveLargeWrite {
                target,
                run,
                operation,
                previous_id: proof.previous_id,
                after_sha256: proof.after_sha256.ok_or(Error::Format)?,
            },
            _ => return Err(Error::Denied),
        };
        self.call(intent)
    }
}
