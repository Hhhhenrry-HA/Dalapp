use super::{
    Files, delivery_name,
    package::{self, Kind, Manifest},
};
use crate::{Error, Result, chat};
use rusqlite::Connection;
use std::path::Path;

pub(super) const HISTORY: &str = "history.txt";
pub(super) const GUIDE_NAME: &str = "FORMAT.txt";

const GUIDE: &str = "Dalapp · 单个家的可读记录（UTF-8，明文）

先看 history.txt。每位助手的当前私聊按消息顺序排列，同名助手按编号区分。群公开记录、计划与委托等另列，不混入私聊。此目录不能用来登录或启动助手。

manifest.json 是结构化清单。source_home 是原家；captured_unix_seconds 是采集时间（UTC 秒）。这里只包含这一个家的记录，其他家需另行导出。files 中列出每个文件的字节数与 SHA-256。没有完整原件时不生成成功的导出。

records.tables 按表列出记录。仅 has_source=1 的助手有 source-<id>.txt 原稿；messages.seq 是原消息序号；run 关联 runs.id。runs.scope=0 表示私聊，1 表示其他入口；origin 与 request 只在本家相应范围内标识原意图。object 对应 delivery-<object>.txt，base_run 指向其采用的原版本。

chat_turns.root 标识原提问，chat_answers 以 run 关联当前答复。res_items 为记忆、技能和资源；res_files 的 project、path、revision 区分文件版本，bytes.file 指向原始字节；路径标签不作为本机路径。res_parts 按 position 列出交付内容。ch_posts 是群公开记录，ch_occurrences 是任务执行记录，ch_handoffs 是委托记录。

records.sequences 保留已用序号的高水位。授权来源、代次、请求号与效果回执只用于核对。凭据、临时审批、私有预览、模型连接和自动执行权不随记录导出；进行中的工作按中断或结果未确认保留。\n";

pub(super) fn history(db: &Connection, assistant: &str) -> Result<Vec<chat::Record>> {
    let mut sql = db.prepare(&format!(
        "{} WHERE h.assistant=? ORDER BY h.seq",
        chat::Record::select("chat_history h")
    ))?;
    let mut rows = sql.query([assistant])?;
    let mut result = Vec::new();
    while let Some(row) = rows.next()? {
        result.push(chat::Record::read(db, assistant, row)?);
    }
    Ok(result)
}

fn render(db: &Connection, files: &Files) -> Result<Vec<u8>> {
    let mut out = String::new();
    let mut people = db.prepare("SELECT id,name FROM active_contacts ORDER BY id")?;
    for person in people.query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)))? {
        let (id, name) = person?;
        out.push_str(&format!("【私聊】{name} · {id}\n\n"));
        for record in history(db, &id)? {
            let source = if record.forwarded { "转达" } else { "提问" };
            out.push_str(&format!("[{}] {source}：{}\n", record.seq, record.question));
            for addition in record.additions {
                if let Some(text) = addition.fragment {
                    out.push_str(&format!("中途回复：{text}\n"));
                }
                out.push_str(&format!("补充：{}\n", addition.text));
            }
            if let Some(text) = record.answer {
                out.push_str(&format!("回答：{text}\n"));
            }
            if let Some(version) = record.file {
                let name = delivery_name(&version.id);
                let data = files.get(&name).ok_or(Error::Content)?;
                let text = std::str::from_utf8(data).map_err(|_| Error::Content)?;
                out.push_str(&format!("成品：{name}\n{text}\n"));
            }
            out.push('\n');
        }
    }
    for (title, query) in [
        (
            "主人档案",
            "SELECT revision,'关于主人',body FROM owner_profile WHERE body<>''",
        ),
        (
            "助手资料",
            "SELECT id,name,'人设：'||persona||char(10)||'交流方式：'||style||
                char(10)||'性别：'||gender||char(10)||'外貌：'||appearance
              FROM assistants WHERE persona<>'' OR style<>'' OR gender<>'' OR appearance<>'' ORDER BY id",
        ),
        (
            "记忆与技能",
            "SELECT id,name,body FROM res_items WHERE kind IN ('memory','skill') ORDER BY id",
        ),
        (
            "群公开记录",
            "SELECT room,coalesce(author_name,''),body FROM ch_posts ORDER BY id",
        ),
        (
            "计划",
            "SELECT id,coalesce(assistant,local_kind),title||char(10)||instruction||char(10)||'时间：'||json_extract(timing,'$.start')||' '||json_extract(timing,'$.zone')
              ||' '||json_extract(timing,'$.repeat') FROM ch_plans ORDER BY id",
        ),
        (
            "委托",
            "SELECT id,target,instruction FROM ch_handoffs ORDER BY id",
        ),
        (
            "其他入口的工作记录",
            "SELECT r.id,m.content,coalesce(c.answer,'') FROM runs r JOIN ch_runs c ON c.run=r.id
              JOIN messages m ON m.run=r.id AND m.reply=0 ORDER BY r.id",
        ),
    ] {
        let mut stmt = db.prepare(query)?;
        let mut rows = stmt.query([])?;
        let mut heading = true;
        while let Some(row) = rows.next()? {
            if heading {
                out.push_str(&format!("【{title}】\n"));
                heading = false;
            }
            let id = match row.get_ref(0)? {
                rusqlite::types::ValueRef::Integer(n) => n.to_string(),
                _ => row.get::<_, String>(0)?,
            };
            out.push_str(&format!(
                "[{id}] {}\n{}\n\n",
                row.get::<_, String>(1)?,
                row.get::<_, String>(2)?
            ));
        }
    }
    Ok(out.into_bytes())
}

/// Only the kernel chooses names, permissions and contents. Platforms can
/// write this snapshot as a directory or stream the same files into a ZIP.
pub struct ReadableArchive {
    manifest: Manifest,
    files: Files,
}

impl ReadableArchive {
    pub(super) fn prepare(
        db: &Connection,
        mut manifest: Manifest,
        mut files: Files,
    ) -> Result<Self> {
        manifest.kind = Kind::Readable;
        manifest.read_only_identity = None;
        files.insert(HISTORY.into(), render(db, &files)?);
        files.insert(GUIDE_NAME.into(), GUIDE.as_bytes().to_vec());
        Ok(Self { manifest, files })
    }

    pub fn save(mut self, path: &Path) -> Result<()> {
        package::save(path, &mut self.manifest, &self.files)?;
        Ok(())
    }

    pub fn into_entries(mut self) -> Result<impl Iterator<Item = (String, Vec<u8>)>> {
        let (bytes, _) = package::seal(&mut self.manifest, &self.files)?;
        Ok(std::iter::once((package::MANIFEST.to_owned(), bytes)).chain(self.files))
    }
}
