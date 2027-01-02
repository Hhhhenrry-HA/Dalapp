//! Android provider editor values, not a second connection or service format.
use crate::{Bridge, call, length, output};
use dalapp_kernel::{
    Error, Result,
    chat::{ModelRecord, Preset, ReasoningEffort, Service, Temperature},
};
use dalapp_resident::{Auth, Code, Connection, Protocol, Setting};
use jni::{
    JNIEnv,
    objects::{JByteArray, JClass},
    sys::jbyteArray,
};
use serde::{Deserialize, Serialize};
use std::ptr;

#[derive(Clone, Copy, Deserialize)]
enum ProviderBrand {
    OpenAiCompatible,
    OpenAiResponses,
    Anthropic,
    Google,
    GoogleVertex,
}

impl ProviderBrand {
    fn protocol(self) -> Protocol {
        match self {
            Self::OpenAiCompatible => Protocol::ChatCompletions,
            Self::OpenAiResponses => Protocol::Responses,
            Self::Anthropic => Protocol::Messages,
            Self::Google | Self::GoogleVertex => Protocol::GenerateContent,
        }
    }

    fn endpoint(self, address: &str) -> EndpointForm {
        let default_address = self.protocol().default_address();
        let entered = address.trim();
        let address = if entered.is_empty() {
            default_address
        } else {
            entered
        };
        let default_auth = if matches!(self, Self::Anthropic | Self::Google)
            && address.trim_end_matches('/') == default_address
        {
            EditorAuth::Native
        } else {
            EditorAuth::Bearer
        };
        let valid = !address.chars().any(|c| c.is_whitespace() || c.is_control())
            && !address.contains(['@', '?', '#', '\\'])
            && address
                .split_once("://")
                .is_some_and(|(_, rest)| !rest.starts_with('/'))
            && url::Url::parse(address).is_ok_and(|url| {
                matches!(url.scheme(), "http" | "https") && url.has_host() && url.port() != Some(0)
            });
        EndpointForm {
            default_address: default_address.into(),
            default_auth,
            using_default: entered == default_address,
            address: address.into(),
            valid,
        }
    }
}

#[derive(Clone, Copy, Deserialize, Serialize)]
enum EditorAuth {
    Bearer,
    Native,
}

#[derive(Serialize)]
struct EndpointForm {
    default_address: String,
    default_auth: EditorAuth,
    using_default: bool,
    address: String,
    valid: bool,
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct ModelForm {
    id: String,
    model: String,
    display_name: String,
    context: i32,
    output: i32,
    vision: bool,
    reasoning: bool,
    tools: bool,
    effort: ReasoningEffort,
    temperature: Option<Temperature>,
}

impl ModelForm {
    const DEFAULT_CONTEXT: i32 = 256_000;
    const DEFAULT_OUTPUT: i32 = 32_000;

    fn normalize(mut self) -> Self {
        self.model = self.model.trim().to_owned();
        self.context = self.context.max(4_096);
        self.output = self.output.max(256);
        self
    }

    fn into_preset(self) -> Preset {
        let model = self.normalize();
        Preset {
            name: model.model,
            record: Some(ModelRecord {
                id: model.id,
                display_name: model.display_name,
            }),
            token_budget: true,
            window: model.context as usize,
            reserve: model.output as usize,
            tools: model.tools,
            reasoning: model.reasoning,
            vision: model.vision,
            max_output: Some(model.output as u32),
            reasoning_effort: Some(model.effort),
            temperature: model.temperature,
        }
    }

