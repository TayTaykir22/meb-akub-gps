use super::coordinator::*;
use anyhow::{bail, ensure, Context, Result};
use rusqlite::{params, Connection, OpenFlags, OptionalExtension, TransactionBehavior};
use serde_json::{json, Value};
use std::{collections::BTreeSet, fs, path::PathBuf};
use uuid::Uuid;

// Call with an IMMEDIATE writer lock. A separate read handle sees all committed WAL
// frames, and no other writer can change the database until the transaction ends.
struct StagedFile(Option<PathBuf>);
impl Drop for StagedFile {
    fn drop(&mut self) {
        if let Some(path) = self.0.take() {
            let _ = fs::remove_file(path);
        }
    }
}
fn snapshot_file(hub: &Hub) -> Result<PathBuf> {
    let dir = hub.0.parent().context("Veri klasörü yok")?.join("backups");
    fs::create_dir_all(&dir)?;
    let name = format!(
        "akub-{}-{}",
        chrono::Utc::now().format("%Y%m%d-%H%M%S"),
        Uuid::new_v4()
    );
    let temp = dir.join(format!("{name}.part"));
    let path = dir.join(format!("{name}.sqlite"));
    let mut staged = StagedFile(Some(temp.clone()));
    let source = Connection::open_with_flags(&hub.0, OpenFlags::SQLITE_OPEN_READ_ONLY)?;
    source.execute("VACUUM INTO ?1", [temp.to_str().context("Yol hatası")?])?;
    let check = Connection::open_with_flags(&temp, OpenFlags::SQLITE_OPEN_READ_ONLY)?;
    ensure!(
        check.query_row("PRAGMA integrity_check", [], |r| r.get::<_, String>(0))? == "ok",
        "Yedek doğrulanamadı"
    );
    drop(check);
    fs::OpenOptions::new()
        .read(true)
        .write(true)
        .open(&temp)?
        .sync_all()?;
    fs::rename(temp, &path)?;
    staged.0 = None;
    Ok(path)
}
pub fn backup_and_sync(hub: &Hub) -> Result<String> {
    let mut c = hub.connect()?;
    let tx = c.transaction_with_behavior(TransactionBehavior::Immediate)?;
    let file = snapshot_file(hub)?;
    tx.execute(
        "UPDATE sync_deletions SET next_retry_ms=0 WHERE status!='synced'",
        [],
    )?;
    tx.execute(
        "UPDATE outbox SET retry=0 WHERE done=0 AND dest IN ('cloud','bridge')",
        [],
    )?;
    put(&tx, "manualSync", &now().to_string())?;
    tx.commit()?;
    Ok(file.to_string_lossy().into_owned())
}

