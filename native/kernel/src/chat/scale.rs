//! Keep a short-row baseline separate from the mixed coding workload.
use crate::{
    Credential, Home, Receipt, Result, Submission,
    chat::{Preset, Service},
};
use rusqlite::params;
use std::{
    fs,
    path::{Path, PathBuf},
    time::Instant,
};
mod coding;
mod idle;

fn fixture() -> Result<(PathBuf, Credential, Home, crate::Target)> {
    let exe = std::env::current_exe()?;
    let root = exe
        .parent()
        .ok_or(crate::Error::Missing)?
        .join(format!("dalapp-scale-{}", crate::unique()?));
    let key = Credential::issue()?;
    let home = Home::create(&root, &key)?;
    let t = home.create_assistant(&key, "sample")?;
    home.register_service(
        &key,
        &Service {
            id: "local".into(),
            revision: 1,
            models: vec![Preset {
                name: "sim".into(),
                window: 8192,
                reserve: 512,
                ..Preset::default()
            }],
        },
    )?;
    home.select_model(&key, &t, 0, "local", "sim")?;
    Ok((root, key, home, t))
}

fn clean(root: &Path) -> Result<()> {
    for file in [crate::home::DB, "writer.lock", "device.sqlite"] {
        let path = root.join(file);
        if path.try_exists()? {
            fs::remove_file(path)?;
        }
    }
    for folder in [crate::archive::SOURCES, crate::archive::OBJECTS] {
        fs::remove_dir(root.join(folder))?;
    }
    fs::remove_dir(root)?;
    Ok(())
}

#[test]
fn cold_history_window() -> Result<()> {
    let rows = if std::env::var_os("DALAPP_SCALE_DECADE").is_some() {
        10_950_000i64
    } else {
        3000
    };
    let (root, key, home, t) = fixture()?;
    {
        let mut state = home.state()?;
        // SQLite's recursive sample generator must not spill its work table
        // into the user's system temporary directory. Reopen with normal settings.
        // Changing temp_store also retires the writer's connection-local
        // views. Reinstall the same projections before generating rows.
        state.db.pragma_update(None, "temp_store", "MEMORY")?;
        crate::search::home(&state.db)?;
        for start in (1..=rows).step_by(50000) {
            let stop = (start + 49999).min(rows);
            let tx = state.db.transaction()?;
            tx.execute(
                "WITH RECURSIVE n(x) AS (SELECT ?1 UNION ALL SELECT x+1 FROM n WHERE x<?2)
                 INSERT INTO messages(assistant,content)
                 SELECT ?3, CASE WHEN x=?4 THEN '罕见词_xyz' ELSE '天气 ' END || x FROM n",
                params![start, stop, t.assistant, rows / 2],
            )?;
            tx.commit()?;
            if stop % 1_000_000 == 0 || stop == rows {
                println!("seeded={stop}")
            }
        }
        state.db.execute(
            "INSERT INTO chat_checkpoints(assistant,through_seq,summary) VALUES(?,?,'天气')",
            params![t.assistant, rows - 24],
        )?;
    }
    drop(home);
    let mark = Instant::now();
    let h = Home::open(&root, &key)?;
    let first = h.timeline(&key, &t, "", None, 24)?;
    let open = mark.elapsed();
    assert_eq!(first.turns.len(), 24);
    let mark = Instant::now();
    let prev = h.timeline(&key, &t, "", first.next.as_ref(), 24)?;
    let older = mark.elapsed();
    assert_eq!(prev.turns[0].seq, rows - 24);
    let mark = Instant::now();
    let mid = h.locate_turn(&key, &t, rows / 2, first.revision, 25)?;
    let locate = mark.elapsed();
    assert_eq!(mid.turns[12].seq, rows / 2);
    for (term, count) in [("罕见词_", 1), ("天", 24), ("缺词", 0)] {
        let mark = Instant::now();
        let hits = h.timeline(&key, &t, term, None, 24)?;
        println!("rows={rows} query={term} elapsed={:?}", mark.elapsed());
        assert_eq!(hits.turns.len(), count);
    }
    let mark = Instant::now();
    let receipt = h.submit(
        &key,
        &Submission {
            target: t,
            request: "unique".into(),
            text: "report".into(),
            base: None,
        },
    )?;
    let send = mark.elapsed();
    assert!(matches!(receipt, Receipt::Admitted { .. }));
    println!(
        "rows={rows} open={open:?} older={older:?} locate={locate:?} send={send:?} bytes={}",
        fs::metadata(root.join(crate::home::DB))?.len()
    );
    drop(h);
    clean(&root)
}