    fn from_preset(preset: Preset) -> Result<Self> {
        let record = preset.record.ok_or(Error::Invalid)?;
        if !preset.token_budget {
            return Err(Error::Invalid);
        }
        Ok(Self {
            id: record.id,
            model: preset.name,
            display_name: record.display_name,
            context: i32::try_from(preset.window).map_err(|_| Error::Invalid)?,
            output: i32::try_from(preset.max_output.ok_or(Error::Invalid)?)
                .map_err(|_| Error::Invalid)?,
            vision: preset.vision,
            reasoning: preset.reasoning,
            tools: preset.tools,
            effort: preset.reasoning_effort.ok_or(Error::Invalid)?,
            temperature: preset.temperature,
        })
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct ProviderInput {
    service: String,
    revision: i64,
    provider: ProviderBrand,
    address: String,
    credential: String,
    list_auth: EditorAuth,
}

impl ProviderInput {
    fn connection(self, discovery: bool) -> Result<Connection> {
        let endpoint = self.provider.endpoint(&self.address);
        if !endpoint.valid {
            return Err(Error::Invalid);
        }
        let connection = Connection {
            service: self.service,
            revision: self.revision,
            protocol: self.provider.protocol(),
            address: endpoint.address,
            credential: self.credential.trim().to_owned(),
            proxy: None,
            auth: if discovery && matches!(self.list_auth, EditorAuth::Bearer) {
                Auth::Bearer
            } else {
                Auth::Native
            },
        };
        connection.check()?;
        Ok(connection)
    }
}

#[derive(Serialize)]
struct RestoredProvider {
    address: String,
    credential: String,
    models: Vec<ModelForm>,
}

#[derive(Serialize)]
struct ModelIdentity {
    model: String,
    duplicate: bool,
    valid: bool,
}

#[derive(Deserialize)]
#[serde(tag = "op", rename_all = "snake_case", deny_unknown_fields)]
enum ProviderEdit {
    Endpoint {
        provider: ProviderBrand,
        address: String,
    },
    Identity {
        model: String,
        existing: Vec<String>,
    },
    Suggested {
        id: String,
        model: String,
        vision: bool,
        reasoning: bool,
        tools: bool,
        effort: ReasoningEffort,
    },
    Model {
        form: ModelForm,
        context: String,
        output: String,
        temperature: String,
    },
    Discovery {
        input: ProviderInput,
    },
    Save {
        home: String,
        input: ProviderInput,
        models: Vec<ModelForm>,
    },
    Restore {
        provider: ProviderBrand,
        service: Service,
        connection: Connection,
    },
}

fn edit(request: ProviderEdit) -> Bridge<Vec<u8>> {
    use ProviderEdit::*;
    fn encode(value: impl Serialize) -> Bridge<Vec<u8>> {
        serde_json::to_vec(&value).map_err(|_| Code::Storage)
    }
    match request {
        Endpoint { provider, address } => encode(provider.endpoint(&address)),
        Identity { model, existing } => {
            let model = model.trim();
            let duplicate = existing.iter().any(|value| value == model);
            encode(ModelIdentity {
                model: model.into(),
                duplicate,
                valid: !model.is_empty() && !duplicate,
            })
        }
        Suggested {
            id,
            model,
            vision,
            reasoning,
            tools,
            effort,
        } => encode(ModelForm {
            id,
            display_name: model.clone(),
            model,
            context: ModelForm::DEFAULT_CONTEXT,
            output: ModelForm::DEFAULT_OUTPUT,
            vision,
            reasoning,
            tools,
            effort,
            temperature: None,
        }),
        Model {
            mut form,
            context,
            output,
            temperature,
        } => {
            let temperature = temperature.trim();
            form.temperature = if temperature.is_empty() {
                None
            } else {
                let value = temperature.parse::<f64>().map_err(|_| Code::Invalid)?;
                Some(
                    serde_json::from_value(serde_json::Value::from(value))
                        .map_err(|_| Code::Invalid)?,
                )
            };
            let number = |text: &str, default: i32| {
                if text.is_empty() {
                    Ok(default)
                } else {
                    text.parse::<i32>().map_err(|_| Code::Invalid)
                }
            };
            form.context = number(&context, ModelForm::DEFAULT_CONTEXT)?;
            form.output = number(&output, ModelForm::DEFAULT_OUTPUT)?;
            form = form.normalize();
            if !form.reasoning {
                form.effort = ReasoningEffort::Off;
            }
            let alias = form.display_name.trim();
            form.display_name = if alias.is_empty() {
                form.model.clone()
            } else {
                alias.into()
            };
            encode(form)
        }
        Discovery { input } => encode(input.connection(true).map_err(Code::from)?),
        Save {
            home,
            input,
            models,
        } => {
            let connection = input.connection(false).map_err(Code::from)?;
            encode(Setting {
                home,
                service: connection.service,
                revision: connection.revision,
                models: models.into_iter().map(ModelForm::into_preset).collect(),
                protocol: connection.protocol,
                address: connection.address,
                credential: connection.credential,
                proxy: connection.proxy,
                auth: connection.auth,
            })
        }
        Restore {
            provider,
            service,
            connection,
        } => {
            if connection.service != service.id
                || connection.revision != service.revision
                || connection.protocol != provider.protocol()
            {
                return Err(Code::Invalid);
            }
            let models = service
                .models
                .into_iter()
                .map(ModelForm::from_preset)
                .collect::<Result<Vec<_>>>()
                .map_err(Code::from)?;
            encode(RestoredProvider {
                address: connection.address,
                credential: connection.credential,
                models,
            })
        }
    }
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_henry_dalapp_mobile_NativeBinding_providerEdit(
    env: JNIEnv,
    _class: JClass,
    request: JByteArray,
) -> jbyteArray {
    call(env, ptr::null_mut(), |env| {
        if !(1..=1 << 20).contains(&length(env, &request)?) {
            return Err(Code::Invalid);
        }
        let mut bytes = env.convert_byte_array(request).map_err(|_| Code::Invalid)?;
        let command = serde_json::from_slice(&bytes);
        bytes.fill(0);
        let mut reply = edit(command.map_err(|_| Code::Invalid)?)?;
        let result = output(env, &reply);
        reply.fill(0);
        result
    })
}
