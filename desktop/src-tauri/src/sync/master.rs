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
#[cfg(windows)]
fn available(dir: &std::path::Path) -> Result<u64> {
    use std::os::windows::ffi::OsStrExt;
    let path: Vec<_> = dir.as_os_str().encode_wide().chain(Some(0)).collect();
    let mut free = 0;
    // NUL-terminated path and writable output live through the call.
    if unsafe { windows_sys::Win32::Storage::FileSystem::GetDiskFreeSpaceExW(
        path.as_ptr(), &mut free, std::ptr::null_mut(), std::ptr::null_mut()
    ) } == 0 { return Err(std::io::Error::last_os_error().into()); }
    Ok(free)
}
#[cfg(unix)]
fn available(dir: &std::path::Path) -> Result<u64> {
    use std::os::unix::ffi::OsStrExt;
    let path = std::ffi::CString::new(dir.as_os_str().as_bytes())?;
    let mut stats = std::mem::MaybeUninit::uninit();
    // statvfs initializes the output only on success.
    if unsafe { libc::statvfs(path.as_ptr(), stats.as_mut_ptr()) } != 0 {
        return Err(std::io::Error::last_os_error().into());
    }
    let stats = unsafe { stats.assume_init() };
    Ok((stats.f_bavail as u64).saturating_mul(stats.f_frsize as u64))
}
fn check_space(free: u64, bytes: u64) -> Result<()> {
    ensure!(free >= bytes.saturating_add(128 << 20), "Yedek için yeterli disk alanı yok");
    Ok(())
}

