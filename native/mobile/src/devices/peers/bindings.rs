//! Publish only individually confirmed services. Never return bindings
//! to Compose, a member login, or the synchronization ledger.
use super::*;
use crate::assembly::{enabled, load_bytes, slot_key};
use dalapp_kernel::resources::Kind;
use jni::objects::{JByteArray, JValue};

fn sources(link: &mut Link<'_, '_, '_, '_>) -> Flow<BTreeMap<String, Value>> {
    let catalog = link.call(false, json!({"action":"provider_catalog"}))?;
    let mut list = BTreeMap::new();
    for row in catalog["services"].as_array().ok_or(Error::Content)? {
        let name = field(row, "id")?;
        list.insert(
            format!("model:{name}"),
            json!({"name":name,"model":true,"revision":row["revision"]}),
        );
    }
    let s = &link.settings;
    for item in super::super::local(s.handle, s.home, |r| r.service_items())? {
        if item.owner.is_some()
            || !enabled(&item)
            || super::super::managed(&item)
            || !matches!(
                item.kind,
                Kind::Web | Kind::Retrieval | Kind::Mcp | Kind::Image | Kind::Audio | Kind::Video
            )
        {
            continue;
        }
        list.insert(
            format!("tool:{}", item.id),
            json!({"name":item.name,"id":item.id,"revision":item.revision,
            "kind":item.kind,"model":false}),
        );
    }
    Ok(list)
}

fn model(s: &mut Settings<'_, '_, '_>, key: &str) -> Result<Value> {
    let result = s.env.with_local_frame(4, |env| -> jni::errors::Result<_> {
        let slot = env.byte_array_from_slice(key.as_bytes())?;
        let value = env
            .call_method(s.vault, "modelSlot", "([B)[B", &[JValue::Object(&slot)])?
            .l()?;
        env.convert_byte_array(JByteArray::from(value))
    });
    if s.env.exception_check().unwrap_or(true) {
        let _ = s.env.exception_clear();
        return Err(Error::Storage);
    }
    serde_json::from_slice(&result.map_err(|_| Error::Storage)?).map_err(|_| Error::Storage)
}

fn publish(
    link: &mut Link<'_, '_, '_, '_>,
    key: &str,
    src: &Value,
    target: Value,
    old: &Value,
) -> Flow<()> {
    let revision = src["revision"].as_i64().ok_or(Error::Invalid)?;
    let name = field(src, "name")?;
    let mut item = json!({"source":src,"target":target});
    if src["model"] == true {
        let query = json!({"action":"service_definition","service":name});
        let local = link.call(false, query.clone())?;
        let remote = link.call(true, query)?;
        if local["revision"] != revision
            || if old.is_null() {
                !remote["definition"].is_null()
            } else {
                remote["revision"] != old["revision"] || remote["definition"].is_null()
            }
        {
            return Err(issue("CONFIG_CHANGED"));
        }
        let mut setting = model(link.settings, &slot_key(name, revision))?;
        if setting["revision"] != revision || setting["service"] != name {
            return Err(Error::Stale.into());
        }
        let next = remote["revision"]
            .as_i64()
            .and_then(|n| n.checked_add(1))
            .ok_or(Error::Invalid)?;
        setting["revision"] = json!(next);
        setting["models"] = local["definition"]["models"].clone();
        item["revision"] = json!(next);
        item["service"] = json!(name);
        commit(link, key, item, "configure-service", setting)
    } else {
        if target["home"] != link.grant().home {
            return Err(Error::Denied.into());
        }
        let s = &mut link.settings;
        let bytes = load_bytes(s.env, s.vault, &slot_key(field(src, "id")?, revision))?
            .ok_or(Error::Missing)?;
        let binding: Value = serde_json::from_slice(&bytes).map_err(|_| Error::Storage)?;
        if binding["kind"] != src["kind"]
            || binding["id"] != src["id"]
            || binding["revision"] != revision
        {
            return Err(Error::Stale.into());
        }
        let data = json!({"id":old["id"],"revision":old["revision"],"kind":src["kind"],"name":name,
            "owner":target,"grant":[target],"spec":binding["config"]});
        commit(link, key, item, "configure-resource", data)
    }
}