pub fn identity(e: &Event) -> Option<(&'static str, &str)> {
    match e.kind.as_str() {
        "PIN" => {
            let id = match e.source.as_str() {
                "CLOUD" => legacy_doc(e)?,
                "LAN" => e.data["_field"]["key"].as_str()?,
                _ => e.packet.as_str(),
            };
            valid_segment(id).then_some(("point", id))
        }
        "SEC" => Some(("worksite", e.data["code"].as_str()?)),
        "POLY" => Some(("sector", e.data["name"].as_str()?)),
        "PROFILE" | "LOC" | "RADIO" | "OFF" => Some(("member", &e.sender)),
        _ => None,
    }
}
pub fn blocked(c: &Connection, h: &str, e: &Event) -> Result<bool> {
    let (kind, id) = identity(e).unwrap_or(("", ""));
    let parent = if kind == "worksite" {
        id.split('-').next().unwrap_or_default()
    } else {
        ""
    };
    Ok(c.query_row("SELECT EXISTS(SELECT 1 FROM sync_deletions WHERE room_hash=?1 AND (entity_type='room' OR (entity_type=?2 AND entity_id=?3) OR (entity_type='sector' AND entity_id=?4) OR (entity_type='member' AND entity_id=?5)))",params![h,kind,id,parent,e.sender],|r|r.get(0))?)
}
pub fn remember(c: &Connection, h: &str, e: &Event, doc: &str) -> Result<()> {
    if let Some((kind, id)) = identity(e) {
        ensure!(valid_segment(doc));
        c.execute(
            "INSERT OR IGNORE INTO event_mirrors(room,doc,kind,entity) VALUES(?,?,?,?)",
            params![h, doc, kind, id],
        )?;
    }
    Ok(())
}
pub fn valid_segment(s: &str) -> bool {
    !s.is_empty()
        && s.len() <= 256
        && s.bytes()
            .all(|x| x.is_ascii_alphanumeric() || x == b'_' || x == b'-')
}
fn legacy_doc(e: &Event) -> Option<&str> {
    // v2 stored the Firestore document name followed by its RFC3339 update time.
    let packet = e.packet.strip_prefix("fs-")?;
    let index = packet
        .match_indices('-')
        .find(|(i, _)| chrono::DateTime::parse_from_rfc3339(&packet[i + 1..]).is_ok())?
        .0;
    let doc = &packet[..index];
    (valid_segment(doc) && doc.starts_with(&format!("{}_", e.author))).then_some(doc)
}
fn queue(
    c: &Connection,
    h: &str,
    kind: &str,
    id: &str,
    rows: &[Event],
    file: &str,
    ts: i64,
) -> Result<()> {
    let mut docs = BTreeSet::new();
    let mut users = BTreeSet::new();
    let mut q = c.prepare("SELECT doc FROM event_mirrors WHERE room=? AND kind=? AND entity=?")?;
    for doc in q.query_map(params![h, kind, id], |r| r.get::<_, String>(0))? {
        docs.insert(doc?);
    }
    for e in rows {
        if e.source == "CLOUD" {
            if let Some(doc) = legacy_doc(e) {
                if kind == "member"
                    && short(&e.author) == e.sender
                    && (doc == format!("{}_live", e.author)
                        || doc == format!("{}_profile", e.author))
                {
                    users.insert(e.author.clone());
                }
                docs.insert(doc.to_owned());
            }
        }
    }
    if kind == "point" {
        for e in rows {
            if e.source == "LAN" && id.starts_with(&format!("{}_pin_", e.author)) {
                docs.insert(id.to_owned());
            }
            if e.source == "LOCAL" && docs.is_empty() {
                // Desktop-authored pins used the chat envelope before point support.
                let uid = get(c, "cloudUid")?;
                if valid_segment(&uid) && Uuid::parse_str(&e.packet).is_ok() {
                    docs.insert(format!("{uid}_chat_{}",e.packet));
                }
            }
        }
    }
    let root = format!("rooms/{h}");
    let path = if kind == "room" {
        root
    } else if let Some(uid) = users.first() {
        format!("{root}/members/{uid}")
    } else if let Some(doc) = docs.first() {
        format!("{root}/entries/{doc}")
    } else {
        format!("{root}/entries")
    };
    let targets = json!({"docs":docs,"users":users});
    c.execute("INSERT INTO sync_deletions(entity_type,entity_id,room_hash,deleted_at_ms,actor,firebase_path,backup,targets) VALUES(?,?,?,?,'desktop_command',?,?,?)",params![kind,id,h,ts,path,file,targets.to_string()])?;
    let job = c.last_insert_rowid();
    for e in rows {
        c.execute(
            "INSERT INTO purge_targets(seq,job) VALUES(?,?)",
            params![e.id, job],
        )?;
    }
    Ok(())
}
pub fn delete(
    hub: &Hub,
    h: &str,
    kind: &str,
    id: &str,
    pass: &str,
    confirmed: bool,
) -> Result<String> {
    ensure!(confirmed, "Silme onayı gerekli");
    ensure!(pass == "2494", "Hatalı komuta şifresi.");
    ensure!(
        crate::protocol::akub_mesh::hex(h, 64),
        "Oda kimliği geçersiz"
    );
    ensure!(
        !id.is_empty() && matches!(kind, "point" | "sector" | "worksite" | "member" | "room"),
        "Kayıt türü geçersiz"
    );
    let mut c = hub.connect()?;
    let tx = c.transaction_with_behavior(TransactionBehavior::Immediate)?;
    // An IPC response may be lost after COMMIT. Return the original receipt.
    if let Some(path) = tx
        .query_row(
            "SELECT backup FROM sync_deletions WHERE room_hash=? AND entity_type=? AND entity_id=?",
            params![h, kind, id],
            |r| r.get::<_, String>(0),
        )
        .optional()?
    {
        return Ok(path);
    }
    let active = get(&tx, "room")?;
    let whole = kind == "room";
    ensure!(
        if whole {
            id == h && active != h
        } else {
            active == h
        },
        "Oda seçimini kontrol edin"
    );
    ensure!(
        tx.query_row(
            "SELECT EXISTS(SELECT 1 FROM rooms WHERE hash=?)",
            [h],
            |r| r.get::<_, bool>(0)
        )?,
        "Oda bulunamadı"
    );
    let mut ids = BTreeSet::from([id.to_owned()]);
    if kind == "member" {
        let mut q =
            tx.prepare("SELECT node,sender FROM links WHERE room=?1 AND (node=?2 OR sender=?2)")?;
        for pair in q.query_map(params![h, id], |r| {
            Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))
        })? {
            let (a, b) = pair?;
            ids.insert(a);
            ids.insert(b);
        }
    }
    let mut groups = std::collections::BTreeMap::<String, Vec<Event>>::new();
    if !whole {
        let mut q = tx.prepare(&format!(
            "{SELECT} WHERE room=? AND kind IN ('PIN','SEC','POLY','PROFILE','LOC','RADIO','OFF')"
        ))?;
        for row in q.query_map([h], Event::row)? {
            let e = row?;
            if let Some((k, key)) = identity(&e) {
                if kind == "sector" && k == "worksite" && key.split('-').next() == Some(id) {
                    bail!("Önce bağlı çalışma alanlarını silin")
                }
                if kind == k && ids.contains(key) {
                    groups.entry(key.into()).or_default().push(e);
                }
            }
        }
        ensure!(groups.contains_key(id), "Kayıt bulunamadı");
    }
    let file = snapshot_file(hub)
        .context("Yedek alınamadı. Silme iptal edildi.")?
        .to_string_lossy()
        .into_owned();
    let mut staged = StagedFile(Some(PathBuf::from(&file)));
    let ts = now();
    if whole {
        queue(&tx, h, kind, h, &[], &file, ts)?;
        tx.execute(
            "INSERT INTO purge_targets SELECT seq,? FROM events WHERE room=?",
            params![tx.last_insert_rowid(), h],
        )?;
        tx.execute("DELETE FROM links WHERE room=?", [h])?;
        tx.execute("DELETE FROM event_mirrors WHERE room=?", [h])?;
    } else {
        for key in ids {
            let rows = groups.remove(&key).unwrap_or_default();
            queue(&tx, h, kind, &key, &rows, &file, ts)?;
            tx.execute(
                "DELETE FROM event_mirrors WHERE room=? AND kind=? AND entity=?",
                params![h, kind, key],
            )?;
            if kind == "member" {
                tx.execute(
                    "DELETE FROM links WHERE room=?1 AND (node=?2 OR sender=?2)",
                    params![h, key],
                )?;
            }
        }
    }
    tx.execute(
        "DELETE FROM outbox WHERE event IN (SELECT seq FROM purge_targets)",
        [],
    )?;
    tx.execute(
        "DELETE FROM audit WHERE event IN (SELECT seq FROM purge_targets)",
        [],
    )?;
    tx.execute(
        "DELETE FROM events WHERE seq IN (SELECT seq FROM purge_targets)",
        [],
    )?;
    tx.execute("DELETE FROM purge_targets", [])?;
    if whole {
        ensure!(tx.execute("DELETE FROM rooms WHERE hash=?", [h])? == 1);
    }
    tx.commit()?;
    staged.0 = None;
    Ok(file)
}
pub fn summary(c: &Connection) -> Result<Value> {
    let (n,failed):(i64,i64)=c.query_row("SELECT count(*),coalesce(sum(status='failed'),0) FROM sync_deletions WHERE status!='synced'",[],|r|Ok((r.get(0)?,r.get(1)?)))?;
    let rev: i64 = c.query_row("SELECT coalesce(max(id),0) FROM sync_deletions", [], |r| {
        r.get(0)
    })?;
    let hashes = c
        .prepare("SELECT DISTINCT room_hash FROM sync_deletions ORDER BY room_hash")?
        .query_map([], |r| r.get::<_, String>(0))?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    Ok(json!({"pending":n,"failed":failed,"revision":rev,"uid":get(c,"cloudUid")?,"rooms":hashes}))
}
