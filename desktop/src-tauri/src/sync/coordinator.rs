use crate::protocol::akub_mesh::*;
use anyhow::{bail, ensure, Context, Result};
use rusqlite::{params, Connection, OptionalExtension};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value as V};
use sha2::{Digest, Sha256};
use std::{path::PathBuf, time::Duration};
use uuid::Uuid;
pub fn now() -> i64 {
    chrono::Utc::now().timestamp_millis()
}
pub fn hash(s: &str) -> String {
    format!("{:x}", Sha256::digest(s.as_bytes()))
}
pub fn short(s: &str) -> String {
    hash(s)[..8].into()
}
#[derive(Clone)]
pub struct Hub(pub PathBuf);
impl Hub {
    pub fn connect(&self) -> Result<Connection> {
        let c = Connection::open(&self.0)?;
        c.busy_timeout(Duration::from_secs(8))?;
        c.pragma_update(None, "foreign_keys", "ON")?;
        Ok(c)
    }
    pub fn init(&self) -> Result<()> {
        let c = self.connect()?;
        let version: i32 = c.query_row("pragma user_version", [], |r| r.get(0))?;
        ensure!(
            (0..=5).contains(&version),
            "Veritabanı sürümü desteklenmiyor"
        );
        if version == 0 {
            c.execute_batch(include_str!("../../migrations/001.sql"))?;
        }
        if version < 2 {
            c.execute_batch(include_str!("../../migrations/002_saved_rooms.sql"))?;
        }
        if version < 3 {
            c.execute_batch(include_str!("../../migrations/003_master.sql"))?;
        }
        if version < 4 {
            c.execute_batch(include_str!("../../migrations/004_audit.sql"))?;
        }
        if version < 5 {
            c.execute_batch(include_str!("../../migrations/005_points.sql"))?;
        }
        c.execute(
            "INSERT OR IGNORE INTO settings VALUES ('identity',?)",
            [Uuid::new_v4().to_string()],
        )?;
        for k in ["mesh", "cloud", "meshError", "cloudError", "grantWarning", "ports"] {
            put(&c, k, "")?;
        }
        Ok(())
    }
}
pub fn get(c: &Connection, k: &str) -> Result<String> {
    Ok(
        c.query_row("SELECT v FROM settings WHERE k=?", [k], |r| r.get(0))
            .optional()?
            .unwrap_or_default(),
    )
}
pub fn put(c: &Connection, k: &str, v: &str) -> Result<()> {
    c.execute(
        "INSERT INTO settings VALUES(?,?) ON CONFLICT(k) DO UPDATE SET v=excluded.v",
        params![k, v],
    )?;
    Ok(())
}
#[derive(Debug, Clone, Serialize)]
pub struct Room {
    pub hash: String,
    pub code: String,
    pub mode: String,
    pub creator: bool,
    pub expires: i64,
    pub cloud: bool,
    pub bridge: bool,
    pub port: String,
    pub channel: u32,
    pub base: V,
    pub cursor: String,
}
pub fn room(c: &Connection) -> Result<Room> {
    let h = get(c, "room")?;
    Ok(c.query_row("SELECT * FROM rooms WHERE hash=?", [h], |r| {
        Ok(Room {
            hash: r.get(0)?,
            code: r.get(1)?,
            mode: r.get(2)?,
            creator: r.get(3)?,
            expires: r.get(4)?,
            cloud: r.get(5)?,
            bridge: r.get(6)?,
            port: r.get(7)?,
            channel: r.get(8)?,
            base: serde_json::from_str(&r.get::<_, String>(9)?).unwrap_or_default(),
            cursor: r.get(10)?,
        })
    })?)
}
pub fn enter(
    c: &mut Connection,
    code: &str,
    mode: &str,
    create: bool,
    pass: &str,
) -> Result<String> {
    let code = code.trim().to_ascii_uppercase();
    ensure!(
        regex::Regex::new("^AKUB-[A-Z0-9]{4,24}$")?.is_match(&code),
        "Oda kodu geçersiz"
    );
    ensure!(matches!(mode, "DRILL" | "REAL"), "Oda türü geçersiz");
    ensure!(!create || pass == "2494", "Hatalı oda oluşturma şifresi.");
    let h = hash(&code);
    let tx = c.transaction()?;
    let prev: Option<String> = tx
        .query_row("SELECT mode FROM rooms WHERE hash=?", [&h], |r| r.get(0))
        .optional()?;
    if let Some(m) = prev {
        ensure!(!create && m == mode, "Kayıtlı odanın türünü kontrol edin")
    } else {
        tx.execute(
            "INSERT INTO rooms(hash,code,mode,creator,expires) VALUES(?,?,?,?,?)",
            params![h, code, mode, create, now() + 259200000],
        )?;
    }
    tx.execute("UPDATE rooms SET cloud=1 WHERE hash=?", [&h])?;
    put(&tx, "room", &h)?;
    for k in ["mesh", "cloud", "meshError", "cloudError", "grantWarning"] {
        put(&tx, k, "")?
    }
    tx.commit()?;
    Ok(h)
}
#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct Event {
    pub id: i64,
    pub sender: String,
    pub packet: String,
    pub author: String,
    pub kind: String,
    pub ts: i64,
    pub source: String,
    pub data: V,
}
impl Event {
    pub fn new(sender: &str, packet: &str, kind: &str, ts: i64, source: &str, data: V) -> Self {
        Self {
            id: 0,
            sender: sender.into(),
            packet: packet.into(),
            author: sender.into(),
            kind: kind.into(),
            ts,
            source: source.into(),
            data,
        }
    }
    pub fn row(r: &rusqlite::Row) -> rusqlite::Result<Self> {
        Ok(Self {
            id: r.get(0)?,
            sender: r.get(1)?,
            packet: r.get(2)?,
            author: r.get(3)?,
            kind: r.get(4)?,
            ts: r.get(5)?,
            source: r.get(6)?,
            data: serde_json::from_str(&r.get::<_, String>(7)?).unwrap_or_default(),
        })
    }
    pub fn wire(&self, r: &Room) -> Result<Vec<u8>> {
        encode(&Wire {
            room: r.hash[..12].into(),
            sender: self.sender.clone(),
            kind: self.kind.clone(),
            ts: self.ts / 1000,
            data: self.data.clone(),
        })
    }
    fn logical(&self) -> String {
        let k = match self.kind.as_str() {
            "MSG" => self.data["text"].to_string(),
            "SEC" if self.source != "LOCAL" => format!(
                "{}:{}:{}:{}",
                self.data["code"], self.data["asr"], self.data["triage"], self.data["status"]
            ),
            "LOC" | "SOS" => format!(
                "{}:{}:{}",
                (self.data["lat"].as_f64().unwrap_or(0.) * 1e6).round(),
                (self.data["lon"].as_f64().unwrap_or(0.) * 1e6).round(),
                self.data[if self.kind == "SOS" { "text" } else { "status" }]
            ),
            _ => return hash(&format!("{}:{}", self.sender, self.packet)),
        };
        hash(&format!(
            "{}:{}:{}:{}",
            self.sender,
            self.kind,
            self.ts / 1000,
            k
        ))
    }
}
pub const SELECT: &str =
    "SELECT e.seq,e.sender,e.packet,e.author,e.kind,e.ts,e.source,e.data FROM events e";
