// Loaded by cloud.rs. No privileged credentials on the PC. Firestore enforces
// a separately provisioned grant for the authenticated UID and room.
use super::*;
use crate::sync::master::{identity, valid_segment};
use rusqlite::OptionalExtension;
use std::collections::BTreeSet;

struct Job {
    key: i64,
    room: String,
    kind: String,
    id: String,
    time: i64,
    targets: V,
}
struct Mirror<'a> {
    client: &'a Client,
    auth: &'a Auth,
    api: &'a str,
}
impl Mirror<'_> {
    fn url(&self, path: &str) -> String {
        format!("{}/{ROOT}/{path}", self.api)
    }
    fn lock_code(&self, path: &str) -> Result<bool> {
        if let Some(doc) = self.get(path)? {
            if doc["fields"]["phase"] == sv("locked") {
                ensure!(doc["fields"]["uid"] == sv(&self.auth.uid), "Silme kilidi başka bir komutada");
                return Ok(true);
            }
            ensure!(self.marked(path)?, "Geçersiz silme kilidi");
            return Ok(false);
        }
        request(self.client.patch(self.url(path)).bearer_auth(&self.auth.token)
            .query(&[("currentDocument.exists","false")])
            .json(&json!({"fields":{"phase":sv("locked"),"uid":sv(&self.auth.uid)}})))?;
        Ok(true)
    }

    fn check_code(&self, room: &str, kind: &str, code: &str, expected: &BTreeSet<String>) -> Result<()> {
        ensure!(expected.len() <= 1, "Kod çakışması");
        self.list(&format!("rooms/{room}/entries"), |key,doc| {
            let pair = self.logical_id(doc);
            if matches!(doc["fields"]["kind"]["stringValue"].as_str(), Some("sector"|"site")) {
                ensure!(pair.is_some(), "Kimliği doğrulanamayan kayıt");
            }
            if let Some((ty,id)) = pair {
                check_target(kind,code,expected,key,&ty,&id)?;
            }
            Ok(())
        })
    }
    fn marker(&self, path: &str, ts: i64) -> Result<()> {
        let fields = json!({"actor":sv("desktop_command"),"uid":sv(&self.auth.uid),"deleted_at_ms":{"integerValue":ts.to_string()},"deletedAtMs":{"integerValue":ts.to_string()}});
        if path.contains("/codes/") {
            if let Some(doc) = self.get(path)? {
                if doc["fields"]["phase"] == sv("locked") {
                    request(self.client.patch(self.url(path)).bearer_auth(&self.auth.token)
                        .query(&[("currentDocument.updateTime",string(&doc["updateTime"])?)])
                        .json(&json!({"fields":fields})))?;
                    return Ok(());
                }
            }
        }
        let r = self
            .client
            .patch(self.url(path))
            .query(&[("currentDocument.exists", "false")])
            .bearer_auth(&self.auth.token)
            .json(&json!({"fields":fields}))
            .send()?;
        if !r.status().is_success() {
            if !matches!(r.status().as_u16(), 400 | 403 | 409 | 412) || !self.marked(path)? {
                r.error_for_status()?;
            }
        }
        Ok(())
    }
    fn list(&self, path: &str, mut visit: impl FnMut(&str, &V) -> Result<()>) -> Result<()> {
        let mut token = String::new();
        loop {
            let mut rb = self
                .client
                .get(self.url(path))
                .bearer_auth(&self.auth.token)
                .query(&[("pageSize", "250")]);
            if !token.is_empty() {
                rb = rb.query(&[("pageToken", &token)]);
            }
            let res = rb.send()?;
            if res.status() == StatusCode::NOT_FOUND {
                return Ok(());
            }
            let page: V = res.error_for_status()?.json()?;
            ensure!(page.is_object());
            if let Some(rows) = page.get("documents") {
                for doc in rows.as_array().context("Belge listesi hatalı")? {
                    let name = string(&doc["name"])?
                        .strip_prefix(&format!("{ROOT}/{path}/"))
                        .context("Belge yolu hatalı")?;
                    ensure!(valid_segment(name));
                    visit(name, doc)?;
                }
            }
            let Some(next) = page["nextPageToken"].as_str().filter(|s| !s.is_empty()) else {
                break;
            };
            ensure!(next != token);
            token = next.into();
        }
        Ok(())
    }
    fn get(&self, path: &str) -> Result<Option<V>> {
        let r = self
            .client
            .get(self.url(path))
            .bearer_auth(&self.auth.token)
            .send()?;
        if r.status() == StatusCode::NOT_FOUND {
            return Ok(None);
        }
        Ok(Some(r.error_for_status()?.json()?))
    }
    fn marked(&self, path: &str) -> Result<bool> {
        Ok(self.get(path)?.is_some_and(|d| {
            let f = &d["fields"];
            f["actor"] == sv("desktop_command")
                && ["deleted_at_ms", "deletedAtMs"].iter().any(|k| {
                    f[*k]["integerValue"]
                        .as_str()
                        .and_then(|n| n.parse::<i64>().ok())
                        .is_some_and(|n| n > 0)
                })
        }))
    }
    fn erase(&self, path: &str) -> Result<bool> {
        let res = self
            .client
            .delete(self.url(path))
            .query(&[("currentDocument.exists", "true")])
            .bearer_auth(&self.auth.token)
            .send()?;
        if res.status() == StatusCode::NOT_FOUND {
            return Ok(false);
        }
        if matches!(res.status().as_u16(), 400 | 409 | 412) && self.get(path)?.is_none() {
            return Ok(false);
        }
        res.error_for_status()?;
        Ok(true)
    }
    fn run(&self, j: &Job) -> Result<bool> {
        ensure!(crate::protocol::akub_mesh::hex(&j.room, 64));
        let room = format!("rooms/{}", j.room);
        let root = format!("room_deletions/{}", j.room);
        let mut batch = Batch::default();
        if j.kind == "room" {
            self.marker(&root, j.time)?;
            // Fetch at most one page at a time. Keep successful deletes even if another
            // child fails. A retry re-lists survivors before attempting the parent.
            for collection in ["entries", "members", "claims"] {
                let path = format!("{room}/{collection}");
                let page = self.list(&path, |key, _| {
                    batch.record(self.erase(&format!("{path}/{key}")));
                    Ok(())
                });
                if let Err(e) = page {
                    batch.record(Err(e));
                }
            }
            let children = batch.result()?;
            return Ok(self.erase(&room)? || children);
        }
        let (mut docs, users) = j.targets()?;
        if matches!(j.kind.as_str(),"sector"|"worksite") {
            self.lock_code(&format!("{root}/codes/{}",j.id))?;
            self.check_code(&j.room,&j.kind,&j.id,&docs)?;
        }
        for marker in j.barriers(&users) {
            self.marker(&marker, j.time)?;
        }
        if matches!(j.kind.as_str(),"point"|"sector"|"worksite") {
            // A point is one author-scoped document, never a code or a category.
            for doc in docs {
                self.marker(&format!("{root}/entries/{doc}"), j.time)?;
                batch.record(self.erase(&format!("{room}/entries/{doc}")));
            }
            return batch.result();
        }
        self.list(&format!("{room}/entries"), |key, doc| {
            if self
                .logical_id(doc)
                .is_some_and(|(kind, id)| kind == j.kind && id == j.id)
            {
                docs.insert(key.to_string());
            }
            Ok(())
        })?;
        for doc in docs {
            batch.record(
                self.marker(&format!("{root}/entries/{doc}"), j.time)
                    .and_then(|_| self.erase(&format!("{room}/entries/{doc}"))),
            );
        }
        for user in users {
            batch.record(self.erase(&format!("{room}/members/{user}")));
        }
        batch.result()
    }
    fn verify(&self, c: &Connection, h: &str) -> Result<V> {
        let jobs = c
            .prepare(&format!(
                "{JOBS} AND room_hash=? ORDER BY (entity_type='room') DESC,id"
            ))?
            .query_map([h], job)?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        let root = format!("room_deletions/{h}");
        let room = format!("rooms/{h}");
        let frozen = self.marked(&root)?;
        let mut entries = BTreeSet::new();
        let mut identities = BTreeSet::new();
        let mut members = BTreeSet::new();
        self.list(&format!("{room}/entries"), |key, d| {
            entries.insert(key.to_string());
            // Retain identifiers only. Discard sensitive bodies at the end of each page.
            if let Some(pair) = self.logical_id(d) {
                identities.insert(pair);
            }
            Ok(())
        })?;
        self.list(&format!("{room}/members"), |key, _| {
            members.insert(key.to_string());
            Ok(())
        })?;
        let mut claims = false;
        if jobs.iter().any(|j|j.kind=="room") && members.is_empty() && entries.is_empty() {
            self.list(&format!("{room}/claims"),|_,_| { claims=true; Ok(()) })?;
        }
        let mut missing = 0;
        let mut present = 0;
        let mut gaps = 0;
        for j in jobs {
            let (exists, protected) = if j.kind == "room" {
                (
                    claims || !members.is_empty() || !entries.is_empty() || self.get(&room)?.is_some(),
                    frozen,
                )
            } else {
                let (docs, users) = j.targets()?;
                let exists = users.iter().any(|u| members.contains(u))
                    || !entries.is_disjoint(&docs)
                    || identities.contains(&(j.kind.clone(), j.id.clone()));
                let mut protected = true;
                if !frozen {
                    for barrier in j
                        .barriers(&users)
                        .into_iter()
                        .chain(docs.iter().map(|d| format!("{root}/entries/{d}")))
                    {
                        if !self.marked(&barrier)? {
                            protected = false;
                            break;
                        }
                    }
                }
                (exists, protected)
            };
            if exists || !protected {
                let reason = if exists {
                    present += 1;
                    "Bulutta kayıt bulundu"
                } else {
                    gaps += 1;
                    "Silme işareti eksik"
                };
                c.execute("UPDATE sync_deletions SET status='pending',outcome='pending',error_detail=?,changed_ms=?,next_retry_ms=0 WHERE id=?",params![reason,now(),j.key])?;
            } else {
                missing += 1;
                c.execute("UPDATE sync_deletions SET status='synced',outcome=CASE WHEN outcome='synced' THEN 'synced' ELSE 'already_absent' END,error_detail=NULL,changed_ms=?,next_retry_ms=0 WHERE id=? AND status!='synced'",params![now(),j.key])?;
            }
        }
        let count: i64 = c.query_row(
            "SELECT count(*) FROM sync_deletions WHERE room_hash=? AND status!='synced'",
            [h],
            |r| r.get(0),
        )?;
        Ok(
            json!({"missing_in_cloud_ok":missing,"still_present_requeued":present,"marker_requeued":gaps,"pending_count":count}),
        )
    }
    fn logical_id(&self, doc: &V) -> Option<(String, String)> {
        let f = &doc["fields"];
        let kind = match f["kind"]["stringValue"].as_str()? {
            "site" => "worksite",
            "sector" => "sector",
            // Live/profile IDs come only from the exact authenticated UID in
            // Job::targets. Legacy bridge messages must be owned by this desktop.
            "chat" if f["owner"] == sv(&self.auth.uid) => "bridge",
            _ => return None,
        };
        if kind != "bridge" {
            if let Some(id) = f["entityKey"]["stringValue"].as_str() {
                return Some((kind.into(), id.into()));
            }
        }
        let event = normalize(doc).ok()?;
        let (k, id) = identity(&event)?;
        Some((k.into(), id.into()))
    }
}
#[derive(Default)]
struct Batch {
    changed: bool,
    failure: Option<anyhow::Error>,
}
impl Batch {
    fn record(&mut self, r: Result<bool>) {
        match r {
            Ok(change) => self.changed |= change,
            Err(e) => {
                self.failure.get_or_insert(e);
            }
        }
    }
    fn result(self) -> Result<bool> {
        self.failure.map_or(Ok(self.changed), Err)
    }
}
impl Job {
    fn barriers(&self, users: &BTreeSet<String>) -> Vec<String> {
        let root = format!("room_deletions/{}", self.room);
        if self.kind == "point" { return Vec::new(); }
        if self.kind == "member" {
            users
                .iter()
                .map(|u| format!("{root}/members/{u}"))
                .collect()
        } else {
            vec![format!("{root}/codes/{}", self.id)]
        }
    }
    fn targets(&self) -> Result<(BTreeSet<String>, BTreeSet<String>)> {
        let j = self;
        let values = |k: &str| -> Result<BTreeSet<String>> {
            j.targets[k]
                .as_array()
                .context("Hedefler eksik")?
                .iter()
                .map(|v| {
                    let s = string(v)?;
                    ensure!(valid_segment(s));
                    Ok(s.to_string())
                })
                .collect()
        };
        let mut docs = values("docs")?;
        let users = values("users")?;
        if j.kind == "point" {
            ensure!(valid_segment(&j.id) && users.is_empty() && docs.len() <= 1);
            for doc in &docs {
                ensure!(doc == &j.id || (Uuid::parse_str(&j.id).is_ok() && doc.ends_with(&format!("_chat_{}",j.id))));
            }
        } else if j.kind == "member" {
            ensure!(crate::protocol::akub_mesh::hex(
                j.id.trim_start_matches('!'),
                8
            ));
            // Never infer a Firebase membership solely from a 32-bit radio ID.
            ensure!(users.len() <= 1, "Kimlik çakışması");
            for user in &users {
                docs.insert(format!("{user}_live"));
                docs.insert(format!("{user}_profile"));
            }
        } else {
            ensure!(matches!(j.kind.as_str(), "sector" | "worksite") && valid_segment(&j.id));
        }
        Ok((docs, users))
    }
}
fn job(r: &rusqlite::Row<'_>) -> rusqlite::Result<Job> {
    Ok(Job {
        key: r.get(0)?,
        room: r.get(1)?,
        kind: r.get(2)?,
        id: r.get(3)?,
        time: r.get(4)?,
        targets: serde_json::from_str(&r.get::<_, String>(5)?).unwrap_or_default(),
    })
}
const JOBS: &str =
    "SELECT id,room_hash,entity_type,entity_id,deleted_at_ms,targets FROM sync_deletions WHERE firebase_path!='local-only'";
