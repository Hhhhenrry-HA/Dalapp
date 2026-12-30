//! Stateless wire protocols and local codecs. No endpoint, key, process or
//! user directory is inferred by these adapters. Platforms supply the I/O.
#![forbid(unsafe_code)]

pub mod anthropic;
pub mod discovery;
pub mod formats;
#[cfg(feature = "gemini")]
pub mod gemini;
pub mod image;
pub mod mcp;
pub mod media_gen;
pub mod openai;
pub mod rules;
pub mod search;