fn enqueue(c: &Connection, id: i64, dest: &str, op: &str) -> Result<()> {
    c.execute(
        "INSERT OR IGNORE INTO outbox(event,dest,op) VALUES(?,?,?)",
        params![id, dest, op],
    )?;
    Ok(())
}
pub fn ingest(c: &mut Connection, room_hash: &str, e: &Event) -> Result<bool> {
    ensure!(
        e.ts > 0 && e.ts <= now() + 300000 && !e.sender.is_empty(),
        "Zaman veya kimlik hatası"
    );
    let tx = c.transaction()?;
    let r = room(&tx)?;
    ensure!(r.hash == room_hash, "Oda değişti");
    ensure!(e.data.is_object(), "Kayıt geçersiz");
    if e.source == "LOCAL" {
        ensure!(
            e.author == get(&tx, "identity")? && r.expires > now(),
            "Oda süresi doldu veya kimlik değişti"
        );
    }
    if super::master::blocked(&tx, room_hash, e)? {
        if e.source == "LOCAL" {
            bail!("Komuta tarafından silinen kayıt yeniden kullanılamaz")
        }
        return Ok(false);
    }
    // Packet IDs identify revisions, not the Firestore document or Android primary key.
    let mut revision;
    let editable = e.source == "LOCAL" && matches!(e.kind.as_str(), "POLY" | "SEC");
    let e = if editable {
        let (field, pk) = if e.kind == "POLY" { ("name","uid") } else { ("code","id") };
        let previous = tx.query_row(
            &format!("{SELECT} WHERE room=? AND kind=? AND json_extract(data,?)=? AND source IN ('LOCAL','CLOUD') ORDER BY ts DESC,seq DESC LIMIT 1"),
            params![r.hash,e.kind,format!("$.{field}"),e.data[field].as_str()], Event::row
        ).optional()?;
        revision = e.clone();
        revision.data[pk] = json!(previous.as_ref().and_then(|old| old.data[pk].as_str()
            .or_else(|| (old.source=="LOCAL").then_some(old.packet.as_str())))
            .filter(|id| Uuid::parse_str(id).is_ok()).unwrap_or(&e.packet));
        if let Some(old) = previous { revision.ts = revision.ts.max(old.ts+1); }
        revision.data["updated_at_ms"] = json!(revision.ts);
        &revision
    } else { e };
    if e.data.get("_field").is_some() {
        let incoming = &e.data["_field"];
        let latest:Option<i64>=tx.query_row("SELECT max(ts) FROM events WHERE room=? AND sender=? AND json_extract(data,'$._field.key')=?",params![r.hash,e.sender,incoming["key"].as_str()],|row|row.get(0))?;
        if latest.is_some_and(|v| v >= e.ts) {
            return Ok(false);
        }
    }
    let inserted=tx.execute("INSERT INTO events(room,sender,packet,author,kind,ts,source,data,logical) VALUES(?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING",params![r.hash,e.sender,e.packet,e.author,e.kind,e.ts,e.source,e.data.to_string(),if let Some(key)=e.data["_field"]["key"].as_str(){hash(&format!("{room_hash}|{key}|{}",e.ts))}else{e.logical()}])?;
    if inserted == 0 {
        return Ok(false);
    }
    let id = tx.last_insert_rowid();
    if e.source == "LOCAL" {
        if matches!(e.kind.as_str(), "SEC" | "MSG" | "SOS") {
            e.wire(&r)?;
            enqueue(&tx, id, "mesh", "put")?;
        }
        if matches!(e.kind.as_str(), "POLY" | "SEC" | "MSG" | "SOS" | "PIN") {
            enqueue(&tx, id, "cloud", if editable { "upsert" } else { "put" })?;
        } else {
            enqueue(&tx, id, "local", "keep")?;
            tx.execute("UPDATE outbox SET done=1 WHERE event=?", [id])?;
        }
    } else if e.source == "MESH" && r.bridge {
        enqueue(&tx, id, "bridge", "put")?;
    }
    tx.commit()?;
    Ok(true)
}
pub fn local(c: &mut Connection, expected: &str, kind: &str, mut v: V) -> Result<()> {
    let r = room(c)?;
    ensure!(r.hash == expected, "Oda değişti");
    let author = get(c, "identity")?;
    let packet = Uuid::new_v4().to_string();
    let ts = now();
    match kind {
        "MSG" => {}
        "PROFILE" => {
            ensure!(
                v["name"]
                    .as_str()
                    .is_some_and(|s| !s.trim().is_empty() && s.len() <= 100),
                "Ad gerekli"
            );
        }
        "SOS" | "PIN" => {
            point(&v)?;
        }
        "SEC" => {
            point(&v)?;
            let code = v["code"].as_str().context("Alan kodu")?;
            let prefix = code.split('-').next().unwrap_or("");
            let mut q=c.prepare(&format!("{SELECT} WHERE room=? AND kind='POLY' AND NOT EXISTS(SELECT 1 FROM audit WHERE event=e.seq AND action='DELETE') ORDER BY ts DESC"))?;
            let poly = q
                .query_map([&r.hash], Event::row)?
                .filter_map(Result::ok)
                .find(|p| p.data["name"] == prefix)
                .context("Önce üst sektörü çizin")?;
            let (x, y) = point(&v)?;
            ensure!(
                contains(&poly.data["points"], x, y)?,
                "Çalışma alanı sektör dışında"
            );
            v["sector"] = json!(poly.data["uid"].as_str().unwrap_or(&poly.packet));
            if let Some(team) = v.get("team") {
                let team = team.as_str().unwrap_or("").trim();
                ensure!(
                    !team.is_empty() && team.encode_utf16().count() <= 24,
                    "Ekip kodu geçersiz"
                );
                v["team"] = json!(team);
            }
            for k in ["living", "deceased", "trapped"] {
                // Android Worksite.trapped is nullable. Zero is a confirmed count.
                if k == "trapped" && v[k].is_null() {
                    continue;
                }
                ensure!(
                    v[k].as_u64().unwrap_or(u64::MAX) <= 9999,
                    "Kişi sayısı hatalı"
                )
            }
            ensure!(v["hazardsMask"].as_u64().unwrap_or(99) <= 15);
        }
        "POLY" => {
            ensure!(
                regex::Regex::new("^[A-Z]{1,3}$")?.is_match(v["name"].as_str().unwrap_or("")),
                "Sektör kodu A–ZZZ olmalı"
            );
            let pts = v["points"].as_array().context("Köşeler eksik")?;
            ensure!((3..=200).contains(&pts.len()), "3–200 köşe gerekli");
            valid_sector(pts)?;
            ensure!(matches!(
                v["stage"].as_str(),
                Some("PENDING" | "ACTIVE" | "DONE")
            ));
            v["uid"] = json!(packet);
            ensure!(v.to_string().len() < 18000, "Sektör çok büyük");
        }
        "LAYER" => {
            ensure!(
                v["features"].is_array() && v.to_string().len() <= 8000000,
                "Katman geçersiz"
            );
        }
        _ => bail!("Geçersiz işlem"),
    }
    let mut event = Event::new(&short(&author), &packet, kind, ts, "LOCAL", v);
    if kind == "PROFILE" {
        let key = event.data["memberId"]
            .as_str()
            .context("Personel kimliği gerekli")?;
        ensure!(
            regex::Regex::new("^!?[0-9a-f]{8}$")?.is_match(key),
            "Kimlik sekiz küçük onaltılık karakter olmalı"
        );
        event.sender = key.into();
    }
    event.author = author;
    ensure!(
        ingest(c, expected, &event)?,
        "Aynı saniyede yinelenen kayıt"
    );
    Ok(())
}
fn valid_sector(pts: &[V]) -> Result<()> {
    let p = pts.iter().map(point).collect::<Result<Vec<_>>>()?;
    let mut twice = 0.0;
    type P = (f64, f64);
    let cross = |a: P, b: P, c: P| (b.0 - a.0) * (c.1 - a.1) - (b.1 - a.1) * (c.0 - a.0);
    let overlap = |a: f64, b: f64, c: f64, d: f64| a.min(b).max(c.min(d)) <= a.max(b).min(c.max(d));
    for (i, &a) in p.iter().enumerate() {
        let b = p[(i + 1) % p.len()];
        twice += cross(p[0], a, b);
        for j in i + 1..p.len() {
            let u = p[j];
            let v = p[(j + 1) % p.len()];
            ensure!(
                a != u && (a.1 - u.1).abs() < 180.,
                "Köşe yineleniyor veya sektör çok geniş"
            );
            if j == i + 1 || i == 0 && j + 1 == p.len() {
                continue;
            }
            ensure!(
                !(overlap(a.0, b.0, u.0, v.0)
                    && overlap(a.1, b.1, u.1, v.1)
                    && cross(a, b, u) * cross(a, b, v) <= 0.
                    && cross(u, v, a) * cross(u, v, b) <= 0.),
                "Sektör sınırı kendini kesiyor"
            );
        }
    }
    ensure!(
        twice.abs() * 0.5 * 111195_f64.powi(2) * p[0].0.to_radians().cos() >= 0.01,
        "Sektör alanı çok küçük"
    );
    Ok(())
}
fn contains(pts: &V, x: f64, y: f64) -> Result<bool> {
    let p = pts.as_array().context("Sınır eksik")?;
    ensure!(p.len() >= 3);
    let (mut a, mut b) = point(p.last().unwrap())?;
    let mut inside = false;
    for pt in p {
        let (u, v) = point(pt)?;
        if ((x - a) * (v - b) - (y - b) * (u - a)).abs() <= 1e-12 * ((v - b).abs() + (u - a).abs())
            && x >= a.min(u)
            && x <= a.max(u)
            && y >= b.min(v)
            && y <= b.max(v)
        {
            return Ok(true);
        }
        if (b > y) != (v > y) && x < (u - a) * (y - b) / (v - b) + a {
            inside = !inside;
        }
        a = u;
        b = v;
    }
    Ok(inside)
}
pub fn audit(c: &mut Connection, h: &str, id: i64, action: &str, reason: &str) -> Result<()> {
    let tx = c.transaction()?;
    let r = room(&tx)?;
    ensure!(r.hash == h);
    let actor = get(&tx, "identity")?;
    let e = tx.query_row(
        &format!("{SELECT} WHERE e.room=? AND seq=?"),
        params![h, id],
        Event::row,
    )?;
    match action {
        "ACK" => ensure!(e.kind == "SOS", "Alarm değil"),
        _ => bail!("Geçersiz işlem"),
    }
    tx.execute(
        "INSERT INTO audit(room,event,actor,action,ts,reason) VALUES(?,?,?,?,?,?)",
        params![h, id, actor, action, now(), reason],
    )?;
    tx.commit()?;
    Ok(())
}
pub struct SyncCoordinator;
impl SyncCoordinator {
    pub fn state(mesh: bool, cloud: bool) -> &'static str {
        match (mesh, cloud) {
            (true, true) => "HYBRID_LIVE",
            (true, false) => "MESH_CONTINUOUS",
            (false, true) => "CLOUD_ONLY_FALLBACK",
            _ => "LOCAL_ONLY",
        }
    }
    pub fn health(c: &Connection, h: &str, link: &str, err: &str) -> Result<()> {
        if h == get(c, "room")? {
            put(
                c,
                link,
                &if err.is_empty() {
                    now().to_string()
                } else {
                    String::new()
                },
            )?;
            put(c, &format!("{link}Error"), err)?;
        }
        Ok(())
    }
}
pub fn next(c: &Connection, r: &Room, mesh: bool) -> Result<Option<(i64, String, Event)>> {
    let sql = "SELECT e.seq,e.sender,e.packet,e.author,e.kind,e.ts,e.source,e.data,o.id,o.op
               FROM events e JOIN outbox o ON e.seq=o.event
               WHERE e.room=? AND o.done=0 AND o.retry<=? AND (o.dest=? OR o.dest=?)
               ORDER BY (e.kind='SOS') DESC,o.id LIMIT 1";
    Ok(c.query_row(
        sql,
        params![
            r.hash,
            now(),
            if mesh { "mesh" } else { "cloud" },
            if !mesh && r.bridge { "bridge" } else { "-" }
        ],
        |row| Ok((row.get(8)?, row.get(9)?, Event::row(row)?)),
    )
    .optional()?)
}
pub fn mark(c: &Connection, id: i64, done: bool) -> Result<()> {
    c.execute("UPDATE outbox SET attempt=attempt+1,done=?,retry=?+min(300000,2000*(1<<min(7,attempt))) WHERE id=? AND done=0",params![done,now(),id])?;
    Ok(())
}
pub fn snapshot(c: &mut Connection, after: i64, expected: &str) -> Result<V> {
    snapshot_since(c, after, expected, 0)
}
pub fn snapshot_since(c: &mut Connection, after: i64, expected: &str, revision: i64) -> Result<V> {
    let tx = c.transaction()?;
    let c = &*tx;
    let master = super::master::summary(c)?;
    let after = if master["revision"] == revision {
        after
    } else {
        0
    };
    let history = c
        .prepare("SELECT code,mode,hash FROM rooms ORDER BY rowid DESC")?
        .query_map([], |r| {
            Ok(json!([
                r.get::<_, String>(0)?,
                r.get::<_, String>(1)?,
                r.get::<_, String>(2)?
            ]))
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    let Ok(r) = room(c) else {
        return Ok(json!({"rooms":history,"master":master}));
    };
    let list = c
        .prepare(&format!(
            "{SELECT} WHERE room=? AND seq>? ORDER BY seq LIMIT 1500"
        ))?
        .query_map(
            params![r.hash, if r.hash == expected { after } else { 0 }],
            Event::row,
        )?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    let audit=c.prepare("SELECT event,action,ts,reason,actor FROM audit WHERE room=?")?.query_map([&r.hash],|q|Ok(json!({"event":q.get::<_,i64>(0)?,"action":q.get::<_,String>(1)?,"ts":q.get::<_,i64>(2)?,"reason":q.get::<_,String>(3)?,"actor":q.get::<_,String>(4)?})))?.collect::<rusqlite::Result<Vec<_>>>()?;
    let links = c
        .prepare("SELECT node,sender FROM links WHERE room=?")?
        .query_map([&r.hash], |q| {
            Ok((q.get::<_, String>(0)?, V::String(q.get(1)?)))
        })?
        .collect::<rusqlite::Result<serde_json::Map<_, _>>>()?;
    let pending: i64 = c.query_row(
        "SELECT count(*) FROM outbox o JOIN events e ON e.seq=o.event WHERE e.room=? AND done=0",
        [&r.hash],
        |r| r.get(0),
    )?;
    let live = |k: &str| now() - get(c, k).unwrap_or_default().parse::<i64>().unwrap_or(0) < 35000;
    Ok(
        json!({"lan":get(c,&format!("lan-{}",r.hash))?,"lanReady":get(c,"lanReady")?=="1","master":master,"room":r,"rooms":history,"self":get(c,"identity")?,"links":links,"events":list,"audit":audit,"queued":pending,"tileCenter":serde_json::from_str::<V>(&get(c,"tileCenter")?).unwrap_or_default(),"tile":get(c,"tiles")?,"ports":serde_json::from_str::<V>(&get(c,"ports")?).unwrap_or(json!([])),"state":SyncCoordinator::state(live("mesh"),live("cloud")),"mesh":live("mesh"),"cloud":live("cloud"),"meshError":get(c,"meshError")?,"grantWarning":get(c,"grantWarning")?,"cloudError":get(c,"cloudError")?}),
    )
}