fn next_job(c: &Connection) -> Result<Option<Job>> {
    Ok(c.query_row(&format!("{JOBS} AND status!='synced' AND next_retry_ms<=? ORDER BY (entity_type='room') DESC,next_retry_ms,id LIMIT 1"),[now()],job).optional()?)
}
fn finish(c: &Connection, j: &Job, result: Result<bool>) -> Result<()> {
    let t = now();
    match result {
        Ok(changed) => {
            let outcome = if changed { "synced" } else { "already_absent" };
            c.execute("UPDATE sync_deletions SET status='synced',outcome=?,changed_ms=?,error_detail=NULL,next_retry_ms=0 WHERE id=?",params![outcome,t,j.key])?;
        }
        Err(e) => {
            // Never log reqwest URLs, Firebase API keys, bearer tokens or payloads.
            let http = e.downcast_ref::<reqwest::Error>();
            let code = http.and_then(|r| r.status()).map(|s| s.as_u16());
            let auth = matches!(code, Some(401 | 403))
                || e.downcast_ref::<AuthCode>().is_some() || e.to_string() == IDENTITY_ERROR
                || e.to_string() == "Masaüstü oda yetkisi devre dışı"
                || e.downcast_ref::<keyring::Error>().is_some()
                || e.to_string().contains("istemci anahtarı");
            let detail = if code == Some(403) {
                format!("PERMISSION_DENIED (403) • desktop_devices kaydını ve desktop_grants oda yetkisini kontrol edin • {}", &j.room[..8])
            } else if auth || e.downcast_ref::<AuthCode>().is_some() {
                diagnostic(&e)
            } else if let Some(n) = code {
                format!("Firebase HTTP {n}")
            } else if http.is_some_and(|r| r.is_timeout()) {
                "İstek zaman aşımına uğradı".into()
            } else if http.is_some() {
                "Firebase bağlantısı kesildi".into()
            } else {
                "Silme hedefi veya sunucu yanıtı doğrulanamadı".into()
            };
            let state = if auth { "failed_auth" } else { "retrying" };
            c.execute("UPDATE sync_deletions SET status='failed',outcome=?,changed_ms=?,error_detail=?,next_retry_ms=?+min(60000,1000*(1<<min(6,retry_count))),retry_count=retry_count+1 WHERE id=?",params![state,t,detail,t,j.key])?;
        }
    }
    Ok(())
}
static WORK: std::sync::Mutex<()> = std::sync::Mutex::new(());
pub(super) fn start(h: Hub) {
    thread::spawn(move || {
        let Ok(client) = client() else { return };
        let mut auth = None;
        loop {
            thread::sleep(Duration::from_secs(1));
            let Ok(c) = h.connect() else { continue };
            for _ in 0..8 {
                let Ok(_lock) = WORK.try_lock() else { break };
                let Ok(Some(j)) = next_job(&c) else { break };
                let result = authenticate(&c, &client, &mut auth).and_then(|a| {
                    grant(&client,a,&j.room)?;
                    Mirror {
                        client: &client,
                        auth: a,
                        api: API,
                    }
                    .run(&j)
                });
                if result
                    .as_ref()
                    .err()
                    .and_then(|e| e.downcast_ref::<reqwest::Error>())
                    .and_then(|e| e.status())
                    == Some(StatusCode::UNAUTHORIZED)
                {
                    auth = None;
                }
                if finish(&c, &j, result).is_err() {
                    break;
                }
            }
        }
    });
}
fn check_target(kind:&str, code:&str, expected:&BTreeSet<String>, key:&str, ty:&str, id:&str) -> Result<()> {
    ensure!(!(kind=="sector" && ty=="worksite" && id.split('-').next()==Some(code)),
        "Sunucuda bağlı çalışma alanı var");
    ensure!((ty==kind && id==code)==expected.contains(key), "Kod veya belge kimliği çakışması");
    Ok(())
}