fn withdraw(link: &mut Link<'_, '_, '_, '_>, key: &str, item: &Value) -> Flow<()> {
    let (method, data) = if item["source"]["model"] == true {
        (
            "remove-service",
            json!({"service":item["service"],"revision":item["revision"]}),
        )
    } else {
        (
            "remove-resource",
            json!({"id":item["id"],"revision":item["revision"]}),
        )
    };
    commit(link, key, Value::Null, method, data)
}

pub(super) fn refresh(link: &mut Link<'_, '_, '_, '_>) -> Flow<usize> {
    recover(link)?;
    let saved = link.book().sync.services.clone();
    if saved.is_empty() {
        return Ok(0);
    }
    let active = sources(link)?;
    let mut changed = 0;
    for (key, old) in saved {
        match active.get(&key) {
            Some(src) if old["source"] == *src => continue,
            Some(src) => publish(link, &key, src, old["target"].clone(), &old)?,
            None => withdraw(link, &key, &old)?,
        }
        changed += 1;
    }
    Ok(changed)
}

pub(super) fn manage(link: &mut Link<'_, '_, '_, '_>, data: &Value) -> Flow {
    recover(link)?;
    let saved = link.book().sync.services.clone();
    if data["op"] == "sources" {
        return Ok(json!({"active":sources(link)?,"published":saved}));
    }
    let key = field(data, "key")?;
    if data["op"] == "withdraw" {
        let old = saved
            .get(key)
            .filter(|v| **v == data["seen"])
            .ok_or(Error::Stale)?;
        withdraw(link, key, old)?;
    } else {
        let active = sources(link)?;
        let src = active
            .get(key)
            .filter(|v| **v == data["seen"])
            .ok_or(Error::Stale)?;
        if saved.contains_key(key) {
            return Err(Error::Conflict.into());
        }
        publish(link, key, src, data["target"].clone(), &Value::Null)?;
    }
    Ok(Value::Null)
}

fn commit(
    link: &mut Link<'_, '_, '_, '_>,
    key: &str,
    item: Value,
    method: &str,
    input: Value,
) -> Flow<()> {
    let token = id()?;
    let pending = json!({"id":token,"key":key,"item":item});
    link.book().sync.pending = Some(pending.clone());
    link.save()?;
    let receipt = link.route(
        "binding",
        &json!({"id":token,"method":method,"input":input}),
        false,
    )?;
    finish(link, pending, receipt)
}

fn recover(link: &mut Link<'_, '_, '_, '_>) -> Flow<()> {
    if let Some(pending) = link.book().sync.pending.clone() {
        let receipt = link.route("binding", &json!({"id":pending["id"]}), true)?;
        if receipt.is_null() {
            link.book().sync.pending = None;
            link.save()?;
        } else {
            finish(link, pending, receipt)?;
        }
    }
    Ok(())
}

fn finish(link: &mut Link<'_, '_, '_, '_>, pending: Value, receipt: Value) -> Flow<()> {
    if receipt["id"] != pending["id"] {
        return Err(Error::Stale.into());
    }
    if let Some(code) = receipt["error"].as_str() {
        link.book().sync.pending = None;
        link.save()?;
        return Err(issue(code));
    }
    if receipt.get("result").is_none() {
        return Err(issue("CHECK_EDIT"));
    }
    let key = field(&pending, "key")?;
    let mut item = pending["item"].clone();
    let ledger = &mut link.book().sync;
    if item.is_null() {
        ledger.services.remove(key);
    } else {
        if item["source"]["model"] != true {
            item["id"] = receipt["result"]["id"].clone();
            item["revision"] = receipt["result"]["revision"].clone();
        }
        ledger.services.insert(key.into(), item);
    }
    ledger.pending = None;
    link.save()
}
