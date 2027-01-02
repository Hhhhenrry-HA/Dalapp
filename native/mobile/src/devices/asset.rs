//! Read only the APK's verified ELF bytes. The entry is selected by Rust, never by a tool argument.
use super::Pipe;
use dalapp_kernel::{Error, Result};
use jni::{
    JNIEnv,
    objects::{JObject, JValue},
};
use serde::Deserialize;
use serde_json::Value;
use std::time::{Duration, Instant};

#[derive(Clone, Copy, PartialEq, Eq)]
pub(super) enum Entry {
    Phone,
    Tool,
}

#[derive(Deserialize)]
struct Artifact {
    size: u64,
    sha256: String,
}

pub(super) struct Catalog {
    manifest: String,
    pin: String,
    amd64: Artifact,
    arm64: Artifact,
}

impl Catalog {
    pub(super) fn open(env: &mut JNIEnv, vault: &JObject) -> Result<Self> {
        let data = env.with_local_frame(4, |env| -> jni::errors::Result<_> {
            let bytes = env.call_method(vault, "catalog", "()[B", &[])?.l()?;
            env.convert_byte_array(jni::objects::JByteArray::from(bytes))
        });
        if env.exception_check().unwrap_or(true) {
            let _ = env.exception_clear();
            return Err(Error::Content);
        }
        let manifest =
            String::from_utf8(data.map_err(|_| Error::Content)?).map_err(|_| Error::Content)?;
        let pin = crate::fingerprint(&manifest);
        let fields: Value = serde_json::from_str(&manifest).map_err(|_| Error::Content)?;
        let target = |name: &str| -> Result<Artifact> {
            let item = &fields["targets"][name];
            let entry: Artifact =
                serde_json::from_value(item.clone()).map_err(|_| Error::Content)?;
            if item["file"] != format!("dalapp-host-linux-{name}")
                || !(1..=128 << 20).contains(&entry.size)
                || entry.sha256.len() != 64
                || !entry.sha256.bytes().all(|b| b.is_ascii_hexdigit())
            {
                return Err(Error::Content);
            }
            Ok(entry)
        };
        Ok(Self {
            manifest,
            pin,
            amd64: target("amd64")?,
            arm64: target("arm64")?,
        })
    }

    pub(super) fn command(&self, entry: Entry) -> Result<String> {
        let script = include_str!("host-bootstrap.sh")
            .replace("\r\n", "\n")
            .replace("@AMD_SIZE@", &self.amd64.size.to_string())
            .replace("@AMD_SHA@", &self.amd64.sha256)
            .replace("@ARM_SIZE@", &self.arm64.size.to_string())
            .replace("@ARM_SHA@", &self.arm64.sha256)
            .replace("@MANIFEST@", &self.pin)
            .replace(
                "@ENTRY@",
                match entry {
                    Entry::Phone => "phone",
                    Entry::Tool => "ssh-tool",
                },
            );
        Ok(format!("/bin/sh -c '{}'", script.replace('\'', "'\\''")))
    }

    pub(super) fn prepare(
        &self,
        env: &mut JNIEnv,
        vault: &JObject,
        entry: Entry,
        pipe: &mut Pipe,
        greeting: &[u8],
        cancel: &dyn Fn() -> bool,
    ) -> Result<()> {
        let expected = format!("dalapp {}\n", self.pin);
        let arch = match greeting {
            b"platform\n" => return Err(Error::Invalid),
            b"upload amd64\n" => Some("amd64"),
            b"upload arm64\n" => Some("arm64"),
            line if line == expected.as_bytes() => None,
            _ => return Err(Error::Denied),
        };
        if let Some(target) = arch {
            transfer(env, vault, target, pipe, cancel)?;
            if pipe.line(cancel)? != expected.as_bytes() {
                return Err(Error::Denied);
            }
        }
        if cancel() {
            return Err(Error::Stale);
        }
        if entry == Entry::Phone {
            pipe.write(self.manifest.as_bytes())?;
        }
        Ok(())
    }
}

fn transfer(
    env: &mut JNIEnv,
    vault: &JObject,
    arch: &str,
    pipe: &Pipe,
    cancel: &dyn Fn() -> bool,
) -> Result<()> {
    let opened = env.with_local_frame(4, |env| -> jni::errors::Result<_> {
        let target = env.new_string(arch)?;
        let stream = env
            .call_method(
                vault,
                "linuxAsset",
                "(Ljava/lang/String;)Ljava/io/InputStream;",
                &[JValue::Object(&target)],
            )?
            .l()?;
        env.new_global_ref(stream)
    });
    if env.exception_check().unwrap_or(true) {
        let _ = env.exception_clear();
        return Err(Error::Content);
    }
    let stream = opened.map_err(|_| Error::Content)?;
    let result = (|| {
        let bytes = env.new_byte_array(64 * 1024).map_err(|_| Error::Storage)?;
        let deadline = Instant::now() + Duration::from_secs(540);
        loop {
            if cancel() || pipe.retired() || Instant::now() >= deadline {
                return Err(Error::Stale);
            }
            let n = env
                .call_method(stream.as_obj(), "read", "([B)I", &[JValue::Object(&bytes)])
                .and_then(|v| v.i())
                .map_err(|_| Error::Content)?;
            if n == -1 {
                return Ok(());
            }
            let block = env.convert_byte_array(&bytes).map_err(|_| Error::Content)?;
            pipe.write(block.get(..n as usize).ok_or(Error::Content)?)?;
        }
    })();
    if env.exception_check().unwrap_or(true) {
        let _ = env.exception_clear();
    }
    let closed = env.call_method(stream.as_obj(), "close", "()V", &[]);
    if env.exception_check().unwrap_or(true) {
        let _ = env.exception_clear();
        return Err(Error::Content);
    }
    closed.map_err(|_| Error::Content)?;
    result
}
