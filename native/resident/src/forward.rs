//! A submit-only port. This is not an owner envelope with a different role.
//! Platform authentication and transport framing stay outside the JSON body.
use crate::{Code, PROTOCOL, Resident, Response};
use dalapp_kernel::{Credential, Error, Grant, Result, Scope, Submission, Target, chat::Seen};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::sync::atomic::Ordering;

// Includes worst-case JSON escapes for an otherwise valid 64 KiB message.
pub const FORWARD_LIMIT: usize = 400 * 1024;

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
pub struct ForwardMessage {
    pub protocol: u32,
    pub target: Target,
    pub request: String,
    pub text: String,
}

impl Resident {
    /// Called only by the trusted platform. Secrets never enter an owner response.
    pub fn issue_forwarder(&self, target: &Target) -> Result<Grant> {
        let _guard = self.core.gate.read().map_err(|_| Error::Poisoned)?;
        if self.stopping().load(Ordering::Acquire) {
            return Err(Error::Stale);
        }
        self.core
            .home
            .bind(&self.core.owner, target, Scope::Forward)
    }

    /// Grant identity, target, idempotency and model availability are checked
    /// together by the same writer that accepts ordinary private messages.
    pub fn forward(&self, credential: &Credential, message: &[u8]) -> Vec<u8> {
        self.accept_forward(credential, message, None).encode()
    }

    pub fn forward_seen(&self, credential: &Credential, message: &[u8], seen: Seen) -> Response {
        self.accept_forward(credential, message, Some(seen))
    }

    fn accept_forward(
        &self,
        credential: &Credential,
        bytes: &[u8],
        seen: Option<Seen>,
    ) -> Response {
        if bytes.len() > FORWARD_LIMIT {
            return Response::Error(Code::Budget);
        }
        let Ok(message) = serde_json::from_slice::<ForwardMessage>(bytes) else {
            return Response::Error(Code::Invalid);
        };
        if message.protocol != PROTOCOL {
            return Response::Error(Code::Unsupported);
        }
        let Ok(_guard) = self.core.gate.read() else {
            return Response::Error(Code::Storage);
        };
        if self.stopping().load(Ordering::Acquire) {
            return Response::Error(Code::Unavailable);
        }
        let input = Submission {
            target: message.target,
            request: message.request,
            text: message.text,
            base: None,
        };
        let Ok(models) = self.core.models() else {
            return Response::Error(Code::Storage);
        };
        if let Err(error) =
            self.core
                .home
                .forward_chat(credential, &input, &models.installed(), seen)
        {
            return Response::Error(error.into());
        }
        // Admission already committed. Losing the wake is not a rejection or
        // permission to resubmit under a new number. No run or content goes out.
        if self.core.signal().is_err() {
            return Response::Error(Code::Unconfirmed);
        }
        Response::Ok(Value::Null)
    }
}