#[test]
fn deletion_requires_exact_identity_and_no_children() {
    let docs = BTreeSet::from(["a_sector_1".to_owned()]);
    assert!(check_target("sector","A",&docs,"a_sector_1","sector","A").is_ok());
    assert!(check_target("sector","A",&docs,"b_sector_2","sector","A").is_err());
    assert!(check_target("sector","A",&docs,"a_sector_1","sector","B").is_err());
    assert!(check_target("sector","A",&docs,"b_site_2","worksite","A-2").is_err());
    assert!(check_target("sector","A",&docs,"b_site_2","worksite","AA-2").is_ok());
}

pub fn locked_delete(hub:&Hub, room:&str, kind:&str, code:&str, pass:&str, confirmed:bool) -> Result<String> {
    ensure!(confirmed && pass=="2494" && matches!(kind,"sector"|"worksite") && valid_segment(code));
    let client = client()?;
    let auth = login_for(&client,&get(&hub.connect()?,"cloudUid")?)?;
    grant(&client,&auth,room)?;
    let mirror = Mirror { client:&client, auth:&auth, api:API };
    let _guard = WORK.lock().unwrap_or_else(|e|e.into_inner());
    let c = hub.connect()?;
    if let Some(file) = c.query_row("SELECT backup FROM sync_deletions WHERE room_hash=? AND entity_type=? AND entity_id=?",
        params![room,kind,code],|row|row.get::<_,String>(0)).optional()? { return Ok(file); }
    let path = format!("room_deletions/{room}/codes/{code}");
    ensure!(mirror.lock_code(&path)?, "Kod daha önce silindi");
    let result = (|| {
        let mut q = c.prepare("SELECT doc FROM event_mirrors WHERE room=? AND kind=? AND entity=?")?;
        let docs = q.query_map(params![room,kind,code],|r|r.get::<_,String>(0))?.collect::<rusqlite::Result<BTreeSet<_>>>()?;
        mirror.check_code(room,kind,code,&docs)?;
        crate::sync::master::delete(hub,room,kind,code,pass,confirmed)
    })();
    if result.is_err() {
        mirror.erase(&path).context("Silme iptal edildi, kilit kaldı • Yeniden deneyin")?;
    }
    result
}
fn client() -> Result<Client> {
    Ok(Client::builder()
        .timeout(Duration::from_secs(12))
        .connect_timeout(Duration::from_secs(5))
        .build()?)
}
pub fn verify_deletion_sync(h: &Hub, hash: &str) -> Result<V> {
    ensure!(
        crate::protocol::akub_mesh::hex(hash, 64),
        "Oda kimliği geçersiz"
    );
    let _lock = WORK.lock().unwrap_or_else(|e| e.into_inner());
    let c = h.connect()?;
    let client = client()?;
    let mut auth = None;
    let a = authenticate(&c, &client, &mut auth).map_err(|e| anyhow::anyhow!(diagnostic(&e)))?;
    grant(&client,a,hash).context("Masaüstü oda yetkisi doğrulanamadı")?;
    Mirror {
        client: &client,
        auth: a,
        api: API,
    }
    .verify(&c, hash)
    .map_err(|e| anyhow::anyhow!(diagnostic(&e)))
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn room_cleanup_freezes_before_paging_and_removes_parent_last() -> Result<()> {
        use std::io::{BufRead, BufReader, Read, Write};
        let server = std::net::TcpListener::bind("127.0.0.1:0")?;
        let url = format!("http://{}", server.local_addr()?);
        let hash = "a".repeat(64);
        let room = format!("rooms/{hash}");
        let entries = format!("{room}/entries");
        let members = format!("{room}/members");
        let page = |path: &str| json!({"documents":[{"name":format!("{ROOT}/{path}")}]});
        let replies = [
            ("PATCH", format!("room_deletions/{hash}"), json!({})),
            ("GET", entries.clone(), json!({"nextPageToken":"second"})),
            ("GET", entries.clone(), page(&format!("{entries}/u_live"))),
            ("DELETE", format!("{entries}/u_live"), json!({})),
            ("GET", members.clone(), page(&format!("{members}/u"))),
            ("DELETE", format!("{members}/u"), json!({})),
            ("GET", format!("{room}/claims"), json!({})),
            ("DELETE", room, json!({})),
        ];
        let handler = thread::spawn(move || -> Result<()> {
            for (index, (verb, path, reply)) in replies.into_iter().enumerate() {
                let (mut stream, _) = server.accept()?;
                let mut reader = BufReader::new(&stream);
                let mut first = String::new();
                reader.read_line(&mut first)?;
                assert_eq!(
                    first.split(['?', ' ']).take(2).collect::<Vec<_>>(),
                    [verb, &format!("/{ROOT}/{path}")]
                );
                if index == 2 {
                    assert!(first.contains("pageToken=second"));
                }
                let mut len = 0;
                loop {
                    let mut line = String::new();
                    if reader.read_line(&mut line)? == 0 || line.trim().is_empty() {
                        break;
                    }
                    if let Some(n) = line.to_lowercase().strip_prefix("content-length: ") {
                        len = n.trim().parse()?;
                    }
                }
                reader.read_exact(&mut vec![0; len])?;
                write!(
                    stream,
                    "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                    reply.to_string().len(),
                    reply
                )?;
            }
            Ok(())
        });
        let client = Client::builder()
            .no_proxy()
            .timeout(Duration::from_secs(4))
            .build()?;
        let auth = Auth {
            uid: "cmd".into(),
            token: "test".into(),
            until: 0,
        };
        Mirror {
            client: &client,
            auth: &auth,
            api: &url,
        }
        .run(&Job {
            key: 1,
            room: hash.clone(),
            kind: "room".into(),
            id: hash,
            time: 1,
            targets: json!({}),
        })?;
        handler.join().unwrap()
    }
    #[test]
    fn queue_backoff_and_restart() -> Result<()> {
        let c = Connection::open_in_memory()?;
        for sql in [
            include_str!("../../migrations/001.sql"),
            include_str!("../../migrations/002_saved_rooms.sql"),
            include_str!("../../migrations/003_master.sql"),
            include_str!("../../migrations/004_audit.sql"),
        ] {
            c.execute_batch(sql)?
        }
        c.execute("INSERT INTO sync_deletions(entity_type,entity_id,room_hash,actor,deleted_at_ms,firebase_path,backup,targets) VALUES('room','x','x','desktop_command',1,'rooms/x','copy','{}')",[])?;
        let j = next_job(&c)?.unwrap();
        finish(&c, &j, Err(anyhow::anyhow!("offline")))?;
        assert!(next_job(&c)?.is_none());
        c.execute("UPDATE sync_deletions SET next_retry_ms=0", [])?;
        finish(&c, &next_job(&c)?.unwrap(), Ok(true))?;
        assert!(next_job(&c)?.is_none());
        Ok(())
    }
}
#[cfg(test)]
#[path = "mirror_tests.rs"]
mod audit_tests;

#[cfg(test)]
#[path = "firebase_drill.rs"]
mod firebase_drill;

#[cfg(test)]
#[path = "firebase_points.rs"]
mod firebase_points;

#[cfg(test)]
#[path = "firebase_startup.rs"]
mod firebase_startup;

#[cfg(test)]
#[path="firebase_edits.rs"]
mod firebase_edits;
