use super::super::peers;
use super::*;
use dalapp_resident::{
    ContactRow, Intent,
    desktop_link::{JobCall, JobKey, SshEndpoint},
    management::FamilyJobCall,
};

#[derive(Serialize)]
struct JobFrame<'a> {
    home: &'a str,
    secret: &'a str,
    generation: &'a str,
    #[serde(flatten)]
    call: JobCall,
}

fn value(body: impl Serialize) -> Result<Value> {
    serde_json::to_value(body).map_err(|_| Error::Content)
}

pub(super) fn manage(
    s: &mut Settings<'_, '_, '_>,
    device: &mut Device,
    generation: &str,
    input: PcJob,
    cancel: &dyn Fn() -> bool,
) -> Result<Value> {
    let call = |s: &mut Settings<'_, '_, '_>, device: &mut Device, call: JobCall| {
        let frame = value(JobFrame {
            home: &device.grant.home,
            secret: &device.grant.secret,
            generation,
            call,
        })?;
        device.route(s, &frame, cancel)
    };
    let source = match &input {
        PcJob::List => return call(s, device, JobCall::JobLinks(())),
        PcJob::Contacts { source } | PcJob::Remove { source, .. } | PcJob::Link { source, .. } => {
            source
        }
    };
    let account = s.account(&source.account, &source.pin)?.clone();
    let home = &account.management.as_ref().ok_or(Error::Denied)?.home;
    if *home != source.server {
        return Err(Error::Stale);
    }
    if !hex(home, 32) {
        return Err(Error::Denied);
    }
    let manager = |s: &mut Settings<'_, '_, '_>, method: Method, body: Value| {
        relay::manager(s, &account, method, body, cancel)
    };
    let family = |s: &mut Settings<'_, '_, '_>, body: FamilyJobCall<'_>| {
        manager(s, Method::Family, value(body)?)
    };
    if matches!(input, PcJob::Contacts { .. }) {
        const PAGE: usize = 40;
        let mut people = Vec::new();
        let mut after = String::new();
        loop {
            let contacts = Intent::Contacts {
                after: Some(after),
                limit: PAGE,
            };
            let (mut reply, _) = manager(s, Method::Request, value(contacts)?)?;
            if reply["status"] != "ok" {
                return Ok(reply);
            }
            let batch: Vec<ContactRow> =
                serde_json::from_value(reply["value"].take()).map_err(|_| Error::Content)?;
            let next = batch
                .get(PAGE - 1)
                .map(|row| row.contact.target.assistant.clone());
            people.extend(batch);
            let Some(next) = next else { break };
            after = next;
        }
        return Ok(ok(value(people)?));
    }
    if let PcJob::Remove { id, .. } = input {
        if !hex(&id, 32) {
            return Err(Error::Invalid);
        }
        let (reply, _) = family(s, FamilyJobCall::Remove { id: &id })?;
        if reply["status"] != "ok" {
            return Ok(reply);
        }
        return call(s, device, JobCall::JobRemove { id });
    }
    let PcJob::Link {
        name,
        sender,
        target,
        title,
        ..
    } = input
    else {
        return Err(Error::Invalid);
    };
    if target.home != *home {
        return Err(Error::Invalid);
    }
    if !account.member_login() {
        return Ok(fail("MEMBER_LOGIN_REQUIRED"));
    }
    let id = peers::id()?;
    let mut proof = call(s, device, JobCall::JobKey { id: id.clone() })?;
    if proof["status"] != "ok" {
        return Ok(proof);
    }
    let proof: JobKey =
        serde_json::from_value(proof["value"].take()).map_err(|_| Error::Content)?;
    if proof.id != id {
        return Err(Error::Stale);
    }
    let guest = FamilyJobCall::Link {
        id: &id,
        target,
        name,
        key: proof.key,
        send: false,
    };
    let (reply, server_key) = family(s, guest)?;
    if reply["status"] != "ok" {
        return Ok(reply);
    }
    let endpoint = SshEndpoint {
        host: account.host.trim_matches(['[', ']']).into(),
        port: account.port,
        user: account.user.clone(),
        server: home.clone(),
        key: server_key,
    };
    let result = call(
        s,
        device,
        JobCall::JobAdd {
            id: id.clone(),
            sender,
            title,
            endpoint,
        },
    )?;
    if result["status"] != "ok" {
        let (undo, _) = family(s, FamilyJobCall::Remove { id: &id })?;
        if undo["status"] != "ok" {
            return Ok(undo);
        }
    }
    Ok(result)
}
