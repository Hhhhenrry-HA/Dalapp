//! One transport per provisioned service revision. The platform owns TLS,
//! cancellation, credentials and the fixed destination; model clients never
//! supply an endpoint, shell, HTTP headers, or the operation identifier.
use super::Ports;
use dalapp_adapters::{
    anthropic::Messages,
    openai::{ChatCompletions, Responses},
};
use dalapp_kernel::Result;
use std::{
    io::BufRead,
    sync::{Arc, atomic::AtomicBool},
};

#[derive(Clone, Copy, Debug, PartialEq, Eq, serde::Deserialize, serde::Serialize)]
#[serde(rename_all = "snake_case")]
pub enum Protocol {
    ChatCompletions,
    Responses,
    Messages,
    #[cfg(feature = "gemini")]
    GenerateContent,
}

pub struct Upload<'a> {
    pub operation: &'a str,
    /// Only generateContent addresses a specific model in the resource path.
    pub model: Option<&'a str>,
    pub body: &'a [u8],
}

impl Ports {
    /// One invocation opens ONE bounded stream. Partial or ambiguous writes
    /// must return `Unconfirmed`. Dropping the reader must end the transport.
    pub fn stream<R: BufRead>(
        &mut self,
        service: &str,
        revision: i64,
        protocol: Protocol,
        vision: Option<String>,
        send: impl Fn(Upload<'_>) -> Result<R> + Send + Sync + 'static,
    ) -> Result<()> {
        self.cancellable_stream(service, revision, protocol, vision, move |upload, _| {
            send(upload)
        })
    }

    /// The signal belongs to this worker, not a service or a durable run id.
    /// Observe it while waiting for the first byte as well as between chunks.
    /// It does not certify that a dispatched operation was stopped remotely.
    pub fn cancellable_stream<R: BufRead>(
        &mut self,
        service: &str,
        revision: i64,
        protocol: Protocol,
        vision: Option<String>,
        send: impl Fn(Upload<'_>, Arc<AtomicBool>) -> Result<R> + Send + Sync + 'static,
    ) -> Result<()> {
        let send = Arc::new(send);
        self.factory(service, revision, vision, move |cancel| {
            let send = send.clone();
            #[cfg(feature = "gemini")]
            if protocol == Protocol::GenerateContent {
                return Arc::new(dalapp_adapters::gemini::Gemini::new(
                    move |operation, input| {
                        send(
                            Upload {
                                operation,
                                model: Some(input.model),
                                body: input.body,
                            },
                            cancel.clone(),
                        )
                    },
                ));
            }
            let post = move |operation: &str, body: &[u8]| {
                send(
                    Upload {
                        operation,
                        model: None,
                        body,
                    },
                    cancel.clone(),
                )
            };
            match protocol {
                Protocol::ChatCompletions => Arc::new(ChatCompletions::new(post)),
                Protocol::Responses => Arc::new(Responses::new(post)),
                Protocol::Messages => Arc::new(Messages::new(post)),
                #[cfg(feature = "gemini")]
                Protocol::GenerateContent => unreachable!(),
            }
        })
    }
}
