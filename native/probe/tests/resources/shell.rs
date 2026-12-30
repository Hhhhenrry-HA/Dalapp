use super::*;
use serde_json::Value;
use std::sync::atomic::AtomicUsize;

struct Device<'a> {
    owner: &'a Credential,
    launches: AtomicUsize,
    reviews: AtomicUsize,
}
impl ResourceHost for Device<'_> {
    fn available(&self, item: &Item) -> bool {
        item.kind == Kind::Command
    }
    fn shell(&self, item: &Item) -> Option<&dyn RemoteShell> {
        self.available(item).then_some(self)
    }
    fn review(&self, view: &Review, _: &dyn Fn() -> bool) -> Result<Decision<'_>> {
        assert_eq!(view.call.name, "shell");
        assert_eq!(self.reviews.fetch_add(1, Ordering::SeqCst), 0);
        Ok(Decision::Approve(self.owner))
    }
}
impl RemoteShell for Device<'_> {
    fn exchange(&self, _: &Item, frame: &Value, control: &Control<'_>) -> Result<Value> {
        assert!(!control.cancelled());
        if frame["op"] == "shell" {
            assert_eq!(self.launches.fetch_add(1, Ordering::SeqCst), 0);
            return Ok(
                json!({"command_id":frame["command_id"],"state":"running","ok":true,"terminationConfirmed":false}),
            );
        }
        assert_eq!(frame["op"], "shell_output");
        assert_eq!(frame["offset"], 77);
        Err(Error::Unconfirmed)
    }
}

#[test]
fn a_lost_read_reaches_the_next_model_request_without_relaunch_or_owner_review() -> Result<()> {
    let (dir, lab) = fixture()?;
    config(&lab.home, &lab.owner, &lab.target, true)?;
    let host = Device {
        owner: &lab.owner,
        launches: AtomicUsize::new(0),
        reviews: AtomicUsize::new(0),
    };
    let r = Resources::new(&lab.home, &lab.owner, &host);
    let device = r.create(Kind::Command, Some(&lab.target), "device", "local")?;
    let other = r.create(Kind::Command, Some(&lab.target), "other", "other")?;
    let run = lab.direct(&lab.submit)?;
    let start = json!({"command":"sample","service":device.id});
    let model = Script(
        |request: &chat::Request| match request.messages.last().unwrap() {
            chat::Message::User(_) => vec![call("launch", "shell", start.clone())],
            chat::Message::Tool { id, value } if id == "launch" => {
                let page = |name: &str, account: &str| {
                    call(
                        name,
                        "shell_output",
                        json!({
                    "service":account,"command_id":value["command_id"],"offset":77}),
                    )
                };
                vec![page("wrong", &other.id), page("read", &device.id)]
            }
            chat::Message::Tool { id, value } if id == "read" => {
                assert_eq!(value["ok"], false);
                assert!(
                    matches!(&request.messages[request.messages.len()-2],chat::Message::Tool{id,value} if id=="wrong" && value["error"]=="not_found")
                );
                vec![call("duplicate", "shell", start.clone())]
            }
            chat::Message::Tool { id, value } if id == "duplicate" => {
                assert_eq!(value["error"], "command_pending");
                vec![]
            }
            _ => panic!("unexpected turn"),
        },
    );
    assert_eq!(
        lab.home.converse(
            run,
            &chat::Runtime::new("lab", &model)
                .retry_delays(&[])
                .with_tools(&r)
        )?,
        Phase::Answered
    );
    assert_eq!(host.launches.load(Ordering::SeqCst), 1);
    drop(r);
    drop(lab.home);
    let home = Home::open(&dir.path().join("a"), &lab.owner)?;
    let turns = home.timeline(&lab.owner, &lab.target, "", None, 1)?.turns;
    assert!(turns[0].lines.iter().any(|line|matches!(&line.message,chat::Message::Tool{id,value} if id=="read" && value["ok"]==false)));
    Ok(())
}
