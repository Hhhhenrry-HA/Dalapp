//! Stage one of a real two-binary removal exercise. Only synthetic data and
//! intentionally disposable, local test credentials are passed to the verifier.
use dalapp_kernel::{
    Credential, Error, Home, Phase, Result,
    chat::{Preset, Runtime, Service},
};
use dalapp_probe::{forwarding::Inbox, gemini::Gemini};
use serde_json::{Value, json};
use std::{
    env,
    fs::OpenOptions,
    io::{Cursor, Write},
    path::PathBuf,
};

fn main() -> Result<()> {
    let root = PathBuf::from(env::args_os().nth(1).ok_or(Error::Missing)?);
    let key = Credential::issue()?;
    let h = Home::create(&root.join("exercise"), &key)?;
    let t = h.add_assistant(&key, "local", &[], "source")?;
    let name = "gemini-2.5-flash";
    h.register_service(
        &key,
        &Service {
            id: "old".into(),
            revision: 1,
            models: vec![Preset {
                name: name.into(),
                window: 8192,
                reserve: 1024,
                tools: false,
                reasoning: false,
                ..Preset::default()
            }],
        },
    )?;
    h.select_model(&key, &t, 0, "old", name)?;
    let entry = Inbox::enroll(&h, &key, &t)?;
    assert!(matches!(
        entry.post(&h, br#"{"request":"f","text":"q","target":"other"}"#),
        Err(Error::Invalid)
    ));
    for _ in 0..2 {
        entry.post(&h, br#"{"request":"f","text":"q"}"#)?;
    }
    let origin = entry.revoke(&h, &key)?;
    let run = h.lookup(&key, origin.id, "f")?;
    let adapter = Gemini::new(|_, req| {
        assert_eq!(req.model, name);
        let body: Value = serde_json::from_slice(req.body).map_err(|_| Error::Invalid)?;
        assert_eq!(
            body["contents"],
            json!([{"role":"user","parts":[{"text":"q"}]}])
        );
        let frame = json!({"responseId":"provider-1","candidates":[{"index":0,"content":{"role":"model","parts":[{"text":"a"}]},"finishReason":"STOP"}]});
        Ok(Cursor::new(format!("data: {frame}\n\n").into_bytes()))
    });
    assert_eq!(
        h.converse(run, &Runtime::new("old", &adapter))?,
        Phase::Answered
    );
    h.retire_service(&key, "old", 1)?;
    let mut f = OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(root.join("test-only"))?;
    f.write_all(key.key_bytes())?;
    f.write_all(origin.credential.key_bytes())?;
    f.write_all(&origin.id.to_le_bytes())?;
    serde_json::to_writer(f, &t).map_err(|_| Error::Storage)?;
    Ok(())
}
