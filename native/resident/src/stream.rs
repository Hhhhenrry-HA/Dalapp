//! One transport per provisioned service revision. The platform owns TLS,
//! cancellation, credentials and the fixed destination; model clients never
//! supply an endpoint, shell, HTTP headers, or the operation identifier.
use super::Ports;
use dalapp_adapters::{
    anthropic::Messages,
    openai::{ChatCompletions, Responses},
};
use dalapp_kernel::{
    Result,
    chat::{Delta, Request, Turn, Usage},
};
use serde_json::Value;
use std::sync::{
    Mutex,
    atomic::{AtomicU16, Ordering},
};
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

#[derive(Default)]
pub(super) struct ResponseInfo {
    pub status: AtomicU16,
    pub detail: Mutex<Option<String>>,
}

impl ResponseInfo {
    fn reset(&self) {
        self.status.store(0, Ordering::Release);
        *self.detail.lock().unwrap_or_else(|p| p.into_inner()) = None;
    }
}

struct Observed {
    model: super::Model,
    info: Arc<ResponseInfo>,
    protocol: Protocol,
}

impl Observed {
    fn observe<T>(&self, request: impl FnOnce() -> Result<T>) -> Result<T> {
        self.info.reset();
        let result = request();
        if let Err(error) = &result
            && (200..300).contains(&self.info.status.load(Ordering::Acquire))
        {
            // Specific provider errors and transport failures take priority.
            // A 2xx status alone says nothing about completion or billing.
            let mut detail = self.info.detail.lock().unwrap_or_else(|p| p.into_inner());
            if detail.is_none() {
                let reason = match error {
                    dalapp_kernel::Error::Unconfirmed => match self.protocol {
                        Protocol::ChatCompletions => "未收齐回复的结束标记或回执编号。",
                        Protocol::Responses => "未收到完整的最终答复和回执编号。",
                        Protocol::Messages => "未收齐消息的结束标记或回执编号。",
                        #[cfg(feature = "gemini")]
                        Protocol::GenerateContent => "未能核实 Gemini 的回复编号和结束状态。",
                    },
                    dalapp_kernel::Error::Budget => "回复超出了本次请求可用的容量。",
                    dalapp_kernel::Error::Format => "工具调用的参数不完整或格式有误。",
                    dalapp_kernel::Error::Invalid => {
                        "服务返回的内容无法按所选协议读取，请核对服务协议与模型设置。"
                    }
                    _ => return result,
                };
                *detail = Some(reason.into());
            }
        }
        result
    }
}
impl dalapp_kernel::chat::ChatModel for Observed {
    fn response_status(&self) -> Option<u16> {
        match self.info.status.load(Ordering::Acquire) {
            0 => None,
            n => Some(n),
        }
    }
    fn response_error(&self) -> Option<String> {
        self.info
            .detail
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .take()
    }
    fn generate(
        &self,
        op: &str,
        request: &Request,
        progress: &mut dyn FnMut(Delta) -> bool,
    ) -> Result<Turn> {
        self.observe(|| self.model.generate(op, request, progress))
    }
    fn generate_step(
        &self,
        op: &str,
        request: &Request,
        replay: &[Option<Value>],
        progress: &mut dyn FnMut(Delta) -> bool,
    ) -> Result<(Turn, Option<Value>)> {
        self.observe(|| self.model.generate_step(op, request, replay, progress))
    }
    fn generate_reported(
        &self,
        op: &str,
        request: &Request,
        replay: &[Option<Value>],
        progress: &mut dyn FnMut(Delta) -> bool,
    ) -> Result<(Turn, Option<Value>, Option<Usage>)> {
        self.observe(|| self.model.generate_reported(op, request, replay, progress))
    }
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
        self.measured_stream(
            service,
            revision,
            protocol,
            vision,
            move |upload, cancel, _| send(upload, cancel),
        )
    }

    pub(super) fn measured_stream<R: BufRead>(
        &mut self,
        service: &str,
        revision: i64,
        protocol: Protocol,
        vision: Option<String>,
        send: impl Fn(Upload<'_>, Arc<AtomicBool>, &Arc<ResponseInfo>) -> Result<R>
        + Send
        + Sync
        + 'static,
    ) -> Result<()> {
        let send = Arc::new(send);
        self.factory(service, revision, vision, move |cancel| {
            let info = Arc::new(ResponseInfo::default());
            let observed = info.clone();
            let send = send.clone();
            let send = move |upload: Upload<'_>| send(upload, cancel.clone(), &observed);
            let model: super::Model = match protocol {
                #[cfg(feature = "gemini")]
                Protocol::GenerateContent => Arc::new(dalapp_adapters::gemini::Gemini::new(
                    move |operation, input| {
                        send(Upload {
                            operation,
                            model: Some(input.model),
                            body: input.body,
                        })
                    },
                )),
                _ => {
                    let post = move |operation: &str, body: &[u8]| {
                        send(Upload {
                            operation,
                            model: None,
                            body,
                        })
                    };
                    match protocol {
                        Protocol::ChatCompletions => Arc::new(ChatCompletions::new(post)),
                        Protocol::Responses => Arc::new(Responses::new(post)),
                        Protocol::Messages => Arc::new(Messages::new(post)),
                        #[cfg(feature = "gemini")]
                        Protocol::GenerateContent => unreachable!(),
                    }
                }
            };
            Arc::new(Observed {
                model,
                info,
                protocol,
            })
        })
    }
}
