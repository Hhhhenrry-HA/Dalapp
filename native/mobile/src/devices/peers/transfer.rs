//! Only a selected file version or a released part crosses homes.
use super::*;
pub(super) fn copy(link: &mut Link<'_, '_, '_, '_>, data: &Value) -> Flow {
    let remote = data["remote"] == true;
    let src = &data["source"];
    let mut read = if src["entry"].is_object() {
        json!({"action":"workspace","space":src["space"],"operation":{"op":"export","entry":src["entry"]}})
    } else {
        json!({"action":"download","target":src["target"],"reply":src["reply"],"position":src["position"]})
    };
    let choice = link.call(
        !remote,
        json!({"action":"workspace","space":data["space"],
        "operation":{"op":"new","directory":data["directory"],"name":data["name"],"import":false}}),
    )?;
    let mut transfer = Value::Null;
    let mut offset = 0;
    loop {
        let (file, bytes) = if read["action"] == "workspace" {
            read["operation"]["offset"] = json!(offset);
            let mut page = link.call(remote, read.clone())?;
            (page["file"].take(), page["bytes"].take())
        } else {
            let pos = src["position"].as_u64().ok_or(Error::Invalid)? as usize;
            read["offset"] = json!(offset);
            (
                src["reply"]["parts"][pos]["file"].clone(),
                link.call(remote, read.clone())?,
            )
        };
        let n = bytes.as_array().ok_or(Error::Content)?.len();
        if transfer.is_null() {
            transfer =
                json!({"id":id()?,"choice":choice,"digest":file["digest"],"size":file["size"]});
        }
        if file["digest"] != transfer["digest"] || file["size"] != transfer["size"] {
            return Err(Error::Stale.into());
        }
        let result = link.call(
            !remote,
            json!({"action":"receive","block":{"transfer":transfer,"offset":offset,"bytes":bytes}}),
        )?;
        if result["file"].is_object() {
            if result["file"]["digest"] != transfer["digest"] {
                return Err(Error::Content.into());
            }
            return Ok(result["file"].clone());
        }
        offset += n;
        if n == 0 || result["offset"] != offset {
            return Err(Error::Content.into());
        }
    }
}
