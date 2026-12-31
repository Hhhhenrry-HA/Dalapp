//! Only the OS bridge can unseal the old key and stage a new secret slot.
use super::{Connection, Error, Report, Result};
use crate::{
    Credential, Home,
    chat::{ModelRecord, Preset, Service},
};
use rusqlite::params;

pub type Stage<'a> = dyn FnMut(&str, &[u8], Vec<Preset>) -> Result<Service> + 'a;

pub(super) fn profiles(
    old: &Connection,
    home: &Home,
    owner: &Credential,
    stage: &mut Stage<'_>,
    r: &mut Report,
) -> Result<()> {
    let mut stmt = old.prepare(
        "SELECT id,name,provider,baseUrl,apiKey,modelListAuth,updatedAt FROM provider_profiles",
    )?;
    let mut rows = stmt.query([])?;
    let mut models = old.prepare(
        "SELECT id,modelId,displayName,contextLength,maxOutputTokens,
        supportsVision,supportsReasoning,supportsTools,reasoningLevel,temperature
        FROM provider_models WHERE profileId=? ORDER BY sortOrder,id",
    )?;
    while let Some(row) = rows.next()? {
        let id: String = row.get(0)?;
        let mut presets = Vec::new();
        let mut items = models.query([&id])?;
        while let Some(item) = items.next()? {
            let limit = item.get::<_, u32>(4)?.max(256);
            presets.push(Preset {
                name: item.get::<_, String>(1)?.trim().into(),
                record: Some(ModelRecord {
                    id: item.get(0)?,
                    display_name: item.get(2)?,
                }),
                token_budget: true,
                window: item.get::<_, u32>(3)?.max(4096) as usize,
                reserve: limit as usize,
                max_output: Some(limit),
                vision: item.get(5)?,
                reasoning: item.get(6)?,
                tools: item.get(7)?,
                reasoning_effort: Some(
                    serde_json::from_value(item.get::<_, String>(8)?.to_lowercase().into())
                        .map_err(|_| Error::Content)?,
                ),
                temperature: serde_json::from_value(serde_json::json!(
                    item.get::<_, Option<f64>>(9)?
                ))
                .map_err(|_| Error::Content)?,
            });
        }
        if presets.is_empty() {
            r.services_to_authorize += 1;
            continue;
        }
        let metadata = serde_json::json!({"id":id,"name":row.get::<_,String>(1)?,"provider":row.get::<_,String>(2)?,
            "baseUrl":row.get::<_,String>(3)?,"apiKey":row.get::<_,String>(4)?,"modelListAuth":row.get::<_,String>(5)?,
            "updatedAt":row.get::<_,i64>(6)?});
        let service = stage(&id, metadata.to_string().as_bytes(), presets)?;
        if service.id != id || service.revision != 1 {
            return Err(Error::Conflict);
        }
        home.register_service(owner, &service)?;
    }
    Ok(())
}

pub(super) fn select(db: &Connection, id: &str, model: Option<String>) -> Result<()> {
    if let Some(model) = model {
        db.execute("INSERT INTO chat_selection(assistant,revision,service,model)
            SELECT ?1,1,s.id,json_extract(p.value,'$.name') FROM chat_services s,json_each(s.presets) p
            WHERE json_extract(p.value,'$.record.id')=?2",params![id,model])?;
    }
    Ok(())
}