// Only prune our own completed drill-only snapshots. Preserve manual, legacy,
// mixed-operation and unsynced evidence even when running low on space.
fn retain_backups(c: &Connection, dir: &std::path::Path) -> Result<()> {
    let mut q = c.prepare("SELECT backup, max(deleted_at_ms) FROM sync_deletions
        WHERE backup LIKE '%akub-drill-auto-%' GROUP BY backup HAVING min(status='synced')=1
        ORDER BY max(deleted_at_ms) DESC, backup DESC LIMIT -1 OFFSET 10")?;
    let mut rows = q.query([])?;
    while let Some(row) = rows.next()? {
        if row.get::<_,i64>(1)? >= now() - 30 * 86400000 { continue; }
        let path = PathBuf::from(row.get::<_,String>(0)?);
        if path.parent() != Some(dir) || !path.file_name().and_then(|n| n.to_str())
            .is_some_and(|n| n.starts_with("akub-drill-auto-") && n.ends_with(".sqlite")) { continue; }
        match fs::symlink_metadata(&path) {
            Ok(m) if m.is_file() => fs::remove_file(path)?,
            Err(e) if e.kind() != std::io::ErrorKind::NotFound => return Err(e.into()),
            _ => (),
        }
    }
    Ok(())
}
fn snapshot_file(hub: &Hub, automatic: bool) -> Result<PathBuf> {
    let dir = hub.0.parent().context("Veri klasörü yok")?.join("backups");
    fs::create_dir_all(&dir)?;
    let source = Connection::open_with_flags(&hub.0, OpenFlags::SQLITE_OPEN_READ_ONLY)?;
    let bytes = source.query_row("SELECT page_count * page_size FROM pragma_page_count, pragma_page_size", [], |r| r.get(0))?;
    check_space(available(&dir)?, bytes)?;
    let drill = automatic && source.query_row("SELECT NOT EXISTS(SELECT 1 FROM rooms WHERE mode='REAL')", [], |r| r.get::<_,bool>(0))?;
    let name = format!(
        "akub-{}{}-{}",
        if drill { "drill-auto-" } else { "" },
        chrono::Utc::now().format("%Y%m%d-%H%M%S"),
        Uuid::new_v4()
    );
    let temp = dir.join(format!("{name}.part"));
    let path = dir.join(format!("{name}.sqlite"));
    let mut staged = StagedFile(Some(temp.clone()));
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
    check_space(available(&dir)?, 0)?;
    fs::rename(temp, &path)?;
    staged.0 = None;
    Ok(path)
}
pub fn backup_and_sync(hub: &Hub) -> Result<String> {
    let mut c = hub.connect()?;
    let tx = c.transaction_with_behavior(TransactionBehavior::Immediate)?;
    let file = snapshot_file(hub, false)?;
    tx.execute(
        "UPDATE sync_deletions SET next_retry_ms=0 WHERE status!='synced' AND next_retry_ms!=9223372036854775807",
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
    if matches!(kind,"sector"|"worksite") {
        ensure!(docs.len() <= 1, "Kod çakışması • Silme durduruldu");
        let pk = if kind=="sector" {"uid"} else {"id"};
        let local: BTreeSet<_> = rows.iter().filter_map(|e|e.data[pk].as_str()).collect();
        ensure!(local.len()<=1 && docs.iter().all(|doc| local.iter().all(|id| doc.ends_with(&format!("_{id}")))), "Kimlik çakışması");
    }
    let root = format!("rooms/{h}");
    let path = if kind == "room" && mesh_only() {
        "local-only".to_owned()
    } else if kind == "room" {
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
    let local_only = mesh_only() && kind == "room";
    if let Some(path) = tx
        .query_row(
            "SELECT backup FROM sync_deletions WHERE room_hash=? AND entity_type=? AND entity_id=? AND (firebase_path='local-only')=?",
            params![h, kind, id, local_only],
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
    let until = tx.query_row("SELECT mode,expires FROM rooms WHERE hash=?", [h],
        |row| Ok(deadline(&row.get::<_,String>(0)?, row.get(1)?)))?;
    if local_only {
        ensure!(tx.query_row(
            "SELECT mode='DRILL' AND creator=1 AND cursor=''
             AND NOT EXISTS(SELECT 1 FROM events WHERE room=?1 AND source='CLOUD')
             AND NOT EXISTS(SELECT 1 FROM event_mirrors WHERE room=?1)
             AND NOT EXISTS(SELECT 1 FROM sync_deletions WHERE room_hash=?1)
             FROM rooms WHERE hash=?1", [h], |row| row.get::<_,bool>(0)
        )? && get(&tx,&format!("confirmed-{h}"))?.is_empty(),
        "Yerel silme yalnızca bu bilgisayarda oluşturulan, Firebase ile eşitlenmemiş tatbikat odaları içindir.");
    }
    // Local drill cleanup is also available after expiry. Archive edits stay locked.
    ensure!(local_only || until > now(), "Arşiv salt okunur");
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
    let file = snapshot_file(hub, true)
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
        if local_only {
            // Purge triggers require a pending receipt. Finish it before any worker can see it.
            ensure!(tx.execute(
                "UPDATE sync_deletions SET status='synced',outcome='synced',changed_ms=?
                 WHERE room_hash=? AND entity_type='room' AND firebase_path='local-only'",
                params![ts,h],
            )? == 1);
        }
    }
    tx.commit()?;
    staged.0 = None;
    if let Some(dir) = std::path::Path::new(&file).parent() {
        if let Err(err) = retain_backups(&c, dir) { eprintln!("Yedek bakımı başarısız: {err}"); }
    }
    Ok(file)
}
pub fn summary(c: &Connection) -> Result<Value> {
    let (n,failed):(i64,i64)=c.query_row("SELECT count(*),coalesce(sum(status='failed'),0) FROM sync_deletions WHERE status!='synced'",[],|r|Ok((r.get(0)?,r.get(1)?)))?;
    let rev: i64 = c.query_row("SELECT coalesce(max(id),0) FROM sync_deletions", [], |r| {
        r.get(0)
    })?;
    let hashes = c
        .prepare("SELECT DISTINCT room_hash FROM sync_deletions WHERE firebase_path!='local-only' ORDER BY room_hash")?
        .query_map([], |r| r.get::<_, String>(0))?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    Ok(json!({"pending":n,"failed":failed,"revision":rev,"uid":get(c,"cloudUid")?,"rooms":hashes}))
}

#[test]
fn retention_preserves_recent_pending_and_manual_backups() -> Result<()> {
    assert!(check_space(128 << 20, 1).is_err());
    let dir = std::env::temp_dir().join(Uuid::new_v4().to_string());
    fs::create_dir(&dir)?;
    let c = Connection::open_in_memory()?;
    c.execute_batch("CREATE TABLE sync_deletions(backup,deleted_at_ms,status)")?;
    for i in 0..14 {
        let file = dir.join(format!("akub-drill-auto-{i}.sqlite"));
        fs::write(&file, [])?;
        c.execute("INSERT INTO sync_deletions VALUES(?,?,?)",
            params![file.to_str(),if i == 13 {now()} else {i},if i == 0 {"pending"} else {"synced"}])?;
    }
    fs::write(dir.join("akub-manual.sqlite"), [])?;
    retain_backups(&c,&dir)?;
    assert!(dir.join("akub-manual.sqlite").exists());
    for i in 0..14 {
        assert_eq!(dir.join(format!("akub-drill-auto-{i}.sqlite")).exists(), i == 0 || i >= 4);
    }
    fs::remove_dir_all(dir)?;
    Ok(())
}
