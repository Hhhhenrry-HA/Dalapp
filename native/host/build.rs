//! All targets consume the same sealed static web artifact. Never execute code
//! supplied by a downloaded artifact as part of the host's build.
use serde_json::Value;
use sha2::{Digest, Sha256};
use std::{env, fmt::Write, fs, path::PathBuf};

fn digest(bytes: &[u8]) -> String {
    let mut hex = String::with_capacity(64);
    for byte in Sha256::digest(bytes) {
        write!(&mut hex, "{byte:02x}").unwrap();
    }
    hex
}
fn main() {
    let dist = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../web/dist");
    println!("cargo::rerun-if-changed={}", dist.display());
    let file = |name: &str| {
        let path = dist.join(name);
        fs::read_to_string(&path).unwrap_or_else(|e| {
            panic!("{}: {e}. Build web/ before the Rust hosts.", path.display())
        })
    };
    let manifest: Value = serde_json::from_str(&file("manifest.json")).expect("web manifest");
    let version = manifest["version"].as_str().expect("web version");
    let files = manifest["files"].as_object().expect("web asset hashes");
    let html = file("index.html");
    let template = html.replace(version, "@VERSION@");
    assert!(html.contains(&format!("content=\"{version}\"")));
    assert_eq!(
        digest(format!("{template}{}", manifest["files"]).as_bytes()),
        version,
        "mismatched web manifest"
    );
    for name in ["app.js", "desk.css", "generated/web.js"] {
        assert!(files.contains_key(name), "missing {name}");
    }
    let mut index =
        format!("const VERSION: &str = {version:?};\nconst FILES: &[(&str, &str, &str)] = &[\n");
    for (name, expected) in files {
        assert!(name.split('/').all(|part| {
            !part.is_empty()
                && !part.starts_with('.')
                && part
                    .bytes()
                    .all(|c| c.is_ascii_alphanumeric() || b"_-.".contains(&c))
        }));
        let kind = if name.ends_with(".js") {
            "text/javascript; charset=utf-8"
        } else {
            assert_eq!(name, "desk.css");
            "text/css; charset=utf-8"
        };
        let path = format!("{version}/{name}");
        assert_eq!(
            Some(digest(file(&path).as_bytes()).as_str()),
            expected.as_str(),
            "changed {name}"
        );
        writeln!(
            index,
            "({:?}, {kind:?}, include_str!(concat!(env!(\"CARGO_MANIFEST_DIR\"), {:?}))),",
            format!("/{path}"),
            format!("/../../web/dist/{path}")
        )
        .unwrap();
    }
    index.push_str("];\n");
    let output = PathBuf::from(env::var_os("OUT_DIR").unwrap()).join("web.rs");
    fs::write(output, index).unwrap();
}
