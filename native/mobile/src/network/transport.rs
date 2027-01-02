//! Only the transport selected for this request crosses the platform boundary.
//! A native WebView gateway is not an anonymous OkHttp plan. The core config
//! is the original external executable's document, never a persisted UI model.
use super::Node;
use dalapp_resident::Dispatch;
use serde::Serialize;
use serde_json::Value;
use std::net::IpAddr;

#[derive(Serialize)]
pub(crate) struct ProxyServer {
    pub server: String,
    pub port: u16,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub username: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub password: Option<String>,
}

// Subscription fields may be JSON strings or scalars. Convert them only for
// the platform socket APIs, not for the stored node, its id or the core.
impl ProxyServer {
    pub(super) fn from_node(node: &Node) -> Result<Self, Dispatch> {
        let config = &node.config;
        let scalar = |key: &str| match config.get(key) {
            None => Ok(None),
            Some(Value::String(s)) => Ok(Some(s.clone())),
            Some(v @ (Value::Number(_) | Value::Bool(_))) => Ok(Some(v.to_string())),
            _ => Err(Dispatch::NotSent),
        };
        Ok(Self {
            server: config["server"].as_str().ok_or(Dispatch::NotSent)?.into(),
            port: scalar("port")?
                .and_then(|s| s.parse().ok())
                .filter(|p| *p > 0)
                .ok_or(Dispatch::NotSent)?,
            username: scalar("username")?,
            password: scalar("password")?,
        })
    }
}

#[derive(Serialize)]
#[serde(
    tag = "mode",
    rename_all = "snake_case",
    rename_all_fields = "camelCase"
)]
pub(crate) enum TransportRoute {
    Direct {
        #[serde(skip_serializing_if = "Option::is_none")]
        host: Option<String>,
        #[serde(skip_serializing_if = "Option::is_none")]
        addresses: Option<Vec<IpAddr>>,
        #[serde(skip_serializing_if = "Option::is_none")]
        timeout_ms: Option<u32>,
    },
    Http {
        id: String,
        config: ProxyServer,
        #[serde(skip_serializing_if = "Option::is_none")]
        timeout_ms: Option<u32>,
    },
    Socks {
        id: String,
        config: ProxyServer,
        #[serde(skip_serializing_if = "Option::is_none")]
        timeout_ms: Option<u32>,
    },
    Core {
        id: String,
        config: Value,
        #[serde(skip_serializing_if = "Option::is_none")]
        host: Option<String>,
        #[serde(skip_serializing_if = "Option::is_none")]
        addresses: Option<Vec<IpAddr>>,
        #[serde(skip_serializing_if = "Option::is_none")]
        timeout_ms: Option<u32>,
    },
    // Even a null network is a pin: reject a switch to a new network before
    // dispatch. A plain direct node above has no Android network constraint.
    SystemDirect {
        id: String,
        host: String,
        addresses: Vec<IpAddr>,
        network: Option<i64>,
        timeout_ms: u32,
    },
    SystemHttp {
        id: String,
        host: String,
        addresses: Vec<IpAddr>,
        network: Option<i64>,
        config: ProxyServer,
        timeout_ms: u32,
    },
}

impl TransportRoute {
    pub(crate) fn encode(&self) -> Result<String, Dispatch> {
        serde_json::to_string(self).map_err(|_| Dispatch::NotSent)
    }
}

#[derive(Serialize)]
#[serde(tag = "mode", rename_all = "snake_case")]
pub(crate) enum WebGateway {
    System {
        id: String,
        host: String,
        addresses: Vec<IpAddr>,
        network: Option<i64>,
    },
    Core {
        id: String,
        host: String,
        addresses: Vec<IpAddr>,
        config: Value,
    },
}

impl WebGateway {
    pub(crate) fn id(&self) -> &str {
        match self {
            Self::System { id, .. } | Self::Core { id, .. } => id,
        }
    }
}

pub(crate) enum WebRoute {
    Native(WebGateway),
    Anonymous(TransportRoute),
}

impl WebRoute {
    pub(crate) fn addresses(&self) -> crate::Bridge<&[IpAddr]> {
        use TransportRoute::*;
        match self {
            Self::Native(
                WebGateway::System { addresses, .. } | WebGateway::Core { addresses, .. },
            )
            | Self::Anonymous(
                SystemDirect { addresses, .. }
                | SystemHttp { addresses, .. }
                | Core {
                    addresses: Some(addresses),
                    ..
                }
                | Direct {
                    addresses: Some(addresses),
                    ..
                },
            ) => Ok(addresses),
            _ => Err(dalapp_resident::Code::Invalid),
        }
    }
}
