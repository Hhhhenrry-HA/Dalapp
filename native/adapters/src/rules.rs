//! Cross-provider protocol rules: model family detection, reasoning mode/effort
//! projection, and output-limit clamping without inflating user-selected caps.
use dalapp_kernel::chat::{Message, ReasoningEffort, Settings};

/// In-turn compaction can replace the final tool batch with a continuation
/// note. It is data for the pending question, never a request by itself.
pub(crate) fn has_input(messages: &[Message]) -> bool {
    match messages.split_last() {
        Some((Message::User(_) | Message::Image { .. } | Message::Tool { .. }, _)) => true,
        Some((Message::Summary(_), previous)) => {
            matches!(previous.last(), Some(Message::User(_)))
        }
        _ => false,
    }
}

pub const ANTHROPIC_MIN_BUDGET: u32 = 1024;
pub const ANTHROPIC_DEFAULT_MAX_TOKENS: u32 = 4096;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ModelFamily {
    DeepSeek,
    Kimi,
    Gemini,
    Claude,
    OpenAi,
    Other,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ReasoningMode {
    Inherit,
    Off,
    On(ReasoningEffort),
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum AnthropicThinking {
    Adaptive,
    Manual,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ClaudeThinkingOff {
    Disabled,
    BetweenTools,
    Unsupported,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ClaudeModel {
    pub tier: Option<&'static str>,
    pub version: Option<(u8, u8)>,
}

fn normalize_model(model_id: &str) -> String {
    let tail = model_id
        .rsplit('/')
        .next()
        .unwrap_or(model_id)
        .trim()
        .to_ascii_lowercase();
    let mut out = String::with_capacity(tail.len());
    let mut dash = false;
    for ch in tail.chars() {
        if matches!(ch, '.' | '_') || ch.is_whitespace() {
            if !dash {
                out.push('-');
                dash = true;
            }
        } else {
            dash = ch == '-';
            out.push(ch);
        }
    }
    out
}

fn has_openai_prefix(normalized: &str) -> bool {
    for part in normalized.split('-') {
        if let Some(rest) = part.strip_prefix("gpt")
            && (rest.is_empty() || rest.starts_with(|c: char| c.is_ascii_digit()))
        {
            return true;
        }
        if let Some(rest) = part.strip_prefix('o')
            && !rest.is_empty()
            && rest.bytes().all(|b| b.is_ascii_digit())
        {
            return true;
        }
    }
    false
}

impl ModelFamily {
    pub fn resolve(model_id: &str) -> Self {
        let name = normalize_model(model_id);
        if dalapp_kernel::chat::is_deepseek(model_id) {
            Self::DeepSeek
        } else if name.contains("kimi") || name.contains("moonshot") {
            Self::Kimi
        } else if name.contains("gemini") {
            Self::Gemini
        } else if name.contains("claude") {
            Self::Claude
        } else if has_openai_prefix(&name) {
            Self::OpenAi
        } else {
            Self::Other
        }
    }
}

/// Initial editor suggestions only. Saved presets, including switches the
/// owner turned off, never pass through this path on load or generation.
#[derive(serde::Serialize)]
pub struct ModelSuggestion<'a> {
    name: &'a str,
    vision: bool,
    tools: bool,
    reasoning: bool,
    reasoning_effort: ReasoningEffort,
}

pub fn suggest(model_id: &str) -> ModelSuggestion<'_> {
    let name = model_id.trim();
    let family = ModelFamily::resolve(name);
    let normalized = normalize_model(name);
    let word = |token: &str| {
        normalized.match_indices(token).any(|(at, _)| {
            !normalized[..at].ends_with(char::is_alphanumeric)
                && !normalized[at + token.len()..].starts_with(char::is_alphanumeric)
        })
    };
    let supported = match family {
        ModelFamily::Gemini => word("gemini-4") || word("gemini4"),
        ModelFamily::OpenAi => word("gpt-6") || word("gpt6"),
        ModelFamily::Claude => ClaudeModel::parse(name).is_some_and(|m| m.at_least(4, 5)),
        ModelFamily::DeepSeek => ["deepseek-", "deepseek"].iter().any(|prefix| {
            ["4", "v4", "flash"]
                .iter()
                .any(|tag| word(&format!("{prefix}{tag}")))
        }),
        ModelFamily::Kimi | ModelFamily::Other => false,
    };
    ModelSuggestion {
        name,
        vision: supported && (family != ModelFamily::DeepSeek || word("flash")),
        reasoning: supported,
        tools: supported,
        reasoning_effort: if supported {
            ReasoningEffort::Auto
        } else {
            ReasoningEffort::Off
        },
    }
}

fn parse_two_digit(token: &str) -> Option<u8> {
    if (1..=2).contains(&token.len()) && token.bytes().all(|b| b.is_ascii_digit()) {
        token.parse().ok()
    } else {
        None
    }
}

fn claude_tier(token: &str) -> Option<&'static str> {
    match token {
        "opus" => Some("opus"),
        "sonnet" => Some("sonnet"),
        "haiku" => Some("haiku"),
        "fable" => Some("fable"),
        "mythos" => Some("mythos"),
        _ => None,
    }
}

impl ClaudeModel {
    pub fn at_least(self, major: u8, minor: u8) -> bool {
        self.version.is_some_and(|v| v >= (major, minor))
    }

    pub fn parse(model: &str) -> Option<Self> {
        if ModelFamily::resolve(model) != ModelFamily::Claude {
            return None;
        }
        let norm = normalize_model(model);
        let tokens: Vec<&str> = norm.split('-').filter(|t| !t.is_empty()).collect();
        let pos = tokens.iter().position(|t| t.starts_with("claude"))?;
        let head = tokens[pos];
        let rest = &tokens[pos + 1..];
        // claude4 / claude4-5-sonnet
        if let Some(suffix) = head.strip_prefix("claude")
            && let Some(major) = parse_two_digit(suffix)
        {
            let (minor, after) = match rest.first().and_then(|t| parse_two_digit(t)) {
                Some(m) => (m, &rest[1..]),
                None => (0, rest),
            };
            let tier = after.first().and_then(|t| claude_tier(t));
            return Some(Self {
                tier,
                version: Some((major, minor)),
            });
        }
        // claude-<tier>-<major>[-<minor>]
        if let Some(tier) = rest.first().and_then(|t| claude_tier(t)) {
            if let Some(major) = rest.get(1).and_then(|t| parse_two_digit(t)) {
                let minor = rest.get(2).and_then(|t| parse_two_digit(t)).unwrap_or(0);
                return Some(Self {
                    tier: Some(tier),
                    version: Some((major, minor)),
                });
            }
            return Some(Self {
                tier: Some(tier),
                version: None,
            });
        }
        // claude-<major>[-<minor>][-<tier>]
        if let Some(major) = rest.first().and_then(|t| parse_two_digit(t)) {
            let (minor, after) = match rest.get(1).and_then(|t| parse_two_digit(t)) {
                Some(m) => (m, &rest[2..]),
                None => (0, &rest[1..]),
            };
            let tier = after.first().and_then(|t| claude_tier(t));
            return Some(Self {
                tier,
                version: Some((major, minor)),
            });
        }
        Some(Self {
            tier: None,
            version: None,
        })
    }
}

pub fn reasoning_mode(settings: &Settings) -> ReasoningMode {
    match settings.reasoning_effort {
        None | Some(ReasoningEffort::Auto) => ReasoningMode::Inherit,
        Some(ReasoningEffort::Off) => {
            if settings.reasoning {
                ReasoningMode::Off
            } else {
                ReasoningMode::Inherit
            }
        }
        Some(level) => ReasoningMode::On(level),
    }
}

pub fn effort(level: ReasoningEffort, supported: &[&'static str]) -> &'static str {
    let wanted: &[&str] = match level {
        ReasoningEffort::Low => &["low"],
        ReasoningEffort::Medium => &["medium", "high"],
        ReasoningEffort::High => &["high"],
        ReasoningEffort::Xhigh => &["xhigh", "max", "high"],
        ReasoningEffort::Off | ReasoningEffort::Auto => &["medium"],
    };
    wanted
        .iter()
        .find_map(|w| supported.iter().copied().find(|s| s == w))
        .unwrap_or_else(|| *supported.last().expect("non-empty supported efforts"))
}

pub const OPENAI_EFFORTS: &[&str] = &["low", "medium", "high", "xhigh", "max"];
const THREE_STEP_EFFORTS: &[&str] = &["low", "high", "max"];
const GEMINI_EFFORTS: &[&str] = &["minimal", "low", "medium", "high", "xhigh"];
const DEFAULT_EFFORTS: &[&str] = &["low", "medium", "high"];

pub fn openai_compatible_efforts(family: ModelFamily) -> &'static [&'static str] {
    match family {
        ModelFamily::OpenAi | ModelFamily::Claude => OPENAI_EFFORTS,
        ModelFamily::DeepSeek | ModelFamily::Kimi => THREE_STEP_EFFORTS,
        ModelFamily::Gemini => GEMINI_EFFORTS,
        ModelFamily::Other => DEFAULT_EFFORTS,
    }
}

pub fn uses_max_completion_tokens(family: ModelFamily) -> bool {
    family == ModelFamily::OpenAi
}

pub fn omit_temperature_openai_chat(
    family: ModelFamily,
    mode: ReasoningMode,
    reasoning: bool,
) -> bool {
    matches!(mode, ReasoningMode::On(_)) || (family == ModelFamily::OpenAi && reasoning)
}

pub fn omit_temperature_responses(mode: ReasoningMode, reasoning: bool) -> bool {
    matches!(mode, ReasoningMode::On(_)) || reasoning
}

pub fn claude_efforts(model: &str) -> &'static [&'static str] {
    let Some(parsed) = ClaudeModel::parse(model) else {
        return DEFAULT_EFFORTS;
    };
    if parsed.tier == Some("mythos") && parsed.version.is_none() {
        return &["low", "medium", "high", "max"];
    }
    if parsed.version.is_none() || parsed.at_least(4, 7) {
        OPENAI_EFFORTS
    } else if parsed.at_least(4, 6) {
        &["low", "medium", "high", "max"]
    } else {
        DEFAULT_EFFORTS
    }
}

pub fn anthropic_thinking(model: &str) -> AnthropicThinking {
    match ClaudeModel::parse(model) {
        Some(parsed) if parsed.version.is_none() || parsed.at_least(4, 6) => {
            AnthropicThinking::Adaptive
        }
        _ => AnthropicThinking::Manual,
    }
}

pub fn claude_thinking_off(model: &str) -> ClaudeThinkingOff {
    let Some(parsed) = ClaudeModel::parse(model) else {
        return ClaudeThinkingOff::Disabled;
    };
    match (parsed.tier, parsed.version) {
        (Some("fable" | "mythos"), _) => ClaudeThinkingOff::Unsupported,
        (Some("opus"), Some((5, 5))) => ClaudeThinkingOff::Unsupported,
        (Some("sonnet"), Some((5, 5))) => ClaudeThinkingOff::BetweenTools,
        _ => ClaudeThinkingOff::Disabled,
    }
}

pub fn anthropic_accepts_temperature(model: &str, mode: ReasoningMode) -> bool {
    if matches!(mode, ReasoningMode::On(_)) {
        return false;
    }
    match ClaudeModel::parse(model) {
        None => true,
        Some(parsed) => parsed.version.is_some() && !parsed.at_least(4, 7),
    }
}

pub fn anthropic_budget(level: ReasoningEffort) -> u32 {
    match level {
        ReasoningEffort::Low => 2_048,
        ReasoningEffort::Medium => 6_144,
        ReasoningEffort::High => 12_288,
        ReasoningEffort::Xhigh => 24_576,
        ReasoningEffort::Off | ReasoningEffort::Auto => ANTHROPIC_MIN_BUDGET,
    }
}

/// Effective wire `(max_tokens, budget_tokens)` for manual Anthropic thinking.
/// Respects user's chosen `max_output` without inflating it above what they set;
/// only bumps below Anthropic's hard protocol floor (`<= 1024`).
pub fn anthropic_manual_limits(max_output: Option<u32>, level: ReasoningEffort) -> (u32, u32) {
    let raw = max_output.unwrap_or(ANTHROPIC_DEFAULT_MAX_TOKENS);
    let max_tokens = if raw <= ANTHROPIC_MIN_BUDGET {
        2 * ANTHROPIC_MIN_BUDGET
    } else {
        raw
    };
    let budget = anthropic_budget(level)
        .min(max_tokens - ANTHROPIC_MIN_BUDGET)
        .max(ANTHROPIC_MIN_BUDGET);
    (max_tokens, budget)
}
