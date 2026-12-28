//! Stage two deliberately links neither optional module. The seed executable
//! must be built with the default feature set in the same private target folder.
use dalapp_kernel::{Error, Result};

#[cfg(any(feature = "gemini", feature = "forwarding"))]
fn main() -> Result<()> {
    Err(Error::Invalid)
}

#[cfg(not(any(feature = "gemini", feature = "forwarding")))]
fn main() -> Result<()> {
    use dalapp_kernel::{
        Credential, Home, Phase, Receipt, Submission, Target,
        chat::{Preset, Runtime, Service},
    };
    use dalapp_probe::openai::ChatCompletions;
    use serde_json::{Value, json};
    use std::{env, fs::File, io::Read, process::Command};
    let exe = env::current_exe()?;
    let root = tempfile::tempdir_in(exe.parent().ok_or(Error::Missing)?)?;
    let seed = exe.with_file_name(format!("seed{}", env::consts::EXE_SUFFIX));
    if !Command::new(seed).arg(root.path()).status()?.success() {
        return Err(Error::Storage);
    }
    let mut f = File::open(root.path().join("test-only"))?;
    let mut buf = [0; 32];
    f.read_exact(&mut buf)?;
    let owner = Credential::restore(buf);
    f.read_exact(&mut buf)?;
    let old = Credential::restore(buf);
    let mut id = [0; 8];
    f.read_exact(&mut id)?;
    let origin = i64::from_le_bytes(id);
    let t: Target = serde_json::from_reader(f).map_err(|_| Error::Content)?;
    let h = Home::open(&root.path().join("exercise"), &owner)?;
    h.rebuild_indexes(&owner)?;
    assert!(h.services(&owner)?.is_empty());
    let run = h.lookup(&owner, origin, "f")?;
    assert_eq!(
        h.status(&owner, run)?.model_receipt.as_deref(),
        Some("provider-1")
    );
    assert_eq!(h.history(&owner, &t, "", None, 20)?.records.len(), 1);
    let submit = Submission {
        target: t.clone(),
        request: "second".into(),
        text: "next".into(),
        base: None,
    };
    assert!(matches!(h.submit(&old, &submit), Err(Error::Denied)));
    assert!(matches!(h.status(&old, run), Err(Error::Denied)));
    assert!(matches!(h.submit(&owner, &submit), Err(Error::Missing)));
    h.register_service(
        &owner,
        &Service {
            id: "new".into(),
            revision: 1,
            models: vec![Preset {
                name: "b".into(),
                window: 8192,
                reserve: 1024,
                tools: false,
                reasoning: false,
                ..Preset::default()
            }],
        },
    )?;
    let (revision, selected) = h.model_selection(&owner, &t)?;
    assert!(selected.is_none());
    h.select_model(&owner, &t, revision, "new", "b")?;
    let Receipt::Admitted { run } = h.submit(&owner, &submit)? else {
        return Err(Error::Storage);
    };
    let adapter = ChatCompletions::new(|_, body| {
        let data: Value = serde_json::from_slice(body).map_err(|_| Error::Invalid)?;
        assert_eq!(
            data["messages"],
            json!([{"role":"user","content":"q"},{"role":"assistant","content":"a"},{"role":"user","content":"next"}])
        );
        Ok(b"data: {\"id\":\"provider-2\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"b\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n".as_slice())
    });
    assert_eq!(
        h.converse(run, &Runtime::new("new", &adapter))?,
        Phase::Answered
    );
    let records = h.history(&owner, &t, "", None, 20)?.records;
    assert_eq!(records.len(), 2);
    assert_eq!(records[0].answer.as_deref(), Some("b"));
    assert_eq!(records[1].origin, Some(origin));
    assert_eq!(records[1].answer.as_deref(), Some("a"));
    println!(
        "{}",
        json!({"removed":["gemini","forwarding"],"original_readable":true,"revoked":true,"answered":records.len()})
    );
    Ok(())
}
